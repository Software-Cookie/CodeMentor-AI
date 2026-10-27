package dev.codementor.agent;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

// Persists agent runs and their step-by-step traces (shown by the UI's trace viewer).
@Repository
public class AgentRunRepository {

    private final JdbcTemplate jdbc;

    // Plain JdbcTemplate.
    public AgentRunRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // One trace step.
    public record Step(int stepNo, String kind, String toolName, String arguments, String resultPreview,
                       long latencyMs, int promptTokens, int completionTokens) {
    }

    // Run header.
    public record Run(long id, long userId, long repoId, String question, String answer, String status, int steps,
                      int promptTokens, int completionTokens, String provider, Instant createdAt, Instant finishedAt) {
    }

    // Creates a RUNNING run and returns its id.
    public long create(long userId, long repoId, String question) {
        Long id = jdbc.queryForObject("INSERT INTO agent_run (user_id, repo_id, question, status) VALUES (?, ?, ?, 'RUNNING') RETURNING id",
                Long.class, userId, repoId, question);
        return id;
    }

    // Appends a step.
    public void addStep(long runId, Step s) {
        jdbc.update("""
                INSERT INTO agent_step (run_id, step_no, kind, tool_name, arguments, result_preview, latency_ms,
                                        prompt_tokens, completion_tokens)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, runId, s.stepNo(), s.kind(), s.toolName(), s.arguments(), s.resultPreview(), s.latencyMs(),
                s.promptTokens(), s.completionTokens());
    }

    // Final state of a run.
    public void finish(long runId, String answer, String status, int steps, int promptTokens, int completionTokens, String provider) {
        jdbc.update("""
                UPDATE agent_run SET answer = ?, status = ?, steps = ?, prompt_tokens = ?, completion_tokens = ?,
                       provider = ?, finished_at = now() WHERE id = ?
                """, answer, status, steps, promptTokens, completionTokens, provider, runId);
    }

    // Loads a run.
    public Optional<Run> find(long runId) {
        return jdbc.query("SELECT * FROM agent_run WHERE id = ?", (rs, i) -> new Run(rs.getLong("id"), rs.getLong("user_id"),
                rs.getLong("repo_id"), rs.getString("question"), rs.getString("answer"), rs.getString("status"),
                rs.getInt("steps"), rs.getInt("prompt_tokens"), rs.getInt("completion_tokens"), rs.getString("provider"),
                ts(rs.getTimestamp("created_at")), ts(rs.getTimestamp("finished_at"))), runId).stream().findFirst();
    }

    // Loads the steps of a run in order.
    public List<Step> steps(long runId) {
        return jdbc.query("SELECT * FROM agent_step WHERE run_id = ? ORDER BY step_no, id", (rs, i) -> new Step(
                rs.getInt("step_no"), rs.getString("kind"), rs.getString("tool_name"), rs.getString("arguments"),
                rs.getString("result_preview"), rs.getLong("latency_ms"), rs.getInt("prompt_tokens"),
                rs.getInt("completion_tokens")), runId);
    }

    // Most recent runs of a user.
    public List<Run> recent(long userId, int limit) {
        return jdbc.query("SELECT * FROM agent_run WHERE user_id = ? ORDER BY created_at DESC LIMIT ?", (rs, i) -> new Run(
                rs.getLong("id"), rs.getLong("user_id"), rs.getLong("repo_id"), rs.getString("question"),
                rs.getString("answer"), rs.getString("status"), rs.getInt("steps"), rs.getInt("prompt_tokens"),
                rs.getInt("completion_tokens"), rs.getString("provider"), ts(rs.getTimestamp("created_at")),
                ts(rs.getTimestamp("finished_at"))), userId, limit);
    }

    // Null-safe Timestamp -> Instant.
    private static Instant ts(Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
