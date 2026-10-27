package dev.codementor.ingestion.chunk;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

// Verifies AST-aware Java chunking: one chunk per method/constructor with exact line boundaries, Javadoc and
// annotations included, context headers, skeletons with elided bodies, large-method splitting and parse fallback.
class JavaAstChunkerTest {

    private static final String SOURCE = """
            package com.example.owner;

            import java.util.List;
            import org.springframework.stereotype.Controller;

            @Controller
            public class OwnerController {

                private final OwnerRepository owners;

                public OwnerController(OwnerRepository owners) {
                    this.owners = owners;
                }

                /**
                 * Finds owners by last name.
                 */
                @GetMapping("/owners")
                public List<Owner> find(String lastName) {
                    return owners.findByLastName(lastName);
                }

                static class Helper {
                    int twice(int x) {
                        return 2 * x;
                    }
                }
            }
            """;

    private final JavaAstChunker chunker = new JavaAstChunker(450, 0.15);

    // Constructor and method chunks have exact 1-based line ranges, including Javadoc and annotations.
    @Test
    void emitsOneChunkPerCallableWithExactLines() {
        List<Chunk> chunks = chunker.chunk("src/OwnerController.java", SOURCE);
        Chunk ctor = bySymbol(chunks, "OwnerController#OwnerController(OwnerRepository)");
        assertThat(ctor.startLine()).isEqualTo(11);
        assertThat(ctor.endLine()).isEqualTo(13);
        assertThat(ctor.kind()).isEqualTo(ChunkKind.METHOD);

        Chunk find = bySymbol(chunks, "OwnerController#find(String)");
        assertThat(find.startLine()).isEqualTo(15); // Javadoc start
        assertThat(find.endLine()).isEqualTo(21);
        assertThat(find.content()).contains("Finds owners by last name", "@GetMapping", "findByLastName");
        assertThat(find.content().split("\n")).hasSize(find.endLine() - find.startLine() + 1);
    }

    // The header names file, package, imports and the enclosing type signature.
    @Test
    void addsContextHeader() {
        Chunk find = bySymbol(chunker.chunk("src/OwnerController.java", SOURCE), "OwnerController#find(String)");
        assertThat(find.header())
                .contains("// File: src/OwnerController.java")
                .contains("// Package: com.example.owner")
                .contains("java.util.List")
                .contains("@Controller public class OwnerController");
        // The embedding text uses a compact label (symbol | path) instead of the long header (ADR-002).
        assertThat(find.embeddingText()).startsWith("// OwnerController#find(String) | src/OwnerController.java\n")
                .doesNotContain("// Imports:");
    }

    // Nested types get qualified symbols and their own chunks.
    @Test
    void handlesNestedTypes() {
        List<Chunk> chunks = chunker.chunk("src/OwnerController.java", SOURCE);
        Chunk twice = bySymbol(chunks, "OwnerController.Helper#twice(int)");
        assertThat(twice.startLine()).isEqualTo(24);
        assertThat(twice.endLine()).isEqualTo(26);
        assertThat(chunks).anyMatch(c -> c.kind() == ChunkKind.TYPE && c.symbol().equals("OwnerController.Helper"));
    }

    // The skeleton keeps fields and signatures with real line numbers but omits method bodies.
    @Test
    void skeletonElidesBodies() {
        Chunk skeleton = chunker.chunk("src/OwnerController.java", SOURCE).stream()
                .filter(c -> c.kind() == ChunkKind.TYPE && c.symbol().equals("OwnerController")).findFirst().orElseThrow();
        assertThat(skeleton.content())
                .contains("9|     private final OwnerRepository owners;")
                .contains("19|     public List<Owner> find(String lastName) {")
                .contains("omitted")
                .doesNotContain("return owners.findByLastName");
        assertThat(skeleton.startLine()).isEqualTo(6);
        assertThat(skeleton.endLine()).isEqualTo(28);
    }

    // A method larger than the budget is split into overlapping parts that together cover every line.
    @Test
    void splitsLargeMethodsWithOverlap() {
        String body = IntStream.rangeClosed(1, 120).mapToObj(i -> "        int v" + i + " = compute(" + i + ", \"padding text\");")
                .collect(Collectors.joining("\n"));
        String src = "class Big {\n    void huge() {\n" + body + "\n    }\n}\n";
        List<Chunk> parts = new JavaAstChunker(200, 0.15).chunk("Big.java", src).stream()
                .filter(c -> c.symbol().startsWith("Big#huge()")).toList();
        assertThat(parts.size()).isGreaterThan(1);
        assertThat(parts.get(0).symbol()).contains("[part 1/" + parts.size() + "]");
        assertThat(parts.get(0).startLine()).isEqualTo(2);
        assertThat(parts.get(parts.size() - 1).endLine()).isEqualTo(123);
        for (int i = 1; i < parts.size(); i++) {
            assertThat(parts.get(i).startLine()).isLessThanOrEqualTo(parts.get(i - 1).endLine()); // overlap
        }
    }

    // Unparseable Java still gets indexed via line windows.
    @Test
    void fallsBackToLineWindowsOnSyntaxError() {
        List<Chunk> chunks = chunker.chunk("Broken.java", "class Broken {\n  void x( {\n}\n");
        assertThat(chunks).isNotEmpty().allMatch(c -> c.kind() == ChunkKind.WINDOW);
    }

    // Interfaces and records are supported; abstract methods become METHOD chunks.
    @Test
    void handlesInterfacesAndRecords() {
        String src = """
                package p;
                public interface Repo extends Base<String> {
                    String findName(int id);
                }
                record Point(int x, int y) implements Shape {
                    Point {
                        if (x < 0) throw new IllegalArgumentException();
                    }
                }
                """;
        List<Chunk> chunks = chunker.chunk("Repo.java", src);
        assertThat(bySymbol(chunks, "Repo#findName(int)").startLine()).isEqualTo(3);
        assertThat(chunks).anyMatch(c -> c.symbol().equals("Point#Point(compact)"));
        assertThat(JavaAstChunker.typeSignature(new com.github.javaparser.JavaParser(new com.github.javaparser.ParserConfiguration()
                .setLanguageLevel(com.github.javaparser.ParserConfiguration.LanguageLevel.JAVA_21)).parse(src).getResult().orElseThrow()
                .getType(0))).isEqualTo("public interface Repo extends Base<String>");
    }

    // Finds a chunk by symbol or fails with the available symbols.
    private static Chunk bySymbol(List<Chunk> chunks, String symbol) {
        return chunks.stream().filter(c -> symbol.equals(c.symbol())).findFirst()
                .orElseThrow(() -> new AssertionError(symbol + " not in " + chunks.stream().map(Chunk::symbol).toList()));
    }
}
