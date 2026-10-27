package dev.codementor.eval;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.codementor.common.LlmJson;
import dev.codementor.config.AppProperties;
import dev.codementor.generation.ChatAnswer;
import dev.codementor.generation.ChatService;
import dev.codementor.generation.ContextBudget;
import dev.codementor.generation.GroundedPrompt;
import dev.codementor.guardrails.Citation;
import dev.codementor.guardrails.CitationNormalizer;
import dev.codementor.guardrails.CitationValidator;
import dev.codementor.guardrails.GuardrailService;
import dev.codementor.ingestion.IngestionJob;
import dev.codementor.ingestion.IngestionWorker;
import dev.codementor.ingestion.JobRepository;
import dev.codementor.ingestion.Repo;
import dev.codementor.ingestion.RepoRepository;
import dev.codementor.ingestion.chunk.ChunkKind;
import dev.codementor.llm.ModelRouter;
import dev.codementor.retrieval.RetrievalPipeline;
import dev.codementor.retrieval.RetrievalResult;
import dev.codementor.retrieval.RetrievalStrategy;
import dev.codementor.retrieval.RetrievedChunk;
import dev.codementor.retrieval.SearchFilters;
import dev.codementor.security.AppUser;
import dev.codementor.security.AuthUser;
import dev.codementor.security.Role;
import dev.codementor.security.UserRepository;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

// The evaluation harness behind `./gradlew eval`.
//   1. Ingest the dataset's repositories at their pinned commits (skipped when already indexed at that commit).
//   2. Retrieval eval: for each strategy (vector, keyword, hybrid, hybrid+rerank) compute recall@5/@10, MRR, latency.
//   3. Optional generation eval (--generation): grounded answers judged by LLM-as-judge (faithfulness, relevance),
//      citation accuracy, and cached vs uncached end-to-end latency through the real ChatService.
//   4. Write docs/eval/results.json + docs/eval/report.md and apply the CI gate: fail if recall@5 of hybrid+rerank
//      dropped more than 5 points versus eval/baseline.json (compared on the same example ids).
@Component
public class EvalRunner {

    private static final Logger log = LoggerFactory.getLogger(EvalRunner.class);
    static final String EVAL_EMAIL = "eval@codementor.local";
    static final RetrievalStrategy GATED = RetrievalStrategy.HYBRID_RERANK;

    private final RetrievalPipeline retrieval;
    private final RepoRepository repos;
    private final JobRepository jobs;
    private final IngestionWorker worker;
    private final UserRepository users;
    private final PasswordEncoder encoder;
    private final ModelRouter router;
    private final LlmJudge judge;
    private final ChatService chat;
    private final AppProperties props;
    private final ObjectMapper mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    // Command-line options of the eval task.
    public record Options(Integer subset, boolean generation, int sample, boolean multiQuery, boolean updateBaseline, boolean skipGate) {

        // Parses --subset=N --generation --sample=N --multi-query --update-baseline --skip-gate.
        public static Options parse(String[] args) {
            Integer subset = null;
            boolean generation = false;
            int sample = 10;
            boolean multiQuery = false;
            boolean update = false;
            boolean skipGate = false;
            for (String a : args) {
                if (a.startsWith("--subset=")) {
                    subset = Integer.parseInt(a.substring(9));
                } else if (a.equals("--generation")) {
                    generation = true;
                } else if (a.startsWith("--sample=")) {
                    sample = Integer.parseInt(a.substring(9));
                } else if (a.equals("--multi-query")) {
                    multiQuery = true;
                } else if (a.equals("--update-baseline")) {
                    update = true;
                } else if (a.equals("--skip-gate")) {
                    skipGate = true;
                }
            }
            return new Options(subset, generation, sample, multiQuery, update, skipGate);
        }
    }

    // Collaborators are injected.
    public EvalRunner(RetrievalPipeline retrieval, RepoRepository repos, JobRepository jobs, IngestionWorker worker,
                      UserRepository users, PasswordEncoder encoder, ModelRouter router, LlmJudge judge, ChatService chat,
                      AppProperties props) {
        this.retrieval = retrieval;
        this.repos = repos;
        this.jobs = jobs;
        this.worker = worker;
        this.users = users;
        this.encoder = encoder;
        this.router = router;
        this.judge = judge;
        this.chat = chat;
        this.props = props;
    }

    // Runs the whole evaluation; returns the process exit code (0 = gate passed).
    public int run(Options options) throws IOException {
        AppProperties.Eval cfg = props.eval();
        GoldenDataset dataset = GoldenDataset.load(Path.of(cfg.datasetPath()));
        List<GoldenDataset.Example> examples = options.subset() == null ? dataset.examples()
                : dataset.examples().subList(0, Math.min(options.subset(), dataset.examples().size()));
        AppUser evalUser = users.findByEmail(EVAL_EMAIL)
                .orElseGet(() -> users.create(EVAL_EMAIL, encoder.encode(UUID.randomUUID().toString()), Role.USER));

        Map<String, Repo> repoBySlug = new LinkedHashMap<>();
        List<Double> throughput = new ArrayList<>();
        for (GoldenDataset.RepoRef ref : dataset.repos()) {
            repoBySlug.put(ref.slug(), ensureIndexed(evalUser, ref, throughput));
        }

        List<RetrievalStrategy> strategies = new ArrayList<>(List.of(RetrievalStrategy.values()));
        List<EvalResults.StrategyResult> strategyResults = new ArrayList<>();
        for (RetrievalStrategy s : strategies) {
            strategyResults.add(evaluateRetrieval(s, examples, repoBySlug, false));
        }
        if (options.multiQuery() && !router.providerNames().isEmpty()) {
            EvalResults.StrategyResult mq = evaluateRetrieval(GATED, examples, repoBySlug, true);
            strategyResults.add(new EvalResults.StrategyResult("HYBRID_RERANK_MULTIQUERY", "hybrid + rerank + multi-query",
                    mq.recallAt5(), mq.recallAt10(), mq.mrr(), mq.p50Ms(), mq.p95Ms(), mq.perExampleRecallAt5()));
        }

        EvalResults.GenerationResult generation = null;
        EvalResults.LatencyResult latency = null;
        if (options.generation()) {
            if (router.providerNames().isEmpty()) {
                log.warn("--generation requested but no LLM provider is configured; skipping generation eval");
            } else {
                List<GoldenDataset.Example> sample = sample(examples, options.sample());
                generation = evaluateGeneration(sample, repoBySlug);
                latency = measureLatency(sample, repoBySlug, evalUser);
            }
        }

        EvalResults.StrategyResult gated = strategyResults.stream().filter(r -> r.strategy().equals(GATED.name())).findFirst().orElseThrow();
        EvalResults.GateResult gate = gate(gated, cfg, options);
        Double ingestRate = throughput.isEmpty() ? jobs.averageChunksPerSecond()
                : throughput.stream().mapToDouble(Double::doubleValue).average().orElse(0);

        List<EvalResults.RepoStats> repoStats = new ArrayList<>();
        for (Map.Entry<String, Repo> e : repoBySlug.entrySet()) {
            Repo r = repos.findById(e.getValue().id()).orElseThrow();
            repoStats.add(new EvalResults.RepoStats(e.getKey(), r.commitSha(), r.fileCount(), r.chunkCount()));
        }

        EvalResults results = new EvalResults(Instant.now().toString(), dataset.version(), examples.size(), repoStats,
                configSnapshot(), strategyResults, generation, latency, ingestRate, gate);
        writeOutputs(results, cfg);
        if (options.updateBaseline()) {
            writeBaseline(gated, cfg);
        }
        log.info("Eval finished: {} recall@5={} (gate {})", GATED.label(), round(gated.recallAt5()), gate.passed() ? "PASSED" : "FAILED");
        return gate.passed() ? 0 : 1;
    }

    // Retrieval metrics of one strategy over the examples.
    EvalResults.StrategyResult evaluateRetrieval(RetrievalStrategy strategy, List<GoldenDataset.Example> examples,
                                                 Map<String, Repo> repoBySlug, boolean multiQuery) {
        List<Double> r5 = new ArrayList<>();
        List<Double> r10 = new ArrayList<>();
        List<Double> rr = new ArrayList<>();
        List<Long> latencies = new ArrayList<>();
        Map<String, Double> perExample = new LinkedHashMap<>();
        for (GoldenDataset.Example ex : examples) {
            long t0 = System.nanoTime();
            RetrievalResult result = retrieval.retrieve(repoBySlug.get(ex.repo()).id(), ex.question(), SearchFilters.NONE,
                    strategy, 10, multiQuery);
            latencies.add((System.nanoTime() - t0) / 1_000_000);
            List<String> paths = result.chunks().stream().map(RetrievedChunk::path).toList();
            double recall5 = RetrievalMetrics.recallAtK(paths, ex.expectedFiles(), 5);
            r5.add(recall5);
            r10.add(RetrievalMetrics.recallAtK(paths, ex.expectedFiles(), 10));
            rr.add(RetrievalMetrics.reciprocalRank(paths, ex.expectedFiles()));
            perExample.put(ex.id(), recall5);
        }
        log.info("{}: recall@5={} recall@10={} MRR={}", strategy.label(), round(RetrievalMetrics.mean(r5)),
                round(RetrievalMetrics.mean(r10)), round(RetrievalMetrics.mean(rr)));
        return new EvalResults.StrategyResult(strategy.name(), strategy.label(), RetrievalMetrics.mean(r5),
                RetrievalMetrics.mean(r10), RetrievalMetrics.mean(rr), RetrievalMetrics.percentile(latencies, 50),
                RetrievalMetrics.percentile(latencies, 95), perExample);
    }

    // Grounded generation + LLM-as-judge + citation accuracy on a sample.
    EvalResults.GenerationResult evaluateGeneration(List<GoldenDataset.Example> sample, Map<String, Repo> repoBySlug) {
        List<Double> faith = new ArrayList<>();
        List<Double> rel = new ArrayList<>();
        int citationsTotal = 0;
        int citationsValid = 0;
        int expectedCited = 0;
        int refusals = 0;
        String provider = null;
        for (GoldenDataset.Example ex : sample) {
            Repo repo = repoBySlug.get(ex.repo());
            try {
                RetrievalResult result = retrieval.retrieve(repo.id(), ex.question(), SearchFilters.NONE, GATED,
                        props.retrieval().finalTopK(), false);
                // Same context budget as ChatService, so small local models are evaluated within their window.
                List<RetrievedChunk> chunks = ContextBudget.fit(result.chunks(), props.chat().maxContextTokens());
                var response = router.call(new Prompt(List.of(new SystemMessage(GroundedPrompt.system(repo.name())),
                        new UserMessage(GroundedPrompt.user(ex.question(), chunks)))));
                Object p = response.getMetadata().get(ModelRouter.PROVIDER_KEY);
                provider = p == null ? provider : p.toString();
                String answer = LlmJson.stripThinking(response.getResult().getOutput().getText());
                CitationValidator.Result check = CitationValidator.validate(
                        CitationNormalizer.normalize(answer, chunks), GuardrailService.evidenceOf(chunks));
                citationsTotal += check.citations().size();
                citationsValid += (int) check.citations().stream().filter(Citation::valid).count();
                boolean citedExpected = check.citations().stream().filter(Citation::valid)
                        .anyMatch(c -> ex.expectedFiles().stream().anyMatch(e -> RetrievalMetrics.matches(c.path(), e) || RetrievalMetrics.matches(e, c.path())));
                if (citedExpected) {
                    expectedCited++;
                }
                if (answer.startsWith(GroundedPrompt.I_DONT_KNOW)) {
                    refusals++;
                }
                LlmJudge.Verdict verdict = judge.judge(ex.question(), GroundedPrompt.formatContext(chunks), answer, ex.referenceAnswer());
                if (verdict != null) {
                    faith.add(verdict.faithfulness());
                    rel.add(verdict.relevance());
                }
            } catch (RuntimeException e) {
                log.warn("Generation eval failed for {}: {}", ex.id(), e.getMessage());
            }
        }
        double citationAccuracy = citationsTotal == 0 ? 0 : (double) citationsValid / citationsTotal;
        return new EvalResults.GenerationResult(sample.size(), faith.size(), provider, RetrievalMetrics.mean(faith),
                RetrievalMetrics.mean(rel), citationAccuracy, sample.isEmpty() ? 0 : (double) expectedCited / sample.size(),
                sample.isEmpty() ? 0 : (double) refusals / sample.size());
    }

    // End-to-end latency through ChatService: first ask (uncached) then the same question again (cache hit).
    EvalResults.LatencyResult measureLatency(List<GoldenDataset.Example> sample, Map<String, Repo> repoBySlug, AppUser evalUser) {
        AuthUser caller = new AuthUser(evalUser.id(), evalUser.email(), Role.USER);
        List<Long> uncached = new ArrayList<>();
        List<Long> cached = new ArrayList<>();
        int attempts = 0;
        for (GoldenDataset.Example ex : sample) {
            long repoId = repoBySlug.get(ex.repo()).id();
            try {
                long t0 = System.nanoTime();
                ChatAnswer first = chat.ask(caller, new ChatService.ChatInput(repoId, ex.question(), null, null, null));
                long firstMs = (System.nanoTime() - t0) / 1_000_000;
                if (!first.cached()) {
                    uncached.add(firstMs);
                }
                attempts++;
                long t1 = System.nanoTime();
                ChatAnswer second = chat.ask(caller, new ChatService.ChatInput(repoId, ex.question(), null, null, null));
                long secondMs = (System.nanoTime() - t1) / 1_000_000;
                (second.cached() ? cached : uncached).add(secondMs);
            } catch (RuntimeException e) {
                log.warn("Latency measurement failed for {}: {}", ex.id(), e.getMessage());
            }
        }
        double hitRate = attempts == 0 ? 0 : (double) cached.size() / attempts;
        return new EvalResults.LatencyResult(attempts, RetrievalMetrics.percentile(uncached, 50), RetrievalMetrics.percentile(uncached, 95),
                RetrievalMetrics.percentile(cached, 50), RetrievalMetrics.percentile(cached, 95), hitRate);
    }

    // Ingests a dataset repository at its pinned commit. Ingestion is idempotent (content hashes include the
    // pipeline version), so an already-indexed repository costs one download and zero embeddings.
    private Repo ensureIndexed(AppUser user, GoldenDataset.RepoRef ref, List<Double> throughput) {
        String[] parts = ref.slug().split("/");
        Repo repo = repos.findByOwnerAndName(user.id(), ref.slug())
                .orElseGet(() -> repos.create(user.id(), ref.slug(), Repo.RepoSource.GITHUB, parts[0], parts[1], ref.ref(), false));
        log.info("Indexing {} at {} ...", ref.slug(), ref.ref());
        IngestionJob job = jobs.create(repo.id());
        worker.run(job.id(), repo.id(), new IngestionWorker.GithubSource(parts[0], parts[1], ref.ref()));
        IngestionJob done = jobs.findById(job.id()).orElseThrow();
        if (done.status() != IngestionJob.JobStatus.SUCCEEDED) {
            throw new IllegalStateException("Indexing " + ref.slug() + " failed: " + done.errorMessage());
        }
        if (done.chunksPerSecond() != null && done.chunksCreated() > 0) {
            throughput.add(done.chunksPerSecond());
        }
        return repos.findById(repo.id()).orElseThrow();
    }

    // Applies the regression gate using per-example baseline values for the evaluated subset.
    EvalResults.GateResult gate(EvalResults.StrategyResult current, AppProperties.Eval cfg, Options options) throws IOException {
        Path baselinePath = Path.of(cfg.baselinePath());
        if (options.skipGate()) {
            return new EvalResults.GateResult(current.strategy(), null, current.recallAt5(), cfg.maxRecallDrop(), true, "Gate skipped");
        }
        if (!Files.exists(baselinePath)) {
            return new EvalResults.GateResult(current.strategy(), null, current.recallAt5(), cfg.maxRecallDrop(), true,
                    "No baseline yet; run with --update-baseline to create one");
        }
        JsonNode baseline = mapper.readTree(baselinePath.toFile());
        JsonNode per = baseline.path("perExampleRecallAt5");
        List<Double> base = new ArrayList<>();
        List<Double> now = new ArrayList<>();
        for (Map.Entry<String, Double> e : current.perExampleRecallAt5().entrySet()) {
            if (per.has(e.getKey())) {
                base.add(per.get(e.getKey()).asDouble());
                now.add(e.getValue());
            }
        }
        if (base.isEmpty()) {
            return new EvalResults.GateResult(current.strategy(), null, current.recallAt5(), cfg.maxRecallDrop(), true,
                    "Baseline has no overlapping examples");
        }
        double baseMean = RetrievalMetrics.mean(base);
        double nowMean = RetrievalMetrics.mean(now);
        double drop = baseMean - nowMean;
        boolean passed = drop <= cfg.maxRecallDrop() + 1e-9;
        String message = String.format("recall@5 %.3f vs baseline %.3f on %d examples (drop %.3f, allowed %.3f)",
                nowMean, baseMean, base.size(), drop, cfg.maxRecallDrop());
        return new EvalResults.GateResult(current.strategy(), baseMean, nowMean, cfg.maxRecallDrop(), passed, message);
    }

    // Stores the current gated strategy as the new baseline.
    private void writeBaseline(EvalResults.StrategyResult gated, AppProperties.Eval cfg) throws IOException {
        ObjectNode node = mapper.createObjectNode();
        node.put("strategy", gated.strategy());
        node.put("recallAt5", gated.recallAt5());
        node.put("updatedAt", Instant.now().toString());
        node.set("perExampleRecallAt5", mapper.valueToTree(gated.perExampleRecallAt5()));
        Path path = Path.of(cfg.baselinePath());
        Files.createDirectories(path.toAbsolutePath().getParent());
        mapper.writeValue(path.toFile(), node);
        log.info("Baseline updated: {}", path);
    }

    // Writes results.json and report.md.
    private void writeOutputs(EvalResults results, AppProperties.Eval cfg) throws IOException {
        Path json = Path.of(cfg.resultsPath());
        Path md = Path.of(cfg.reportPath());
        Files.createDirectories(json.toAbsolutePath().getParent());
        Files.createDirectories(md.toAbsolutePath().getParent());
        mapper.writeValue(json.toFile(), results);
        Files.writeString(md, EvalReportWriter.render(results));
        log.info("Wrote {} and {}", json, md);
    }

    // Retrieval/model configuration recorded with the results (so numbers are interpretable later).
    private Map<String, Object> configSnapshot() {
        AppProperties.Retrieval r = props.retrieval();
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("embeddingModel", "all-MiniLM-L6-v2 (ONNX, 384 dims)");
        c.put("reranker", r.reranker());
        c.put("rrfK", r.rrfK());
        c.put("vectorCandidates", r.vectorCandidates());
        c.put("keywordCandidates", r.keywordCandidates());
        c.put("rerankCandidates", r.rerankCandidates());
        c.put("finalTopK", r.finalTopK());
        c.put("hnswEfSearch", r.hnswEfSearch());
        c.put("codeMaxTokens", props.ingestion().codeMaxTokens());
        c.put("docTargetTokens", props.ingestion().docTargetTokens());
        c.put("chunkKinds", List.of(ChunkKind.values()));
        c.put("llmProviders", router.providerNames());
        return c;
    }

    // Evenly spaced sample across the examples (covers both repositories).
    static List<GoldenDataset.Example> sample(List<GoldenDataset.Example> all, int n) {
        if (n >= all.size()) {
            return all;
        }
        List<GoldenDataset.Example> out = new ArrayList<>();
        double step = (double) all.size() / n;
        for (int i = 0; i < n; i++) {
            out.add(all.get((int) Math.floor(i * step)));
        }
        return out;
    }

    // Rounds to 3 decimals for logs.
    private static String round(double v) {
        return String.format("%.3f", v);
    }
}
