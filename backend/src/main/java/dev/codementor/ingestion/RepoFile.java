package dev.codementor.ingestion;

// A text file ready to be indexed: repository-relative path, detected language, decoded content.
public record RepoFile(String path, String language, String content) {
}
