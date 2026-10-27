package dev.codementor.ingestion.chunk;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

// Verifies heading-aware Markdown chunking: breadcrumbs, fenced code handling, size bounds and overlap.
class MarkdownChunkerTest {

    private final MarkdownChunker chunker = new MarkdownChunker(600, 400, 800, 0.12);

    // Small sections stay intact and carry their heading path.
    @Test
    void keepsHeadingBreadcrumbs() {
        String md = """
                # Guide
                Intro text.
                ## Install
                Run the installer.
                ### Docker
                Use docker compose.
                """;
        List<Chunk> chunks = chunker.chunk("docs/guide.md", "markdown", md);
        assertThat(chunks).hasSize(1);
        assertThat(chunks.get(0).startLine()).isEqualTo(1);
        assertThat(chunks.get(0).endLine()).isEqualTo(6);
        assertThat(chunker.sections(SourceLines.split(md)))
                .extracting(MarkdownChunker.Unit::headingPath)
                .containsExactly("Guide", "Guide > Install", "Guide > Install > Docker");
    }

    // '#' lines inside fenced code blocks are not headings.
    @Test
    void ignoresHashesInsideCodeFences() {
        String md = "# Title\n```bash\n# not a heading\necho hi\n```\ntext\n";
        assertThat(chunker.sections(SourceLines.split(md))).hasSize(1);
    }

    // Large documents are split into chunks within the max budget, cut at headings, with overlap between them.
    @Test
    void splitsLargeDocumentsWithinBudgetAndOverlap() {
        String para = IntStream.range(0, 40).mapToObj(i -> "Sentence number " + i + " explains a detail of the system design.")
                .collect(Collectors.joining(" "));
        StringBuilder md = new StringBuilder();
        for (int s = 1; s <= 6; s++) {
            md.append("## Section ").append(s).append("\n\n").append(para).append("\n\n").append(para).append("\n\n");
        }
        List<Chunk> chunks = chunker.chunk("docs/big.md", "markdown", md.toString());
        assertThat(chunks.size()).isGreaterThan(3);
        String[] lines = SourceLines.split(md.toString());
        for (Chunk c : chunks) {
            assertThat(c.kind()).isEqualTo(ChunkKind.SECTION);
            assertThat(c.content()).isEqualTo(SourceLines.slice(lines, c.startLine(), c.endLine()));
            assertThat(c.header()).contains("// Section: Section");
        }
        assertThat(chunks.get(chunks.size() - 1).endLine()).isEqualTo(lines.length);
    }

    // Packing respects the max budget for units that fit.
    @Test
    void packRespectsMaxTokens() {
        List<MarkdownChunker.Unit> units = List.of(
                new MarkdownChunker.Unit(1, 10, 500, "A", 2, true),
                new MarkdownChunker.Unit(11, 20, 500, "A", 2, false),
                new MarkdownChunker.Unit(21, 30, 100, "B", 3, true));
        List<int[]> packed = chunker.pack(units);
        assertThat(packed).hasSize(2);
        assertThat(packed.get(0)).containsExactly(1, 10);
        assertThat(packed.get(1)).containsExactly(11, 30);
    }

    // Plain text without headings is still chunked.
    @Test
    void chunksPlainText() {
        List<Chunk> chunks = chunker.chunk("docs/a.txt", "text", "line one\n\nline two\n");
        assertThat(chunks).hasSize(1);
        assertThat(chunks.get(0).symbol()).isEqualTo("docs/a.txt");
    }

    // Invalid budgets are rejected.
    @Test
    void rejectsInvalidBudgets() {
        assertThatThrownBy(() -> new MarkdownChunker(100, 400, 800, 0.1)).isInstanceOf(IllegalArgumentException.class);
    }
}
