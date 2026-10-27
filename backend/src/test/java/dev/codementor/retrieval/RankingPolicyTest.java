package dev.codementor.retrieval;

import static org.assertj.core.api.Assertions.assertThat;

import dev.codementor.retrieval.rerank.ModelFiles;
import java.util.List;
import org.junit.jupiter.api.Test;

// Tests for the post-retrieval ranking rules (test-file prior, per-file diversity) and model cache naming.
class RankingPolicyTest {

    // Chunk factory with a path and score.
    private static RetrievedChunk c(long id, String path, double score) {
        return new RetrievedChunk(id, 1, path, "java", "METHOD", null, 1, 2, "", "x", score);
    }

    // Common test-file layouts are recognised; production paths are not.
    @Test
    void detectsTestPaths() {
        assertThat(RankingPolicy.isTestPath("src/test/java/a/OwnerControllerTests.java")).isTrue();
        assertThat(RankingPolicy.isTestPath("gson/src/test/java/com/google/gson/GsonTest.java")).isTrue();
        assertThat(RankingPolicy.isTestPath("web/app.spec.ts")).isTrue();
        assertThat(RankingPolicy.isTestPath("pkg/handler_test.go")).isTrue();
        assertThat(RankingPolicy.isTestPath("tests/test_api.py")).isTrue();
        assertThat(RankingPolicy.isTestPath("src/main/java/a/Owner.java")).isFalse();
        assertThat(RankingPolicy.isTestPath("src/main/java/a/Contest.java")).isFalse();
    }

    // Test files are demoted unless the question is about tests; works for positive and negative scores.
    @Test
    void demotesTestFilesUnlessAsked() {
        List<RetrievedChunk> ranked = List.of(c(1, "src/test/java/FooTest.java", 0.03), c(2, "src/main/java/Foo.java", 0.02));
        assertThat(RankingPolicy.applySourcePrior(ranked, "how does foo work", 0.5)).extracting(RetrievedChunk::id).containsExactly(2L, 1L);
        assertThat(RankingPolicy.applySourcePrior(ranked, "which unit tests cover foo", 0.5)).extracting(RetrievedChunk::id).containsExactly(1L, 2L);
        List<RetrievedChunk> logits = List.of(c(1, "src/test/java/FooTest.java", -1.0), c(2, "src/main/java/Foo.java", -1.4));
        assertThat(RankingPolicy.applySourcePrior(logits, "foo", 0.5)).extracting(RetrievedChunk::id).containsExactly(2L, 1L);
        assertThat(RankingPolicy.applySourcePrior(ranked, "foo", 1.0)).isSameAs(ranked);
    }

    // At most N chunks per file, then backfill with the skipped ones so the list is not short.
    @Test
    void diversifiesPerFile() {
        List<RetrievedChunk> ranked = List.of(c(1, "A", 9), c(2, "A", 8), c(3, "A", 7), c(4, "B", 6), c(5, "C", 5));
        assertThat(RankingPolicy.diversify(ranked, 2, 4)).extracting(RetrievedChunk::id).containsExactly(1L, 2L, 4L, 5L);
        assertThat(RankingPolicy.diversify(ranked, 1, 5)).extracting(RetrievedChunk::id).containsExactly(1L, 4L, 5L, 2L, 3L);
        assertThat(RankingPolicy.diversify(List.of(), 2, 3)).isEmpty();
    }

    // Cache names depend on the URI, so different models never share a cached file.
    @Test
    void modelCacheNamesAreUriSpecific() {
        String a = ModelFiles.cacheName("cross-encoder", "https://h/model.onnx");
        String b = ModelFiles.cacheName("cross-encoder", "https://h/model_qint8.onnx");
        assertThat(a).startsWith("cross-encoder-").endsWith(".onnx").isNotEqualTo(b);
        assertThat(ModelFiles.cacheName("tok", "https://h/tokenizer.json")).endsWith(".json");
        assertThat(ModelFiles.ensure("C:/models/x.onnx", "unused", "x").toString()).contains("x.onnx");
    }
}
