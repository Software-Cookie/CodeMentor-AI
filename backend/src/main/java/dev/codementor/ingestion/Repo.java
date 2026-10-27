package dev.codementor.ingestion;

import java.time.Instant;

// A repository (GitHub repo or a collection of uploaded documents) that a user can query.
// indexVersion increases whenever indexed content changes; the semantic cache keys on it so stale answers die.
public record Repo(
        long id,
        long ownerId,
        String name,
        RepoSource source,
        String githubOwner,
        String githubName,
        String gitRef,
        String commitSha,
        boolean shared,
        RepoStatus status,
        int indexVersion,
        int fileCount,
        int chunkCount,
        Instant createdAt,
        Instant updatedAt) {

    // Where a repository's content comes from.
    public enum RepoSource { GITHUB, UPLOAD }

    // Lifecycle of a repository index.
    public enum RepoStatus { NEW, INDEXING, READY, FAILED }

    // "owner/name" for GitHub repos (used by MCP tools and gitLog).
    public String githubSlug() {
        return githubOwner == null ? null : githubOwner + "/" + githubName;
    }
}
