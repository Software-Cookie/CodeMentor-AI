package dev.codementor.generation;

import dev.codementor.retrieval.RetrievalResult;
import dev.codementor.retrieval.RetrievedChunk;
import dev.codementor.retrieval.SearchFilters;
import java.util.List;

// Per-request state shared between ChatService and the GroundedRagAdvisor.
// ChatService passes it as an advisor parameter; the advisor fills in what it retrieved, and ChatService reads it
// back afterwards to validate citations and return sources (works for both blocking and streaming calls).
public final class RagContext {

    private final long repoId;
    private final String repoName;
    private final String question;
    private final SearchFilters filters;
    private volatile RetrievalResult retrieval;
    private volatile List<RetrievedChunk> chunks = List.of();

    // Inputs known before retrieval.
    public RagContext(long repoId, String repoName, String question, SearchFilters filters) {
        this.repoId = repoId;
        this.repoName = repoName;
        this.question = question;
        this.filters = filters;
    }

    // Called by the advisor after retrieval and context guardrails.
    void complete(RetrievalResult result, List<RetrievedChunk> safeChunks) {
        this.retrieval = result;
        this.chunks = List.copyOf(safeChunks);
    }

    // Repository id.
    public long repoId() {
        return repoId;
    }

    // Repository display name.
    public String repoName() {
        return repoName;
    }

    // The (already redacted) question.
    public String question() {
        return question;
    }

    // Metadata filters.
    public SearchFilters filters() {
        return filters;
    }

    // Raw retrieval result (null until the advisor ran).
    public RetrievalResult retrieval() {
        return retrieval;
    }

    // Chunks actually shown to the model (after quarantine/redaction).
    public List<RetrievedChunk> chunks() {
        return chunks;
    }
}
