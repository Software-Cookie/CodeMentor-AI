package dev.codementor.generation;

import dev.codementor.guardrails.Citation;
import java.util.List;
import java.util.Map;
import java.util.UUID;

// Response of POST /api/chat (and the final "done" event of the SSE stream).
public record ChatAnswer(
        UUID conversationId,
        String answer,
        List<Citation> citations,
        List<SourceRef> sources,
        boolean cached,
        Double cacheSimilarity,
        String provider,
        String strategy,
        List<String> queries,
        Map<String, Long> timingsMs,
        long totalMs) {

    // A retrieved source shown in the citations side panel.
    public record SourceRef(long chunkId, String path, int startLine, int endLine, String symbol, String language, double score) {
    }

    // Copy marked as served from the semantic cache, attached to the caller's conversation.
    public ChatAnswer asCacheHit(UUID newConversationId, double similarity, long elapsedMs) {
        return new ChatAnswer(newConversationId, answer, citations, sources, true, similarity, provider, strategy,
                queries, Map.of("cache", elapsedMs), elapsedMs);
    }
}
