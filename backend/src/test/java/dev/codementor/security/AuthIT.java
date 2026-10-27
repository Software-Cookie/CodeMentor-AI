package dev.codementor.security;

import static org.assertj.core.api.Assertions.assertThat;

import dev.codementor.support.IntegrationTestBase;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

// Authentication and authorisation: register/login, validation, roles, token scopes, forged tokens, health/metrics.
class AuthIT extends IntegrationTestBase {

    // Register -> login -> me, duplicate and bad credentials.
    @Test
    void registersAndLogsIn() {
        String email = "user-" + UUID.randomUUID() + "@test.dev";
        Resp reg = post("/api/auth/register", Map.of("email", email, "password", "password123"), null);
        assertThat(reg.status()).isEqualTo(201);
        assertThat(reg.json().get("role").asText()).isEqualTo("USER");
        assertThat(post("/api/auth/register", Map.of("email", email.toUpperCase(), "password", "password123"), null).status()).isEqualTo(409);
        assertThat(post("/api/auth/login", Map.of("email", email, "password", "wrong-pass"), null).status()).isEqualTo(401);
        assertThat(post("/api/auth/login", Map.of("email", "nobody@test.dev", "password", "wrong-pass"), null).status()).isEqualTo(401);
        String token = post("/api/auth/login", Map.of("email", email, "password", "password123"), null).json().get("token").asText();
        assertThat(get("/api/auth/me", token).json().get("email").asText()).isEqualTo(email);
    }

    // Bean validation rejects malformed input with 400 and field details.
    @Test
    void validatesInput() {
        Resp bad = post("/api/auth/register", Map.of("email", "not-an-email", "password", "short"), null);
        assertThat(bad.status()).isEqualTo(400);
        assertThat(bad.json().get("detail").asText()).contains("email").contains("password");
    }

    // Admin role from config; admin endpoints and actuator are admin-only.
    @Test
    void enforcesRoles() {
        String admin = register("admin@test.dev");
        String user = register("plain-" + UUID.randomUUID() + "@test.dev");
        assertThat(get("/api/admin/metrics", admin).status()).isEqualTo(200);
        assertThat(get("/api/admin/metrics", user).status()).isEqualTo(403);
        assertThat(get("/actuator/metrics", user).status()).isEqualTo(403);
        assertThat(get("/actuator/health", null).status()).isEqualTo(200);
        assertThat(get("/actuator/health", null).json().get("components").get("llm").get("status").asText()).isEqualTo("UP");
    }

    // Tampered tokens and alg=none tokens are rejected; MCP tokens cannot call the REST API.
    @Test
    void rejectsForgedAndMisScopedTokens() {
        String token = register("forge-" + UUID.randomUUID() + "@test.dev");
        String[] parts = token.split("\\.");
        String header = Base64.getUrlEncoder().withoutPadding().encodeToString("{\"alg\":\"none\"}".getBytes(StandardCharsets.UTF_8));
        String payload = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8).replace("\"USER\"", "\"ADMIN\"");
        String forgedPayload = Base64.getUrlEncoder().withoutPadding().encodeToString(payload.getBytes(StandardCharsets.UTF_8));
        assertThat(get("/api/auth/me", header + "." + forgedPayload + ".").status()).isEqualTo(401);
        assertThat(get("/api/auth/me", parts[0] + "." + forgedPayload + "." + parts[2]).status()).isEqualTo(401);
        String mcp = post("/api/auth/mcp-token", null, token).json().get("token").asText();
        assertThat(get("/api/repos", mcp).status()).isEqualTo(403);
        assertThat(get("/api/eval/report", token).status()).isEqualTo(404);
    }
}
