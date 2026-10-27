package dev.codementor.eval;

import java.util.List;
import java.util.Map;

// Everything one evaluation run measured. Serialised to docs/eval/results.json (read by the UI eval dashboard)
// and rendered to docs/eval/report.md.
public record EvalResults(
        String generatedAt,
        int datasetVersion,
        int examples,
        List<RepoStats> repos,
        Map<String, Object> config,
        List<StrategyResult> strategies,
        GenerationResult generation,
        LatencyResult latency,
        Double ingestionChunksPerSecond,
        GateResult gate) {

    // Index statistics of one evaluated repository.
    public record RepoStats(String slug, String commit, int files, int chunks) {
    }

    // Retrieval quality and latency of one strategy.
    public record StrategyResult(String strategy, String label, double recallAt5, double recallAt10, double mrr,
                                 long p50Ms, long p95Ms, Map<String, Double> perExampleRecallAt5) {
    }

    // Generation quality measured with LLM-as-judge on a sample.
    public record GenerationResult(int sample, int judged, String provider, double faithfulness, double relevance,
                                   double citationAccuracy, double expectedFileCitedRate, double refusalRate) {
    }

    // End-to-end answer latency, uncached vs cached (semantic cache), in milliseconds.
    public record LatencyResult(int samples, long uncachedP50Ms, long uncachedP95Ms, long cachedP50Ms, long cachedP95Ms,
                                double cacheHitRate) {
    }

    // CI regression gate on recall@5 of the best strategy.
    public record GateResult(String strategy, Double baselineRecallAt5, double currentRecallAt5, double maxDrop,
                             boolean passed, String message) {
    }
}
