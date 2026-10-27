package dev.codementor.eval;

import java.util.Locale;
import java.util.Map;

// Renders EvalResults as the Markdown report docs/eval/report.md (tables comparing retrieval strategies, etc.).
public final class EvalReportWriter {

    private EvalReportWriter() {
    }

    // Builds the full Markdown report.
    public static String render(EvalResults r) {
        StringBuilder md = new StringBuilder();
        md.append("# CodeMentor AI - Evaluation Report\n\n");
        md.append("Generated: ").append(r.generatedAt()).append("  \n");
        md.append("Dataset version: ").append(r.datasetVersion()).append(", examples evaluated: ").append(r.examples()).append("\n\n");

        md.append("## Indexed repositories\n\n| Repository | Commit | Files | Chunks |\n|---|---|---:|---:|\n");
        for (EvalResults.RepoStats s : r.repos()) {
            md.append("| ").append(s.slug()).append(" | `").append(s.commit() == null ? "?" : s.commit().substring(0, Math.min(10, s.commit().length())))
                    .append("` | ").append(s.files()).append(" | ").append(s.chunks()).append(" |\n");
        }

        md.append("\n## Retrieval quality by strategy\n\n");
        md.append("| Strategy | Recall@5 | Recall@10 | MRR | p50 latency | p95 latency |\n|---|---:|---:|---:|---:|---:|\n");
        for (EvalResults.StrategyResult s : r.strategies()) {
            md.append("| ").append(s.label()).append(" | ").append(f(s.recallAt5())).append(" | ").append(f(s.recallAt10()))
                    .append(" | ").append(f(s.mrr())).append(" | ").append(s.p50Ms()).append(" ms | ").append(s.p95Ms()).append(" ms |\n");
        }
        md.append("\nRecall@k = share of the expected source files that appear in the top-k retrieved chunks. "
                + "MRR = mean reciprocal rank of the first chunk from an expected file. Latency includes query embedding.\n");

        md.append("\n## Generation quality (LLM-as-judge)\n\n");
        if (r.generation() == null) {
            md.append("Not run in this evaluation (run `./gradlew eval -PevalArgs=\"--generation --sample=10\"` with an LLM provider configured).\n");
        } else {
            EvalResults.GenerationResult g = r.generation();
            md.append("| Metric | Value |\n|---|---:|\n");
            md.append("| Sample size (judged) | ").append(g.sample()).append(" (").append(g.judged()).append(") |\n");
            md.append("| Answering model | ").append(g.provider()).append(" |\n");
            md.append("| Faithfulness (0-1) | ").append(f(g.faithfulness())).append(" |\n");
            md.append("| Answer relevance (0-1) | ").append(f(g.relevance())).append(" |\n");
            md.append("| Citation accuracy | ").append(f(g.citationAccuracy())).append(" |\n");
            md.append("| Answers citing an expected file | ").append(f(g.expectedFileCitedRate())).append(" |\n");
            md.append("| \"I don't know\" rate | ").append(f(g.refusalRate())).append(" |\n");
        }

        md.append("\n## End-to-end latency (cached vs uncached)\n\n");
        if (r.latency() == null) {
            md.append("Not measured in this run (requires --generation).\n");
        } else {
            EvalResults.LatencyResult l = r.latency();
            md.append("| Path | p50 | p95 |\n|---|---:|---:|\n");
            md.append("| Uncached (retrieve + rerank + generate) | ").append(l.uncachedP50Ms()).append(" ms | ").append(l.uncachedP95Ms()).append(" ms |\n");
            md.append("| Semantic cache hit | ").append(l.cachedP50Ms()).append(" ms | ").append(l.cachedP95Ms()).append(" ms |\n");
            md.append("\nCache hit rate on repeated questions: ").append(f(l.cacheHitRate())).append(" over ").append(l.samples()).append(" questions.\n");
        }

        md.append("\n## Ingestion throughput\n\n");
        md.append(r.ingestionChunksPerSecond() == null ? "No ingestion measured.\n"
                : String.format(Locale.ROOT, "%.1f chunks/second (chunk + embed + store, local ONNX embeddings).%n", r.ingestionChunksPerSecond()));

        md.append("\n## CI regression gate\n\n");
        EvalResults.GateResult gate = r.gate();
        md.append("Strategy gated: ").append(gate.strategy()).append("  \nResult: **").append(gate.passed() ? "PASSED" : "FAILED")
                .append("** - ").append(gate.message()).append("\n");

        md.append("\n## Configuration\n\n| Setting | Value |\n|---|---|\n");
        for (Map.Entry<String, Object> e : r.config().entrySet()) {
            md.append("| ").append(e.getKey()).append(" | ").append(e.getValue()).append(" |\n");
        }
        md.append("\nReproduce: `docker compose up -d` then `./gradlew eval` (add `-PevalArgs=\"--generation --sample=10\"` for generation metrics).\n");
        return md.toString();
    }

    // Formats a ratio with 3 decimals.
    private static String f(double v) {
        return String.format(Locale.ROOT, "%.3f", v);
    }
}
