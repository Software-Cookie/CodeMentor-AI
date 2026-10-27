package dev.codementor.ingestion;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

// JDBC access to the repo table.
@Repository
public class RepoRepository {

    private final JdbcTemplate jdbc;

    // Plain JdbcTemplate keeps SQL explicit.
    public RepoRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // Inserts a repository and returns it.
    public Repo create(long ownerId, String name, Repo.RepoSource source, String ghOwner, String ghName, String ref, boolean shared) {
        Long id = jdbc.queryForObject("""
                INSERT INTO repo (owner_id, name, source, github_owner, github_name, git_ref, shared, status)
                VALUES (?, ?, ?, ?, ?, ?, ?, 'NEW') RETURNING id
                """, Long.class, ownerId, name, source.name(), ghOwner, ghName, ref, shared);
        return findById(id).orElseThrow();
    }

    // Finds a repository by id.
    public Optional<Repo> findById(long id) {
        return jdbc.query("SELECT * FROM repo WHERE id = ?", RepoRepository::map, id).stream().findFirst();
    }

    // Finds a user's repository by name (used for idempotent "add the same repo again").
    public Optional<Repo> findByOwnerAndName(long ownerId, String name) {
        return jdbc.query("SELECT * FROM repo WHERE owner_id = ? AND name = ?", RepoRepository::map, ownerId, name)
                .stream().findFirst();
    }

    // Repositories the user may read: own + shared (demo); admins see all.
    public List<Repo> listVisible(long userId, boolean admin) {
        if (admin) {
            return jdbc.query("SELECT * FROM repo ORDER BY updated_at DESC", RepoRepository::map);
        }
        return jdbc.query("SELECT * FROM repo WHERE owner_id = ? OR shared ORDER BY updated_at DESC",
                RepoRepository::map, userId);
    }

    // Most recently indexed READY GitHub repository with this owner/name (for MCP tools).
    public Optional<Repo> findReadyGithub(String ghOwner, String ghName) {
        return jdbc.query("""
                SELECT * FROM repo WHERE source = 'GITHUB' AND status = 'READY'
                  AND lower(github_owner) = lower(?) AND lower(github_name) = lower(?)
                ORDER BY updated_at DESC LIMIT 1
                """, RepoRepository::map, ghOwner, ghName).stream().findFirst();
    }

    // All READY GitHub repositories (listed by the MCP listRepositories tool).
    public List<Repo> listReadyGithub() {
        return jdbc.query("SELECT * FROM repo WHERE source = 'GITHUB' AND status = 'READY' ORDER BY updated_at DESC LIMIT 100",
                RepoRepository::map);
    }

    // Sets the lifecycle status.
    public void updateStatus(long id, Repo.RepoStatus status) {
        jdbc.update("UPDATE repo SET status = ?, updated_at = now() WHERE id = ?", status.name(), id);
    }

    // Records a successful ingestion; bumps index_version only if content changed.
    public void markReady(long id, String ref, String commitSha, boolean changed, int fileCount, int chunkCount) {
        jdbc.update("""
                UPDATE repo SET status = 'READY', git_ref = COALESCE(?, git_ref), commit_sha = COALESCE(?, commit_sha),
                       index_version = index_version + ?, file_count = ?, chunk_count = ?, updated_at = now()
                WHERE id = ?
                """, ref, commitSha, changed ? 1 : 0, fileCount, chunkCount, id);
    }

    // Deletes a repository (cascades to files, chunks, jobs, conversations, agent runs).
    public void delete(long id) {
        jdbc.update("DELETE FROM repo WHERE id = ?", id);
    }

    // Maps a row to Repo.
    private static Repo map(ResultSet rs, int row) throws SQLException {
        return new Repo(rs.getLong("id"), rs.getLong("owner_id"), rs.getString("name"),
                Repo.RepoSource.valueOf(rs.getString("source")), rs.getString("github_owner"), rs.getString("github_name"),
                rs.getString("git_ref"), rs.getString("commit_sha"), rs.getBoolean("shared"),
                Repo.RepoStatus.valueOf(rs.getString("status")), rs.getInt("index_version"), rs.getInt("file_count"),
                rs.getInt("chunk_count"), ts(rs.getTimestamp("created_at")), ts(rs.getTimestamp("updated_at")));
    }

    // Null-safe Timestamp -> Instant.
    private static java.time.Instant ts(Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
