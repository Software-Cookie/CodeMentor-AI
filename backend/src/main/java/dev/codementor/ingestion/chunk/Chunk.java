package dev.codementor.ingestion.chunk;

// A retrievable unit of text produced by a chunker.
//   header  : context prepended for embedding/keyword search (file, package, imports, enclosing type or section)
//   content : the source text; for METHOD/WINDOW/SECTION it is exactly lines startLine..endLine (1-based, inclusive);
//             for TYPE skeletons it already carries "NN| " line-number prefixes because body lines are elided
//   symbol  : human-readable identity, e.g. "OwnerController#showOwner(int)" or a Markdown heading path
public record Chunk(
        String path,
        String language,
        ChunkKind kind,
        String symbol,
        int startLine,
        int endLine,
        String header,
        String content) {

    // Text that is embedded. MiniLM reads only 256 word pieces, so the context is a compact label (symbol + path)
    // instead of the full header with its imports list, leaving the token budget for the code itself.
    // (The full header still feeds keyword search and the LLM prompt.)
    public String embeddingText() {
        return compactLabel(symbol, path) + "\n" + content;
    }

    // "// OwnerController#showOwner(int) | src/main/java/.../OwnerController.java"
    public static String compactLabel(String symbol, String path) {
        return "// " + (symbol == null || symbol.equals(path) ? "" : symbol + " | ") + path;
    }
}
