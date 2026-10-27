package dev.codementor.eval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

// Tests for the evaluation harness pieces that do not need a database: dataset loading/validation, option
// parsing, sampling and Markdown report rendering. Also checks the real golden dataset file in the repository.
class EvalComponentsTest {

    // The committed golden dataset is valid: 50 examples, 2 pinned repos, every example has expected files.
    @Test
    void committedGoldenDatasetIsValid() throws Exception {
        Path path = Path.of("../eval/datasets/golden.json");
        GoldenDataset ds = GoldenDataset.load(path);
        assertThat(ds.examples()).hasSize(50);
        assertThat(ds.repos()).extracting(GoldenDataset.RepoRef::ref).allMatch(ref -> ref.matches("[0-9a-f]{40}"));
        assertThat(ds.examples()).extracting(GoldenDataset.Example::id).doesNotHaveDuplicates();
    }

    // Examples referencing unknown repos or without expected files are rejected.
    @Test
    void rejectsInvalidDatasets(@TempDir Path dir) throws Exception {
        Path bad = dir.resolve("bad.json");
        Files.writeString(bad, """
                {"version":1,"repos":[{"slug":"a/b","url":"u","ref":"r"}],
                 "examples":[{"id":"x","repo":"c/d","question":"q","expectedFiles":["f"],"referenceAnswer":"a","category":"c"}]}
                """);
        assertThatThrownBy(() -> GoldenDataset.load(bad)).hasMessageContaining("unknown repo");
        Files.writeString(bad, """
                {"version":1,"repos":[{"slug":"a/b","url":"u","ref":"r"}],
                 "examples":[{"id":"x","repo":"a/b","question":"q","expectedFiles":[],"referenceAnswer":"a","category":"c"}]}
                """);
        assertThatThrownBy(() -> GoldenDataset.load(bad)).hasMessageContaining("no expected files");
    }

    // Command-line options are parsed; unknown Spring-style arguments are ignored.
    @Test
    void parsesOptions() {
        EvalRunner.Options o = EvalRunner.Options.parse(new String[] {"--subset=20", "--generation", "--sample=5",
                "--multi-query", "--update-baseline", "--skip-gate", "--app.retrieval.reranker=none"});
        assertThat(o.subset()).isEqualTo(20);
        assertThat(o.generation()).isTrue();
        assertThat(o.sample()).isEqualTo(5);
        assertThat(o.multiQuery()).isTrue();
        assertThat(o.updateBaseline()).isTrue();
        assertThat(o.skipGate()).isTrue();
        EvalRunner.Options d = EvalRunner.Options.parse(new String[0]);
        assertThat(d.subset()).isNull();
        assertThat(d.sample()).isEqualTo(10);
    }

    // Sampling is evenly spaced and covers the whole list.
    @Test
    void samplesEvenly() {
        List<GoldenDataset.Example> all = java.util.stream.IntStream.range(0, 10)
                .mapToObj(i -> new GoldenDataset.Example("e" + i, "r", "q", List.of("f"), "a", "c")).toList();
        assertThat(EvalRunner.sample(all, 5)).extracting(GoldenDataset.Example::id).containsExactly("e0", "e2", "e4", "e6", "e8");
        assertThat(EvalRunner.sample(all, 20)).hasSize(10);
    }

    // The report contains every section and formats numbers with three decimals.
    @Test
    void rendersReport() {
        EvalResults results = new EvalResults("2026-01-01T00:00:00Z", 1, 50,
                List.of(new EvalResults.RepoStats("a/b", "0123456789abcdef", 10, 100)),
                Map.of("rrfK", 60),
                List.of(new EvalResults.StrategyResult("HYBRID", "hybrid (RRF)", 0.84, 0.88, 0.718, 26, 191, Map.of())),
                new EvalResults.GenerationResult(10, 9, "ollama", 0.9, 0.8, 0.95, 0.7, 0.1),
                new EvalResults.LatencyResult(10, 30000, 45000, 300, 400, 0.8),
                19.5,
                new EvalResults.GateResult("HYBRID_RERANK", 0.82, 0.82, 0.05, true, "ok"));
        String md = EvalReportWriter.render(results);
        assertThat(md).contains("| hybrid (RRF) | 0.840 | 0.880 | 0.718 | 26 ms | 191 ms |")
                .contains("Faithfulness (0-1) | 0.900").contains("Semantic cache hit | 300 ms")
                .contains("19.5 chunks/second").contains("**PASSED**").contains("`0123456789`");
        EvalResults minimal = new EvalResults("t", 1, 1, List.of(), Map.of(), List.of(), null, null, null,
                new EvalResults.GateResult("X", null, 0, 0.05, true, "skipped"));
        assertThat(EvalReportWriter.render(minimal)).contains("Not run in this evaluation").contains("No ingestion measured");
    }
}
