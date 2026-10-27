package dev.codementor.retrieval;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

// Post-retrieval ranking rules, implemented from scratch:
//   1. Source prior: test files mention the same identifiers as the code they test, so they crowd out the real
//      implementation. Unless the question is about tests, their score is reduced by a configurable factor.
//   2. Per-file diversity: at most N chunks per file in a result list, so one large class cannot occupy every
//      slot and multi-file questions still see each relevant file (a cheap form of MMR).
public final class RankingPolicy {

    private static final Pattern TEST_PATH = Pattern.compile(
            "(^|/)(src/test|src/it|tests?|__tests__|spec)/|(Test|Tests|IT|Spec)\\.(java|kt|scala|groovy)$"
                    + "|_test\\.(go|py)$|(^|/)test_[^/]*\\.py$|\\.(test|spec)\\.[jt]sx?$");
    private static final Pattern MENTIONS_TESTS = Pattern.compile("\\b(tests?|testing|unit test|junit|spec|mock(ito)?)\\b");

    private RankingPolicy() {
    }

    // True for paths that look like test code in common Java/JS/Python/Go layouts.
    public static boolean isTestPath(String path) {
        return TEST_PATH.matcher(path).find();
    }

    // True if the user is asking about tests (then test files are NOT demoted).
    public static boolean asksAboutTests(String query) {
        return MENTIONS_TESTS.matcher(query.toLowerCase(Locale.ROOT)).find();
    }

    // Applies the test-file prior and re-sorts (stable for equal scores).
    // score' = score - |score| * (1 - penalty): works for positive scores (RRF) and signed logits (cross-encoder).
    public static List<RetrievedChunk> applySourcePrior(List<RetrievedChunk> ranked, String query, double penalty) {
        if (penalty >= 1.0 || asksAboutTests(query)) {
            return ranked;
        }
        List<RetrievedChunk> out = new ArrayList<>(ranked.size());
        for (RetrievedChunk c : ranked) {
            out.add(isTestPath(c.path()) ? c.withScore(c.score() - Math.abs(c.score()) * (1 - penalty)) : c);
        }
        out.sort(Comparator.comparingDouble(RetrievedChunk::score).reversed());
        return out;
    }

    // Takes chunks in rank order allowing at most maxPerFile per path; if that yields fewer than limit, fills the
    // remaining slots with the skipped chunks (still in rank order) rather than returning a short list.
    public static List<RetrievedChunk> diversify(List<RetrievedChunk> ranked, int maxPerFile, int limit) {
        List<RetrievedChunk> picked = new ArrayList<>();
        List<RetrievedChunk> skipped = new ArrayList<>();
        Map<String, Integer> perFile = new HashMap<>();
        for (RetrievedChunk c : ranked) {
            if (picked.size() >= limit) {
                break;
            }
            int n = perFile.getOrDefault(c.path(), 0);
            if (n < maxPerFile) {
                picked.add(c);
                perFile.put(c.path(), n + 1);
            } else {
                skipped.add(c);
            }
        }
        for (RetrievedChunk c : skipped) {
            if (picked.size() >= limit) {
                break;
            }
            picked.add(c);
        }
        return picked;
    }
}
