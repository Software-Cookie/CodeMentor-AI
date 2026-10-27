package dev.codementor.retrieval;

import java.util.List;
import java.util.Map;

// Output of the retrieval pipeline: final chunks plus diagnostics (queries used, strategy, per-stage latency).
public record RetrievalResult(
        List<RetrievedChunk> chunks,
        List<String> queries,
        RetrievalStrategy strategy,
        String reranker,
        Map<String, Long> timingsMs) {

    // True when nothing relevant was found.
    public boolean isEmpty() {
        return chunks.isEmpty();
    }
}
