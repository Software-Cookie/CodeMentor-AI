package dev.codementor.eval;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

// Information-retrieval metrics, implemented from scratch.
//
//   Recall@k = |relevant files that appear in the top-k results| / |relevant files|
//              "did we put the evidence in front of the LLM at all?"  (the LLM cannot cite what it never saw)
//   MRR      = mean over queries of 1 / rank(first relevant result), 0 if none in the list
//              "how high is the first useful result?"  (rank 1 -> 1.0, rank 2 -> 0.5, rank 4 -> 0.25)
//   Percentile p (nearest-rank): sort, take element ceil(p/100 * n) (1-based).
public final class RetrievalMetrics {

    private RetrievalMetrics() {
    }

    // Recall of the expected files within the first k ranked paths (paths may repeat: chunks of the same file).
    public static double recallAtK(List<String> rankedPaths, Collection<String> expected, int k) {
        if (expected.isEmpty()) {
            return 0;
        }
        Set<String> found = new HashSet<>();
        for (int i = 0; i < Math.min(k, rankedPaths.size()); i++) {
            String path = rankedPaths.get(i);
            for (String e : expected) {
                if (matches(path, e)) {
                    found.add(e);
                }
            }
        }
        return (double) found.size() / expected.size();
    }

    // Reciprocal rank of the first result that belongs to an expected file.
    public static double reciprocalRank(List<String> rankedPaths, Collection<String> expected) {
        for (int i = 0; i < rankedPaths.size(); i++) {
            for (String e : expected) {
                if (matches(rankedPaths.get(i), e)) {
                    return 1.0 / (i + 1);
                }
            }
        }
        return 0;
    }

    // Arithmetic mean (0 for an empty list).
    public static double mean(Collection<Double> values) {
        return values.isEmpty() ? 0 : values.stream().mapToDouble(Double::doubleValue).sum() / values.size();
    }

    // Nearest-rank percentile, e.g. percentile(latencies, 95).
    public static long percentile(Collection<Long> values, double p) {
        if (values.isEmpty()) {
            return 0;
        }
        List<Long> sorted = new ArrayList<>(values);
        sorted.sort(Long::compare);
        int rank = (int) Math.ceil(p / 100.0 * sorted.size());
        return sorted.get(Math.max(0, Math.min(sorted.size() - 1, rank - 1)));
    }

    // A result path matches an expected file if equal (expected paths are repository-relative).
    static boolean matches(String path, String expected) {
        return path.equals(expected) || path.endsWith("/" + expected);
    }
}
