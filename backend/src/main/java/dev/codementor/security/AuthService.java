package dev.codementor.security;

import dev.codementor.common.ApiException;
import dev.codementor.config.AppProperties;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

// Registration and login. Passwords are BCrypt-hashed; login failures return one generic message and do the same
// amount of hashing work whether or not the email exists (prevents user enumeration via timing).
@Service
public class AuthService {

    private final UserRepository users;
    private final PasswordEncoder encoder;
    private final JwtService jwt;
    private final Set<String> adminEmails;
    private final String dummyHash;

    // Admin emails come from config (ADMIN_EMAILS env var), never from the request.
    public AuthService(UserRepository users, PasswordEncoder encoder, JwtService jwt, AppProperties props) {
        this.users = users;
        this.encoder = encoder;
        this.jwt = jwt;
        this.adminEmails = props.security().adminEmails().stream()
                .map(e -> e.strip().toLowerCase(Locale.ROOT)).filter(e -> !e.isEmpty()).collect(Collectors.toSet());
        // A real BCrypt hash of a random value, compared against when the email is unknown.
        this.dummyHash = encoder.encode(UUID.randomUUID().toString());
    }

    // Result of a successful register/login.
    public record TokenResponse(String token, String email, String role) {
    }

    // Creates a user (USER role unless the email is configured as admin) and returns an API token.
    public TokenResponse register(String email, String password) {
        String normalized = email.strip().toLowerCase(Locale.ROOT);
        if (users.findByEmail(normalized).isPresent()) {
            throw ApiException.conflict("Email already registered");
        }
        Role role = adminEmails.contains(normalized) ? Role.ADMIN : Role.USER;
        try {
            AppUser user = users.create(normalized, encoder.encode(password), role);
            return new TokenResponse(jwt.issueApiToken(user), user.email(), user.role().name());
        } catch (DuplicateKeyException e) {
            throw ApiException.conflict("Email already registered");
        }
    }

    // Verifies credentials and returns an API token.
    public TokenResponse login(String email, String password) {
        AppUser user = users.findByEmail(email.strip()).orElse(null);
        String hash = user == null ? dummyHash : user.passwordHash();
        boolean matches = encoder.matches(password, hash);
        if (user == null || !matches) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "Invalid email or password");
        }
        return new TokenResponse(jwt.issueApiToken(user), user.email(), user.role().name());
    }

    // Issues an MCP-only token for the already authenticated user.
    public TokenResponse mcpToken(AuthUser caller) {
        AppUser user = users.findById(caller.id()).orElseThrow(() -> ApiException.notFound("User"));
        return new TokenResponse(jwt.issueMcpToken(user), user.email(), user.role().name());
    }
}
