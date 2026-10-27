package dev.codementor.retrieval.rerank;

import dev.codementor.retrieval.RetrievedChunk;
import java.util.List;

// Second-stage ranker: re-scores a small candidate set (e.g. top-30 from hybrid search) with a more expensive,
// more accurate model and returns the best topN (e.g. 8). First stage = recall, second stage = precision.
public interface Reranker {

    // Short name used in config ("cross-encoder", "llm", "none") and reports.
    String name();

    // Returns at most topN candidates ordered by relevance to the query.
    List<RetrievedChunk> rerank(String query, List<RetrievedChunk> candidates, int topN);
}
