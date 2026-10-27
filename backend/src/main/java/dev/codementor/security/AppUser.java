package dev.codementor.security;

import java.time.Instant;

// A registered user (row of app_user). passwordHash is a BCrypt hash, never the password.
public record AppUser(long id, String email, String passwordHash, Role role, Instant createdAt) {
}
