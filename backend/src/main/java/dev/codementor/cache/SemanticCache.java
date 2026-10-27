package dev.codementor.cache;

import dev.codementor.embedding.VectorMath;
import java.util.Collection;
import java.util.Optional;

// Semantic cache: returns a stored answer when a NEW question is semantically the same as a cached one
// (cosine similarity of question embeddings >= threshold, e.g. 0.95), scoped to (repo, index version) so that
// re-indexing a repository automatically invalidates every answer computed from the old content.
public interface SemanticCache {

    // A cache hit: stored payload (serialized answer), the similarity, and the question that produced it.
    record Hit(String payloadJson, double similarity, String cachedQuestion) {
    }

    // One stored entry.
    record Entry(String question, float[] embedding, String payloadJson, long createdAtMs) {
    }

    // Best entry for this repo/version whose similarity is >= the configured threshold.
    Optional<Hit> lookup(long repoId, int indexVersion, float[] questionEmbedding);

    // Stores an answer.
    void put(long repoId, int indexVersion, String question, float[] questionEmbedding, String payloadJson);

    // Linear scan for the most similar entry (bounded by maxEntriesPerRepo, so O(n * d) with small n).
    static Optional<Hit> best(Collection<Entry> entries, float[] query, double threshold) {
        Entry bestEntry = null;
        double bestSim = -1;
        for (Entry e : entries) {
            if (e.embedding().length != query.length) {
                continue;
            }
            double sim = VectorMath.cosine(e.embedding(), query);
            if (sim > bestSim) {
                bestSim = sim;
                bestEntry = e;
            }
        }
        if (bestEntry == null || bestSim < threshold) {
            return Optional.empty();
        }
        return Optional.of(new Hit(bestEntry.payloadJson(), bestSim, bestEntry.question()));
    }
}
