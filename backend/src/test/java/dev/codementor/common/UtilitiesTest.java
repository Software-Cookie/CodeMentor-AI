package dev.codementor.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.codementor.cache.InMemorySemanticCache;
import dev.codementor.cache.SemanticCache;
import dev.codementor.config.AppProperties;
import dev.codementor.embedding.VectorMath;
import dev.codementor.generation.ContextBudget;
import dev.codementor.generation.GroundedPrompt;
import dev.codementor.generation.ThinkTagFilter;
import dev.codementor.retrieval.RetrievedChunk;
import java.time.Duration;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

// Tests for small shared utilities: hashing, JSON extraction, vector math, semantic cache, prompt helpers.
class UtilitiesTest {

    // SHA-256 matches a known vector.
    @Test
    void hashesWithSha256() {
        assertThat(Hashing.sha256("abc")).isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    }

    // JSON is found inside fences, prose and after <think> blocks.
    @Test
    void extractsJsonFromLlmOutput() {
        assertThat(LlmJson.extract("```json\n{\"a\":1}\n```").orElseThrow().get("a").asInt()).isEqualTo(1);
        assertThat(LlmJson.extract("<think>hmm {no}</think> Sure! [\"q1\",\"q2\"] done").orElseThrow().size()).isEqualTo(2);
        assertThat(LlmJson.extract("no json here")).isEmpty();
        assertThat(LlmJson.extract("")).isEmpty();
        assertThat(LlmJson.stripThinking("<think>x</think>answer")).isEqualTo("answer");
        assertThat(LlmJson.stripThinking(null)).isEmpty();
    }

    // Cosine similarity and Base64 float round trip.
    @Test
    void computesCosineAndSerializesVectors() {
        assertThat(VectorMath.cosine(new float[] {1, 0}, new float[] {1, 0})).isEqualTo(1.0);
        assertThat(VectorMath.cosine(new float[] {1, 0}, new float[] {0, 1})).isEqualTo(0.0);
        assertThat(VectorMath.cosine(new float[] {1, 0}, new float[] {-1, 0})).isEqualTo(-1.0);
        assertThat(VectorMath.cosine(new float[] {0, 0}, new float[] {1, 0})).isZero();
        assertThatThrownBy(() -> VectorMath.cosine(new float[1], new float[2])).isInstanceOf(IllegalArgumentException.class);
        float[] v = {0.25f, -1.5f, 3f};
        assertThat(VectorMath.fromBase64(VectorMath.toBase64(v))).containsExactly(v);
        assertThat(VectorMath.toPgVector(v)).isEqualTo("[0.25,-1.5,3.0]");
    }

    // The cache returns near-duplicates above the threshold, isolates versions and evicts at capacity.
    @Test
    void semanticCacheMatchesBySimilarity() {
        InMemorySemanticCache cache = new InMemorySemanticCache(new AppProperties.Cache(true, 0.95, 2, Duration.ofHours(1)));
        cache.put(1, 1, "where is jwt validated", new float[] {1, 0, 0}, "{\"a\":1}");
        assertThat(cache.lookup(1, 1, new float[] {0.99f, 0.05f, 0})).isPresent();
        assertThat(cache.lookup(1, 1, new float[] {0.5f, 0.5f, 0})).isEmpty();
        assertThat(cache.lookup(1, 2, new float[] {1, 0, 0})).isEmpty(); // re-indexed -> new version -> miss
        assertThat(cache.lookup(2, 1, new float[] {1, 0, 0})).isEmpty();
        cache.put(1, 1, "q2", new float[] {0, 1, 0}, "{}");
        cache.put(1, 1, "q3", new float[] {0, 0, 1}, "{}");
        assertThat(cache.lookup(1, 1, new float[] {1, 0, 0})).isEmpty(); // oldest evicted
        SemanticCache.Hit hit = cache.lookup(1, 1, new float[] {0, 0, 1}).orElseThrow();
        assertThat(hit.cachedQuestion()).isEqualTo("q3");
        assertThat(SemanticCache.best(List.of(), new float[] {1}, 0.9)).isEmpty();
    }

    // Reasoning blocks are hidden even when tags are split across streamed fragments.
    @Test
    void filtersThinkTagsAcrossChunks() {
        ThinkTagFilter f = new ThinkTagFilter();
        StringBuilder out = new StringBuilder();
        for (String part : List.of("Hel", "lo <th", "ink>secret ", "reasoning</thi", "nk> world", " <", "b>")) {
            out.append(f.accept(part));
        }
        out.append(f.flush());
        assertThat(out.toString()).isEqualTo("Hello  world <b>");
    }

    // Context budget keeps a best-first prefix and truncates a single oversized chunk with a correct end line.
    @Test
    void fitsContextBudget() {
        String big = IntStream.range(0, 400).mapToObj(i -> "line " + i).collect(Collectors.joining("\n"));
        RetrievedChunk a = new RetrievedChunk(1, 1, "A.java", "java", "METHOD", null, 10, 409, "", big, 0);
        RetrievedChunk b = new RetrievedChunk(2, 1, "B.java", "java", "METHOD", null, 1, 1, "", "x", 0);
        List<RetrievedChunk> fitted = ContextBudget.fit(List.of(a, b), 200);
        assertThat(fitted).hasSize(1);
        RetrievedChunk cut = fitted.get(0);
        assertThat(cut.endLine()).isEqualTo(cut.startLine() + cut.content().split("\n").length - 1).isLessThan(409);
        assertThat(ContextBudget.fit(List.of(b, b), 1000)).hasSize(2);
    }

    // The grounded prompt numbers lines with real line numbers and embeds ready-made citations.
    @Test
    void rendersGroundedContext() {
        RetrievedChunk c = new RetrievedChunk(1, 1, "src/A.java", "java", "METHOD", "A#run()", 7, 8, "", "int x;\nrun();", 0);
        String ctx = GroundedPrompt.formatContext(List.of(c));
        assertThat(ctx).contains("cite=\"[src/A.java:L7-L8]\"").contains("7| int x;").contains("8| run();");
        assertThat(GroundedPrompt.user("Q?", List.of(c))).startsWith("<context>").contains("Question: Q?");
        assertThat(GroundedPrompt.system("repo")).contains(GroundedPrompt.I_DONT_KNOW).contains("\"repo\"");
    }

    // ApiException helpers map to the right HTTP statuses.
    @Test
    void apiExceptionHelpers() {
        assertThat(ApiException.notFound("X").status().value()).isEqualTo(404);
        assertThat(ApiException.forbidden("x").status().value()).isEqualTo(403);
        assertThat(ApiException.conflict("x").status().value()).isEqualTo(409);
        assertThat(ApiException.badRequest("x").getMessage()).isEqualTo("x");
    }
}
