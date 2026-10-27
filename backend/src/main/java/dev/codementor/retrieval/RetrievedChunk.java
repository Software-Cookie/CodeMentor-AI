package dev.codementor.retrieval;

import com.fasterxml.jackson.annotation.JsonIgnore;

// A chunk returned by a search, with the score assigned by the stage that produced it
// (cosine similarity, ts_rank_cd, RRF score, or re-ranker score).
public record RetrievedChunk(
        long id,
        long repoId,
        String path,
        String language,
        String kind,
        String symbol,
        int startLine,
        int endLine,
        @JsonIgnore String header,
        String content,
        double score) {

    // Same chunk with a different score (each pipeline stage re-scores).
    public RetrievedChunk withScore(double newScore) {
        return new RetrievedChunk(id, repoId, path, language, kind, symbol, startLine, endLine, header, content, newScore);
    }

    // Canonical citation label "[path:Lstart-Lend]".
    public String citation() {
        return "[" + path + ":L" + startLine + "-L" + endLine + "]";
    }
}
