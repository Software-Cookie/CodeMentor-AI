package dev.codementor.retrieval;

import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

// Reciprocal Rank Fusion, implemented from scratch (Cormack, Clarke & Buettcher, SIGIR 2009).
//
//   RRF(d) = sum over rankings r of  1 / (k + rank_r(d))      (rank is 1-based; k = 60 by default)
//
// Why RRF instead of adding raw scores? Cosine similarity (0..1) and ts_rank_cd (unbounded, tiny numbers) live
// on incompatible scales; RRF only uses ranks, so it needs no score normalisation or tuning. k dampens the
// advantage of the very top ranks: with k = 60, rank 1 scores 1/61 and rank 10 scores 1/70, so a document that
// is decent in BOTH lists beats one that is top in only one list.
public final class ReciprocalRankFusion {

    private ReciprocalRankFusion() {
    }

    // Fuses several rankings into one list sorted by RRF score (ties broken by chunk id for determinism).
    public static List<RetrievedChunk> fuse(List<List<RetrievedChunk>> rankings, int k) {
        if (k < 0) {
            throw new IllegalArgumentException("k must be >= 0");
        }
        Map<Long, Double> scores = new HashMap<>();
        Map<Long, RetrievedChunk> byId = new LinkedHashMap<>();
        for (List<RetrievedChunk> ranking : rankings) {
            for (int i = 0; i < ranking.size(); i++) {
                RetrievedChunk chunk = ranking.get(i);
                scores.merge(chunk.id(), 1.0 / (k + i + 1), Double::sum);
                byId.putIfAbsent(chunk.id(), chunk);
            }
        }
        return byId.values().stream()
                .map(c -> c.withScore(scores.get(c.id())))
                .sorted(Comparator.comparingDouble(RetrievedChunk::score).reversed()
                        .thenComparingLong(RetrievedChunk::id))
                .toList();
    }
}
