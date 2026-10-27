package dev.codementor.retrieval;

import dev.codementor.config.AppProperties;
import dev.codementor.embedding.EmbeddingService;
import dev.codementor.observability.AppMetrics;
import dev.codementor.retrieval.rerank.Reranker;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

// The full retrieval pipeline:
//
//   question --(optional multi-query rewrite)--> [q0, q1, q2]
//        for each q:  vector top-N (pgvector HNSW)   +   keyword top-N (tsvector)
//        ---------------- Reciprocal Rank Fusion (k = 60) ---------------->  fused list
//        ---------------- source prior (demote test files) ---------------->  ranked list
//        ---------------- re-rank top-30 (cross-encoder | LLM) ----------->  top-8 chunks (max 2 per file)
//
// The strategy can be forced per call so the evaluation harness can compare vector / keyword / hybrid / rerank.
@Service
public class RetrievalPipeline {

    private final ChunkStore store;
    private final EmbeddingService embeddings;
    private final QueryRewriter rewriter;
    private final Map<String, Reranker> rerankers;
    private final AppProperties.Retrieval cfg;
    private final AppMetrics metrics;

    // Collects all Reranker beans by name so the active one is chosen from config.
    public RetrievalPipeline(ChunkStore store, EmbeddingService embeddings, QueryRewriter rewriter,
                             List<Reranker> rerankers, AppProperties props, AppMetrics metrics) {
        this.store = store;
        this.embeddings = embeddings;
        this.rewriter = rewriter;
        this.rerankers = rerankers.stream().collect(Collectors.toMap(Reranker::name, Function.identity()));
        this.cfg = props.retrieval();
        this.metrics = metrics;
        if (!this.rerankers.containsKey(cfg.reranker())) {
            throw new IllegalArgumentException("Unknown app.retrieval.reranker '" + cfg.reranker() + "', expected " + this.rerankers.keySet());
        }
    }

    // Default strategy: hybrid + rerank unless re-ranking is disabled in config.
    public RetrievalStrategy defaultStrategy() {
        return "none".equals(cfg.reranker()) ? RetrievalStrategy.HYBRID : RetrievalStrategy.HYBRID_RERANK;
    }

    // Retrieves with the default strategy, top-K from config, and multi-query per config.
    public RetrievalResult retrieve(long repoId, String question, SearchFilters filters) {
        return retrieve(repoId, question, filters, defaultStrategy(), cfg.finalTopK(), cfg.multiQueryEnabled());
    }

    // Retrieves with an explicit strategy (used by eval and the agent's searchCode tool).
    public RetrievalResult retrieve(long repoId, String question, SearchFilters filters,
                                    RetrievalStrategy strategy, int topK, boolean multiQuery) {
        Map<String, Long> timings = new LinkedHashMap<>();
        long t0 = System.nanoTime();
        List<String> queries = multiQuery ? rewriter.rewrite(question, cfg.multiQueryCount()) : List.of(question);
        if (multiQuery) {
            timings.put("rewrite", record("rewrite", t0));
        }

        long t1 = System.nanoTime();
        List<List<RetrievedChunk>> rankings = new ArrayList<>();
        for (String q : queries) {
            if (strategy != RetrievalStrategy.KEYWORD) {
                rankings.add(store.vectorSearch(repoId, embeddings.embedQuery(q), filters, cfg.vectorCandidates()));
            }
            if (strategy != RetrievalStrategy.VECTOR) {
                rankings.add(store.keywordSearch(repoId, IdentifierTokenizer.tsTerms(q), filters, cfg.keywordCandidates()));
            }
        }
        // A single ranking keeps its native scores; several are fused with RRF (also merges multi-query lists).
        List<RetrievedChunk> fused = rankings.size() == 1 ? rankings.get(0) : ReciprocalRankFusion.fuse(rankings, cfg.rrfK());
        fused = RankingPolicy.applySourcePrior(fused, question, cfg.testFilePenalty());
        timings.put("retrieve", record("retrieve", t1));

        List<RetrievedChunk> finalChunks;
        String rerankerName = "none";
        if (strategy == RetrievalStrategy.HYBRID_RERANK && !fused.isEmpty()) {
            Reranker reranker = rerankers.get(cfg.reranker());
            rerankerName = reranker.name();
            long t2 = System.nanoTime();
            // Diverse candidate pool (max 3 chunks per file) so the re-ranker sees many different files.
            List<RetrievedChunk> candidates = RankingPolicy.diversify(fused, 3, cfg.rerankCandidates());
            List<RetrievedChunk> reranked = reranker.rerank(question, candidates, candidates.size());
            if (cfg.rerankBlend()) {
                // Blend: the re-ranker's order becomes one more vote next to the first-stage order (RRF of both),
                // so a re-ranker trained on a different domain (MS MARCO web text) cannot overrule strong
                // first-stage evidence on its own. See ADR-004 for the evaluation that motivated this.
                reranked = ReciprocalRankFusion.fuse(List.of(candidates, reranked), cfg.rrfK());
            }
            reranked = RankingPolicy.applySourcePrior(reranked, question, cfg.testFilePenalty());
            finalChunks = RankingPolicy.diversify(reranked, cfg.maxChunksPerFile(), topK);
            timings.put("rerank", record("rerank", t2));
        } else {
            finalChunks = RankingPolicy.diversify(fused, cfg.maxChunksPerFile(), topK);
        }
        return new RetrievalResult(List.copyOf(finalChunks), queries, strategy, rerankerName, timings);
    }

    // Records a stage latency metric and returns it in milliseconds.
    private long record(String stage, long startNanos) {
        Duration d = Duration.ofNanos(System.nanoTime() - startNanos);
        metrics.recordStage(stage, d);
        return d.toMillis();
    }
}
