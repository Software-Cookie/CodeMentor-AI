package dev.codementor.ingestion.chunk;

// What a chunk represents; stored in chunk.kind.
public enum ChunkKind {
    // One Java method/constructor/initializer (or one part of a large one).
    METHOD,
    // A Java type skeleton: declaration, fields and member signatures with bodies elided.
    TYPE,
    // A fixed line window (non-Java code, config files, or Java that failed to parse).
    WINDOW,
    // A heading-aware section of a Markdown/text document.
    SECTION
}
