package dev.codementor.ingestion.chunk;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

// Verifies line-window chunking boundaries, overlap, budgets and language/token helpers.
class LineWindowChunkerTest {

    // Windows cover every line, overlap, and respect the token budget.
    @Test
    void windowsCoverAllLinesWithOverlap() {
        String text = IntStream.rangeClosed(1, 100).mapToObj(i -> "line " + i + " some content here")
                .collect(Collectors.joining("\n"));
        List<Chunk> chunks = new LineWindowChunker(100, 0.2).chunk("a.py", "python", text);
        assertThat(chunks.get(0).startLine()).isEqualTo(1);
        assertThat(chunks.get(chunks.size() - 1).endLine()).isEqualTo(100);
        for (int i = 1; i < chunks.size(); i++) {
            assertThat(chunks.get(i).startLine()).isLessThanOrEqualTo(chunks.get(i - 1).endLine());
            assertThat(chunks.get(i).startLine()).isGreaterThan(chunks.get(i - 1).startLine());
        }
        for (Chunk c : chunks) {
            assertThat(TokenEstimator.estimate(c.content())).isLessThanOrEqualTo(100);
        }
    }

    // A single huge line still produces progress (no infinite loop).
    @Test
    void handlesOversizedLine() {
        String text = "x".repeat(5000) + "\nshort\n";
        List<int[]> w = LineWindowChunker.windows(SourceLines.split(text), 0, 2, 50, 0.5);
        assertThat(w).hasSize(2);
        assertThat(w.get(0)).containsExactly(1, 1);
    }

    // Blank-only windows are dropped and CRLF input keeps line numbers.
    @Test
    void skipsBlankWindowsAndNormalizesLineEndings() {
        List<Chunk> chunks = new LineWindowChunker(5, 0).chunk("a.txt", "text", "a\r\n\r\n\r\n\r\nb\r\n");
        assertThat(chunks).extracting(Chunk::content).doesNotContain("");
        assertThat(SourceLines.split("a\r\nb\r\n")).containsExactly("a", "b");
        assertThat(SourceLines.slice(new String[] {"a", "b", "c"}, 2, 9)).isEqualTo("b\nc");
        assertThat(SourceLines.slice(new String[] {"a"}, 3, 2)).isEmpty();
    }

    // Invalid parameters are rejected.
    @Test
    void rejectsInvalidParameters() {
        assertThatThrownBy(() -> new LineWindowChunker(0, 0.1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LineWindowChunker(10, 1.0)).isInstanceOf(IllegalArgumentException.class);
    }

    // Language detection and document classification.
    @Test
    void detectsLanguages() {
        assertThat(Languages.detect("src/Main.java")).isEqualTo("java");
        assertThat(Languages.detect("web/App.tsx")).isEqualTo("typescript");
        assertThat(Languages.detect("Dockerfile")).isEqualTo("dockerfile");
        assertThat(Languages.detect("README.md")).isEqualTo("markdown");
        assertThat(Languages.detect("package-lock.json")).isNull();
        assertThat(Languages.detect("app.min.js")).isNull();
        assertThat(Languages.detect("image.png")).isNull();
        assertThat(Languages.detect("LICENSE")).isNull();
        assertThat(Languages.isDocument("markdown")).isTrue();
        assertThat(Languages.isDocument("java")).isFalse();
        assertThat(TokenEstimator.estimate("abcd")).isEqualTo(1);
        assertThat(TokenEstimator.estimate(null)).isZero();
    }
}
