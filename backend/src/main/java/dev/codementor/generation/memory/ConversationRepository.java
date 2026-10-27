package dev.codementor.generation.memory;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

// JDBC access to conversation and conversation_message.
@Repository
public class ConversationRepository {

    private final JdbcTemplate jdbc;

    // Plain JdbcTemplate.
    public ConversationRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // Conversation header row.
    public record Conversation(UUID id, long userId, long repoId, String summary, long summarizedUpto) {
    }

    // One stored message.
    public record StoredMessage(long id, String role, String content) {
    }

    // Loads a conversation.
    public Optional<Conversation> find(UUID id) {
        return jdbc.query("SELECT id, user_id, repo_id, summary, summarized_upto FROM conversation WHERE id = ?",
                (rs, i) -> new Conversation(rs.getObject("id", UUID.class), rs.getLong("user_id"), rs.getLong("repo_id"),
                        rs.getString("summary"), rs.getLong("summarized_upto")), id).stream().findFirst();
    }

    // Creates a conversation.
    public void create(UUID id, long userId, long repoId) {
        jdbc.update("INSERT INTO conversation (id, user_id, repo_id) VALUES (?, ?, ?)", id, userId, repoId);
    }

    // Appends a message.
    public void addMessage(UUID conversationId, String role, String content) {
        jdbc.update("INSERT INTO conversation_message (conversation_id, role, content) VALUES (?, ?, ?)",
                conversationId, role, content);
        jdbc.update("UPDATE conversation SET updated_at = now() WHERE id = ?", conversationId);
    }

    // Messages newer than `afterId`, oldest first.
    public List<StoredMessage> messagesAfter(UUID conversationId, long afterId) {
        return jdbc.query("SELECT id, role, content FROM conversation_message WHERE conversation_id = ? AND id > ? ORDER BY id",
                (rs, i) -> new StoredMessage(rs.getLong("id"), rs.getString("role"), rs.getString("content")),
                conversationId, afterId);
    }

    // Number of messages in a conversation.
    public int countMessages(UUID conversationId) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM conversation_message WHERE conversation_id = ?",
                Integer.class, conversationId);
        return n == null ? 0 : n;
    }

    // Stores a new rolling summary covering messages up to `upto`.
    public void updateSummary(UUID conversationId, String summary, long upto) {
        jdbc.update("UPDATE conversation SET summary = ?, summarized_upto = ?, updated_at = now() WHERE id = ?",
                summary, upto, conversationId);
    }

    // Deletes all messages and the summary.
    public void clear(UUID conversationId) {
        jdbc.update("DELETE FROM conversation_message WHERE conversation_id = ?", conversationId);
        jdbc.update("UPDATE conversation SET summary = NULL, summarized_upto = 0 WHERE id = ?", conversationId);
    }
}
