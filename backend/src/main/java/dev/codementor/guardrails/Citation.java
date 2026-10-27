package dev.codementor.guardrails;

// A citation found in a model answer, e.g. [src/Foo.java:L10-L42], and whether it is backed by retrieved evidence.
public record Citation(String raw, String path, int startLine, int endLine, boolean valid) {
}
