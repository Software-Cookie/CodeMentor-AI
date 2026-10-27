package dev.codementor.support;

import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

// Base class for integration tests: one real Postgres 16 + pgvector (Testcontainers), WireMock servers for the
// LLM (OpenAI protocol) and the GitHub API, the full Spring Boot app on a random port, and HTTP helpers.
// Containers are singletons started once, so the Spring context is shared across all integration test classes.
// Skipped automatically when Docker is not available.
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Testcontainers(disabledWithoutDocker = true)
@Import(IntegrationTestBase.TestBeans.class)
public abstract class IntegrationTestBase {

    protected static final ObjectMapper JSON = new ObjectMapper();
    protected static PostgreSQLContainer<?> postgres;
    protected static WireMockServer llm;
    protected static WireMockServer github;

    @LocalServerPort
    protected int port;

    @Autowired
    protected org.springframework.jdbc.core.JdbcTemplate jdbc;

    // Test-only beans: the deterministic embedding model.
    @TestConfiguration
    static class TestBeans {
        // Replaces the ONNX model (app.embedding.provider=test disables it).
        @Bean
        EmbeddingModel hashingEmbeddingModel() {
            return new HashingEmbeddingModel();
        }
    }

    // Starts the shared infrastructure lazily (after JUnit decided Docker is available) and wires the app to it.
    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        startOnce();
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("app.llm.providers.ollama.base-url", llm::baseUrl);
        registry.add("app.github.api-url", github::baseUrl);
    }

    // Idempotent singleton start.
    private static synchronized void startOnce() {
        if (postgres == null) {
            postgres = new PostgreSQLContainer<>(DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres"));
            postgres.start();
            llm = new WireMockServer(wireMockConfig().dynamicPort());
            llm.start();
            github = new WireMockServer(wireMockConfig().dynamicPort());
            github.start();
        }
    }

    // Each test starts with no stubs.
    @BeforeEach
    void resetStubs() {
        llm.resetAll();
        github.resetAll();
    }

    // Response holder: status, parsed JSON (if any), raw body, headers.
    protected record Resp(int status, JsonNode json, String body, HttpHeaders headers) {
    }

    // RestClient that never throws on 4xx/5xx (tests assert on statuses).
    protected RestClient client() {
        return RestClient.builder()
                .baseUrl("http://localhost:" + port)
                .defaultStatusHandler(s -> true, (req, res) -> { })
                .build();
    }

    // GET with optional bearer token.
    protected Resp get(String path, String token) {
        ResponseEntity<String> r = client().get().uri(path).headers(h -> auth(h, token)).retrieve().toEntity(String.class);
        return wrap(r);
    }

    // POST JSON with optional bearer token.
    protected Resp post(String path, Object body, String token) {
        ResponseEntity<String> r = client().post().uri(path).contentType(MediaType.APPLICATION_JSON)
                .headers(h -> auth(h, token)).body(body == null ? Map.of() : body).retrieve().toEntity(String.class);
        return wrap(r);
    }

    // DELETE with bearer token.
    protected Resp delete(String path, String token) {
        return wrap(client().delete().uri(path).headers(h -> auth(h, token)).retrieve().toEntity(String.class));
    }

    // Registers a user and returns its API token.
    protected String register(String email) {
        Resp r = post("/api/auth/register", Map.of("email", email, "password", "password123"), null);
        if (r.status() == 409) {
            r = post("/api/auth/login", Map.of("email", email, "password", "password123"), null);
        }
        return r.json().get("token").asText();
    }

    // Polls a job until it finishes.
    protected JsonNode awaitJob(long repoId, long jobId, String token) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (System.nanoTime() < deadline) {
            JsonNode job = get("/api/repos/" + repoId + "/jobs/" + jobId, token).json();
            String status = job.get("status").asText();
            if (status.equals("SUCCEEDED") || status.equals("FAILED")) {
                return job;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("job " + jobId + " did not finish");
    }

    // Builds a GitHub-style zipball (single top-level folder) from path -> content.
    protected static byte[] zip(String root, Map<String, byte[]> files) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream out = new ZipOutputStream(bytes)) {
            out.putNextEntry(new ZipEntry(root + "/"));
            out.closeEntry();
            for (Map.Entry<String, byte[]> f : files.entrySet()) {
                out.putNextEntry(new ZipEntry(root + "/" + f.getKey()));
                out.write(f.getValue());
                out.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    // UTF-8 bytes helper.
    protected static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    // Adds the Authorization header when a token is given.
    private static void auth(HttpHeaders h, String token) {
        if (token != null) {
            h.setBearerAuth(token);
        }
    }

    // Converts a response entity to Resp, parsing JSON bodies.
    private static Resp wrap(ResponseEntity<String> r) {
        JsonNode json = null;
        String body = r.getBody();
        if (body != null && !body.isBlank() && (body.startsWith("{") || body.startsWith("["))) {
            try {
                json = JSON.readTree(body);
            } catch (IOException ignored) {
                json = null;
            }
        }
        return new Resp(r.getStatusCode().value(), json, body, r.getHeaders());
    }
}
