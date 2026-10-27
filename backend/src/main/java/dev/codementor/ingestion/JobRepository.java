package dev.codementor.ingestion;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

// JDBC access to ingestion_job. The table is the source of truth for job state, so progress survives
// across requests and a restart can detect jobs that were interrupted.
@Repository
public class JobRepository {

    private final JdbcTemplate jdbc;

    // Plain JdbcTemplate.
    public JobRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // Creates a QUEUED job for a repository.
    public IngestionJob create(long repoId) {
        Long id = jdbc.queryForObject("INSERT INTO ingestion_job (repo_id, status) VALUES (?, 'QUEUED') RETURNING id",
                Long.class, repoId);
        return findById(id).orElseThrow();
    }

    // Finds a job by id.
    public Optional<IngestionJob> findById(long id) {
        return jdbc.query("SELECT * FROM ingestion_job WHERE id = ?", JobRepository::map, id).stream().findFirst();
    }

    // Latest jobs for a repository.
    public List<IngestionJob> listByRepo(long repoId, int limit) {
        return jdbc.query("SELECT * FROM ingestion_job WHERE repo_id = ? ORDER BY created_at DESC, id DESC LIMIT ?",
                JobRepository::map, repoId, limit);
    }

    // True if a QUEUED/RUNNING job exists for the repository (prevents two concurrent indexers).
    public boolean hasActiveJob(long repoId) {
        Integer n = jdbc.queryForObject(
                "SELECT count(*) FROM ingestion_job WHERE repo_id = ? AND status IN ('QUEUED', 'RUNNING')", Integer.class, repoId);
        return n != null && n > 0;
    }

    // QUEUED -> RUNNING.
    public void markRunning(long id) {
        jdbc.update("UPDATE ingestion_job SET status = 'RUNNING', started_at = now() WHERE id = ?", id);
    }

    // Sets the number of files to process.
    public void setTotal(long id, int totalFiles) {
        jdbc.update("UPDATE ingestion_job SET total_files = ? WHERE id = ?", totalFiles, id);
    }

    // Updates progress counters.
    public void progress(long id, int processed, int skipped, int chunks) {
        jdbc.update("UPDATE ingestion_job SET processed_files = ?, skipped_files = ?, chunks_created = ? WHERE id = ?",
                processed, skipped, chunks, id);
    }

    // RUNNING -> SUCCEEDED with final counters and throughput.
    public void markSucceeded(long id, int processed, int skipped, int deleted, int chunks, double chunksPerSecond) {
        jdbc.update("""
                UPDATE ingestion_job SET status = 'SUCCEEDED', processed_files = ?, skipped_files = ?, deleted_files = ?,
                       chunks_created = ?, chunks_per_second = ?, finished_at = now() WHERE id = ?
                """, processed, skipped, deleted, chunks, chunksPerSecond, id);
    }

    // Any state -> FAILED with a safe error message.
    public void markFailed(long id, String message) {
        jdbc.update("UPDATE ingestion_job SET status = 'FAILED', error_message = ?, finished_at = now() WHERE id = ?",
                message, id);
    }

    // On startup: jobs left QUEUED/RUNNING by a previous process can never finish, so mark them failed.
    public int failInterrupted() {
        return jdbc.update("""
                UPDATE ingestion_job SET status = 'FAILED', error_message = 'Interrupted by application restart', finished_at = now()
                WHERE status IN ('QUEUED', 'RUNNING')
                """);
    }

    // Average ingestion throughput over recent successful jobs (for the eval report).
    public Double averageChunksPerSecond() {
        return jdbc.queryForObject("""
                SELECT avg(chunks_per_second) FROM ingestion_job WHERE status = 'SUCCEEDED' AND chunks_created > 0
                """, Double.class);
    }

    // Maps a row to IngestionJob.
    private static IngestionJob map(ResultSet rs, int row) throws SQLException {
        double cps = rs.getDouble("chunks_per_second");
        Double chunksPerSecond = rs.wasNull() ? null : cps;
        return new IngestionJob(rs.getLong("id"), rs.getLong("repo_id"),
                IngestionJob.JobStatus.valueOf(rs.getString("status")), rs.getInt("total_files"),
                rs.getInt("processed_files"), rs.getInt("skipped_files"), rs.getInt("deleted_files"),
                rs.getInt("chunks_created"), chunksPerSecond, rs.getString("error_message"),
                ts(rs.getTimestamp("created_at")), ts(rs.getTimestamp("started_at")), ts(rs.getTimestamp("finished_at")));
    }

    // Null-safe Timestamp -> Instant.
    private static Instant ts(Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
