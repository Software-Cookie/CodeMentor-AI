package dev.codementor.security;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

// JDBC access to app_user.
@Repository
public class UserRepository {

    private final JdbcTemplate jdbc;

    // Uses Spring's JdbcTemplate (plain SQL keeps the data model obvious and fast).
    public UserRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // Finds a user by (case-insensitive) email.
    public Optional<AppUser> findByEmail(String email) {
        List<AppUser> users = jdbc.query("SELECT * FROM app_user WHERE lower(email) = lower(?)", UserRepository::map, email);
        return users.stream().findFirst();
    }

    // Finds a user by id.
    public Optional<AppUser> findById(long id) {
        return jdbc.query("SELECT * FROM app_user WHERE id = ?", UserRepository::map, id).stream().findFirst();
    }

    // Inserts a user and returns it with its generated id.
    public AppUser create(String email, String passwordHash, Role role) {
        Long id = jdbc.queryForObject(
                "INSERT INTO app_user (email, password_hash, role) VALUES (?, ?, ?) RETURNING id",
                Long.class, email.toLowerCase(), passwordHash, role.name());
        return findById(id).orElseThrow();
    }

    // Maps a row to AppUser.
    private static AppUser map(ResultSet rs, int row) throws SQLException {
        return new AppUser(rs.getLong("id"), rs.getString("email"), rs.getString("password_hash"),
                Role.valueOf(rs.getString("role")), rs.getTimestamp("created_at").toInstant());
    }
}
