package dev.codementor.ingestion;

import dev.codementor.ingestion.chunk.SourceLines;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

// JDBC access to source_file: raw ingested files. Every agent/MCP file tool reads ONLY from here, which sandboxes
// file access to the ingested repository (there is no code path that touches the server's filesystem).
@Repository
public class SourceFileRepository {

    private final JdbcTemplate jdbc;

    // Plain JdbcTemplate.
    public SourceFileRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // Identity + content hash of an existing file, used for change detection.
    public record FileState(long id, String hash) {
    }

    // A stored file.
    public record StoredFile(long id, String path, String language, String content, int lineCount) {
    }

    // path -> (id, hash) for every file of a repository.
    public Map<String, FileState> statesByPath(long repoId) {
        Map<String, FileState> map = new HashMap<>();
        jdbc.query("SELECT id, path, content_hash FROM source_file WHERE repo_id = ?",
                rs -> {
                    map.put(rs.getString("path"), new FileState(rs.getLong("id"), rs.getString("content_hash")));
                }, repoId);
        return map;
    }

    // Insert or update a file (ON CONFLICT on (repo_id, path)) and return its id.
    public long upsert(long repoId, RepoFile file, String hash) {
        int lines = SourceLines.split(file.content()).length;
        Long id = jdbc.queryForObject("""
                INSERT INTO source_file (repo_id, path, language, content, content_hash, line_count, size_bytes)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (repo_id, path) DO UPDATE SET language = EXCLUDED.language, content = EXCLUDED.content,
                    content_hash = EXCLUDED.content_hash, line_count = EXCLUDED.line_count,
                    size_bytes = EXCLUDED.size_bytes, updated_at = now()
                RETURNING id
                """, Long.class, repoId, file.path(), file.language(), file.content(), hash, lines,
                file.content().getBytes(StandardCharsets.UTF_8).length);
        return id;
    }

    // Deletes a file (its chunks are removed by ON DELETE CASCADE).
    public void delete(long fileId) {
        jdbc.update("DELETE FROM source_file WHERE id = ?", fileId);
    }

    // Loads one file by exact path.
    public Optional<StoredFile> find(long repoId, String path) {
        return jdbc.query("SELECT id, path, language, content, line_count FROM source_file WHERE repo_id = ? AND path = ?",
                (rs, i) -> new StoredFile(rs.getLong("id"), rs.getString("path"), rs.getString("language"),
                        rs.getString("content"), rs.getInt("line_count")), repoId, path).stream().findFirst();
    }

    // Paths ending with a suffix (resolves "OwnerController.java" or a stack-trace file name to full paths).
    public List<String> findPathsBySuffix(long repoId, String suffix, int limit) {
        String escaped = suffix.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
        return jdbc.queryForList("SELECT path FROM source_file WHERE repo_id = ? AND path LIKE ? ESCAPE '\\' ORDER BY length(path) LIMIT ?",
                String.class, repoId, "%" + escaped, limit);
    }

    // All paths under a prefix (for listDirectory), sorted.
    public List<String> listPaths(long repoId, String prefix) {
        String escaped = prefix.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
        return jdbc.queryForList("SELECT path FROM source_file WHERE repo_id = ? AND path LIKE ? ESCAPE '\\' ORDER BY path",
                String.class, repoId, escaped + "%");
    }

    // Files whose content contains the literal needle (uses the trigram index), for grepSymbol.
    public List<StoredFile> containing(long repoId, String needle, int limit) {
        String escaped = needle.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
        return jdbc.query("""
                SELECT id, path, language, content, line_count FROM source_file
                WHERE repo_id = ? AND content LIKE ? ESCAPE '\\' ORDER BY path LIMIT ?
                """, (rs, i) -> new StoredFile(rs.getLong("id"), rs.getString("path"), rs.getString("language"),
                rs.getString("content"), rs.getInt("line_count")), repoId, "%" + escaped + "%", limit);
    }

    // Number of files in a repository.
    public int count(long repoId) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM source_file WHERE repo_id = ?", Integer.class, repoId);
        return n == null ? 0 : n;
    }
}
