package dev.codementor.retrieval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.codementor.eval.RetrievalMetrics;
import java.util.List;
import org.junit.jupiter.api.Test;

// Unit tests for the from-scratch retrieval pieces: RRF, identifier tokenisation, filters and IR metrics.
class RetrievalUnitTest {

    // Builds a chunk with only an id and path (other fields irrelevant here).
    private static RetrievedChunk c(long id, String path) {
        return new RetrievedChunk(id, 1, path, "java", "METHOD", null, 1, 2, "", "x", 0);
    }

    // Documents found by BOTH retrievers beat a document ranked first by only one of them.
    // Note 1/61 + 1/63 (ranks 1 and 3) slightly beats 2/62 (rank 2 twice): the RRF curve is convex.
    @Test
    void rrfRewardsAgreementBetweenRankings() {
        List<RetrievedChunk> vector = List.of(c(1, "a"), c(2, "b"), c(3, "c"));
        List<RetrievedChunk> keyword = List.of(c(4, "d"), c(2, "b"), c(1, "a"));
        List<RetrievedChunk> fused = ReciprocalRankFusion.fuse(List.of(vector, keyword), 60);
        assertThat(fused).extracting(RetrievedChunk::id).containsExactly(1L, 2L, 4L, 3L);
        assertThat(fused.get(0).score()).isEqualTo(1.0 / 61 + 1.0 / 63);
        assertThat(fused.get(1).score()).isEqualTo(1.0 / 62 + 1.0 / 62);
        assertThat(fused.get(2).score()).isEqualTo(1.0 / 61);
    }

    // Ties are broken deterministically by id; k must be non-negative.
    @Test
    void rrfIsDeterministicAndValidatesK() {
        List<RetrievedChunk> fused = ReciprocalRankFusion.fuse(List.of(List.of(c(9, "x")), List.of(c(5, "y"))), 60);
        assertThat(fused).extracting(RetrievedChunk::id).containsExactly(5L, 9L);
        assertThat(ReciprocalRankFusion.fuse(List.of(), 60)).isEmpty();
        assertThatThrownBy(() -> ReciprocalRankFusion.fuse(List.of(), -1)).isInstanceOf(IllegalArgumentException.class);
    }

    // camelCase, PascalCase acronyms and snake_case are split into parts.
    @Test
    void splitsIdentifiers() {
        assertThat(IdentifierTokenizer.splitIdentifier("validateJwtToken")).containsExactly("validate", "jwt", "token");
        assertThat(IdentifierTokenizer.splitIdentifier("HTTPServerConfig")).containsExactly("http", "server", "config");
        assertThat(IdentifierTokenizer.splitIdentifier("MAX_RETRY_COUNT")).containsExactly("max", "retry", "count");
        assertThat(IdentifierTokenizer.splitIdentifier("simple")).isEmpty();
    }

    // The indexed text keeps the original and appends split parts once.
    @Test
    void expandsTextForIndex() {
        String expanded = IdentifierTokenizer.expandForIndex("Owner findByLastName(String lastName)");
        assertThat(expanded).startsWith("Owner findByLastName(String lastName)").contains("find by last name");
        assertThat(IdentifierTokenizer.expandForIndex("plain words")).isEqualTo("plain words");
    }

    // Query terms drop stopwords, keep identifiers and parts; the tsquery ORs safe tokens only.
    @Test
    void buildsSafeOrQuery() {
        List<String> terms = IdentifierTokenizer.queryTerms("Where is the JwtDecoder validated?");
        assertThat(terms).contains("jwtdecoder", "jwt", "decoder", "validated").doesNotContain("where", "is", "the");
        String q = IdentifierTokenizer.toTsQuery("drop table'; -- owners & pets | !x");
        assertThat(q).matches("[a-z0-9 |]+");
        assertThat(q).contains("owners").contains("pets");
        assertThat(IdentifierTokenizer.toTsQuery("is the a")).isEmpty();
    }

    // Filters validate input and escape LIKE wildcards.
    @Test
    void filtersValidateAndEscape() {
        assertThat(new SearchFilters("java", "src/main_x/").likePattern()).isEqualTo("src/main\\_x/%");
        assertThat(new SearchFilters(" ", "").language()).isNull();
        assertThat(SearchFilters.NONE.likePattern()).isNull();
        assertThatThrownBy(() -> new SearchFilters("java; drop", null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SearchFilters(null, "../etc")).isInstanceOf(IllegalArgumentException.class);
    }

    // Recall@k, MRR and percentiles computed by hand.
    @Test
    void computesIrMetrics() {
        List<String> ranked = List.of("a/X.java", "b/Y.java", "a/X.java", "c/Z.java");
        assertThat(RetrievalMetrics.recallAtK(ranked, List.of("a/X.java", "c/Z.java"), 2)).isEqualTo(0.5);
        assertThat(RetrievalMetrics.recallAtK(ranked, List.of("a/X.java", "c/Z.java"), 4)).isEqualTo(1.0);
        assertThat(RetrievalMetrics.recallAtK(ranked, List.of(), 4)).isZero();
        assertThat(RetrievalMetrics.reciprocalRank(ranked, List.of("b/Y.java"))).isEqualTo(0.5);
        assertThat(RetrievalMetrics.reciprocalRank(ranked, List.of("none"))).isZero();
        assertThat(RetrievalMetrics.mean(List.of(1.0, 0.0))).isEqualTo(0.5);
        assertThat(RetrievalMetrics.mean(List.of())).isZero();
        assertThat(RetrievalMetrics.percentile(List.of(5L, 1L, 3L, 2L, 4L), 50)).isEqualTo(3L);
        assertThat(RetrievalMetrics.percentile(List.of(5L, 1L, 3L, 2L, 4L), 95)).isEqualTo(5L);
        assertThat(RetrievalMetrics.percentile(List.of(), 95)).isZero();
    }

    // Citation helper and strategy labels.
    @Test
    void chunkCitationAndLabels() {
        assertThat(new RetrievedChunk(1, 1, "src/A.java", "java", "METHOD", "A#a()", 10, 42, "", "x", 0).citation())
                .isEqualTo("[src/A.java:L10-L42]");
        assertThat(RetrievalStrategy.HYBRID_RERANK.label()).isEqualTo("hybrid + rerank");
        assertThat(new RetrievalResult(List.of(), List.of("q"), RetrievalStrategy.HYBRID, "none", java.util.Map.of()).isEmpty()).isTrue();
    }
}
