package dev.codementor.support;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;

import com.github.tomakehurst.wiremock.WireMockServer;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

// Stubs the four GitHub REST calls the ingestion pipeline and gitLog tool make, serving an in-memory repository.
public final class FakeGithub {

    // A small Java service with a JWT validator, an owner service, docs, config, and files that must be skipped.
    public static final String JWT_VALIDATOR = """
            package com.acme.auth;

            import io.jsonwebtoken.Jwts;

            public class JwtValidator {

                // Validates a token and rejects alg=none.
                public boolean validateToken(String token, String algorithm) {
                    if ("none".equalsIgnoreCase(algorithm)) {
                        return false;
                    }
                    return token != null && token.split("\\\\.").length == 3;
                }
            }
            """;

    public static final String OWNER_SERVICE = """
            package com.acme.owner;

            public class OwnerService {

                public java.util.List<String> findByLastName(String lastName) {
                    return java.util.List.of(lastName);
                }
            }
            """;

    public static final String README = """
            # Acme Demo

            ## Running

            Start the database with docker compose and run the application.

            ## Security

            Tokens are validated by the JwtValidator before any request is handled.
            """;

    private FakeGithub() {
    }

    // The default repository content.
    public static Map<String, byte[]> defaultFiles() {
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("src/main/java/com/acme/auth/JwtValidator.java", IntegrationTestBase.utf8(JWT_VALIDATOR));
        files.put("src/main/java/com/acme/owner/OwnerService.java", IntegrationTestBase.utf8(OWNER_SERVICE));
        files.put("README.md", IntegrationTestBase.utf8(README));
        files.put("src/main/resources/application.properties", IntegrationTestBase.utf8("server.port=8080\nspring.datasource.password=supersecretpw\n"));
        files.put("node_modules/lib/index.js", IntegrationTestBase.utf8("module.exports = 1;\n"));
        files.put("docs/logo.png", new byte[] {(byte) 0x89, 'P', 'N', 'G', 0, 0, 1});
        return files;
    }

    // Stubs metadata, ref resolution, the zipball and commit history for owner/name at the given commit.
    public static void stub(WireMockServer github, String owner, String name, String sha, Map<String, byte[]> files) throws IOException {
        String repo = "/repos/" + owner + "/" + name;
        github.stubFor(get(urlEqualTo(repo)).willReturn(json("{\"default_branch\":\"main\",\"size\":10}")));
        github.stubFor(get(urlEqualTo(repo + "/commits/main")).willReturn(json("{\"sha\":\"" + sha + "\"}")));
        github.stubFor(get(urlEqualTo(repo + "/commits/" + sha)).willReturn(json("{\"sha\":\"" + sha + "\"}")));
        github.stubFor(get(urlEqualTo(repo + "/zipball/" + sha)).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/zip")
                .withBody(IntegrationTestBase.zip(owner + "-" + name + "-" + sha.substring(0, 7), files))));
        github.stubFor(get(urlPathEqualTo(repo + "/commits")).willReturn(json("""
                [{"sha":"%s","commit":{"message":"Harden JWT validation\\n\\nReject alg=none","author":{"name":"Ada","date":"2026-01-02T10:00:00Z"}}}]
                """.formatted(sha))));
    }

    // JSON response helper.
    private static com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder json(String body) {
        return aResponse().withStatus(200).withHeader("Content-Type", "application/json").withBody(body);
    }
}
