package dev.codementor.security;

import org.springframework.security.oauth2.jwt.Jwt;

// The authenticated caller, reconstructed from the verified JWT claims (sub = user id, email, role).
public record AuthUser(long id, String email, Role role) {

    // Builds the caller identity from a validated JWT.
    public static AuthUser from(Jwt jwt) {
        return new AuthUser(Long.parseLong(jwt.getSubject()), jwt.getClaimAsString("email"),
                Role.valueOf(jwt.getClaimAsString("role")));
    }

    // True for administrators.
    public boolean isAdmin() {
        return role == Role.ADMIN;
    }
}
