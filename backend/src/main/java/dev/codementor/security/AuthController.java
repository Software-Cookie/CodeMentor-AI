package dev.codementor.security;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

// REST endpoints for authentication: register, login, current user, and MCP token issuance.
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final AuthService auth;

    // Delegates all logic to AuthService.
    public AuthController(AuthService auth) {
        this.auth = auth;
    }

    // Request body for register/login with validation rules.
    public record Credentials(
            @NotBlank @Email @Size(max = 254) String email,
            @NotBlank @Size(min = 8, max = 128) String password) {
    }

    // POST /api/auth/register -> 201 + token.
    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    public AuthService.TokenResponse register(@Valid @RequestBody Credentials body) {
        return auth.register(body.email(), body.password());
    }

    // POST /api/auth/login -> token.
    @PostMapping("/login")
    public AuthService.TokenResponse login(@Valid @RequestBody Credentials body) {
        return auth.login(body.email(), body.password());
    }

    // GET /api/auth/me -> identity from the token.
    @GetMapping("/me")
    public Map<String, Object> me(@AuthenticationPrincipal Jwt jwt) {
        AuthUser user = AuthUser.from(jwt);
        return Map.of("id", user.id(), "email", user.email(), "role", user.role().name());
    }

    // POST /api/auth/mcp-token -> long-lived token valid only for the MCP endpoint.
    @PostMapping("/mcp-token")
    public AuthService.TokenResponse mcpToken(@AuthenticationPrincipal Jwt jwt) {
        return auth.mcpToken(AuthUser.from(jwt));
    }
}
