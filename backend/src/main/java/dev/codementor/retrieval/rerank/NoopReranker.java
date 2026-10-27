package dev.codementor.retrieval.rerank;

import dev.codementor.retrieval.RetrievedChunk;
import java.util.List;
import org.springframework.stereotype.Component;

// Keeps the first-stage order and truncates to topN (used when re-ranking is disabled).
@Component
public class NoopReranker implements Reranker {

    // Config name.
    @Override
    public String name() {
        return "none";
    }

    // Returns the first topN candidates unchanged.
    @Override
    public List<RetrievedChunk> rerank(String query, List<RetrievedChunk> candidates, int topN) {
        return candidates.subList(0, Math.min(topN, candidates.size()));
    }
}
