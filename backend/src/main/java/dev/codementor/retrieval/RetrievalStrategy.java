package dev.codementor.retrieval;

// The retrieval strategies compared by the evaluation harness.
public enum RetrievalStrategy {
    // Dense vectors only (semantic similarity).
    VECTOR("vector-only"),
    // Postgres full-text search only (exact terms and identifiers).
    KEYWORD("keyword-only"),
    // Both, fused with Reciprocal Rank Fusion.
    HYBRID("hybrid (RRF)"),
    // Hybrid, then top-N re-scored by a re-ranker (cross-encoder or LLM).
    HYBRID_RERANK("hybrid + rerank");

    private final String label;

    // Human-readable label used in reports.
    RetrievalStrategy(String label) {
        this.label = label;
    }

    // Label for tables in docs/eval/report.md.
    public String label() {
        return label;
    }
}
