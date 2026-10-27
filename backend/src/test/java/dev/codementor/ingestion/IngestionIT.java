package dev.codementor.ingestion;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import dev.codementor.support.FakeGithub;
import dev.codementor.support.IntegrationTestBase;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.MediaType;
import org.springframework.util.LinkedMultiValueMap;

// End-to-end ingestion against real Postgres+pgvector: GitHub zipball -> filter -> chunk -> embed -> store,
// idempotent re-indexing by content hash, change/delete detection, hybrid search with filters, and uploads.
class IngestionIT extends IntegrationTestBase {

    // Full ingestion lifecycle on one repository.
    @Test
    void ingestsSearchesAndReindexesIdempotently() throws Exception {
        String token = register("ingest-" + UUID.randomUUID() + "@test.dev");
        FakeGithub.stub(github, "acme", "demo", "1111111aaaaaaa", FakeGithub.defaultFiles());

        Resp accepted = post("/api/repos/github", Map.of("url", "https://github.com/acme/demo"), token);
        assertThat(accepted.status()).isEqualTo(202);
        long repoId = accepted.json().get("repoId").asLong();
        JsonNode job = awaitJob(repoId, accepted.json().get("jobId").asLong(), token);
        assertThat(job.get("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(job.get("totalFiles").asInt()).isEqualTo(4); // node_modules and the PNG were skipped

        JsonNode repo = get("/api/repos/" + repoId, token).json();
        assertThat(repo.get("status").asText()).isEqualTo("READY");
        assertThat(repo.get("indexVersion").asInt()).isEqualTo(1);
        assertThat(repo.get("commitSha").asText()).isEqualTo("1111111aaaaaaa");
        assertThat(repo.get("chunkCount").asInt()).isGreaterThan(4);

        // Hybrid search ranks the validator first for a natural-language question.
        JsonNode hits = post("/api/search", Map.of("repoId", repoId, "query", "how is the jwt token validated", "strategy", "HYBRID", "topK", 3), token).json();
        assertThat(paths(hits)).contains("src/main/java/com/acme/auth/JwtValidator.java");
        // Keyword search matches split identifiers (validateToken -> validate, token).
        JsonNode kw = post("/api/search", Map.of("repoId", repoId, "query", "validate token", "strategy", "KEYWORD", "topK", 5), token).json();
        assertThat(paths(kw)).contains("src/main/java/com/acme/auth/JwtValidator.java");
        // Metadata filters.
        JsonNode md = post("/api/search", Map.of("repoId", repoId, "query", "security tokens", "strategy", "VECTOR", "language", "markdown"), token).json();
        assertThat(paths(md)).containsOnly("README.md");
        JsonNode prefix = post("/api/search", Map.of("repoId", repoId, "query", "find", "strategy", "HYBRID", "pathPrefix", "src/main/java/com/acme/owner/"), token).json();
        assertThat(paths(prefix)).containsOnly("src/main/java/com/acme/owner/OwnerService.java");

        // The snippet endpoint serves exact lines for the citations panel; secrets are stored raw but never served to LLMs unredacted.
        JsonNode snippet = get("/api/repos/" + repoId + "/file?path=src/main/java/com/acme/auth/JwtValidator.java&start=8&end=9", token).json();
        assertThat(snippet.get("lines").get(0).asText()).contains("validateToken");
        assertThat(get("/api/repos/" + repoId + "/paths?prefix=src/", token).json().size()).isEqualTo(3);

        // Re-index the same commit: every file is skipped by hash and the index version does not change.
        Resp again = post("/api/repos/" + repoId + "/reindex", null, token);
        JsonNode job2 = awaitJob(repoId, again.json().get("jobId").asLong(), token);
        assertThat(job2.get("skippedFiles").asInt()).isEqualTo(4);
        assertThat(job2.get("chunksCreated").asInt()).isZero();
        assertThat(get("/api/repos/" + repoId, token).json().get("indexVersion").asInt()).isEqualTo(1);

        // New commit: one file changed, README removed -> only the changed file is re-embedded, README deleted.
        Map<String, byte[]> v2 = FakeGithub.defaultFiles();
        v2.remove("README.md");
        v2.put("src/main/java/com/acme/owner/OwnerService.java", utf8(FakeGithub.OWNER_SERVICE.replace("List.of(lastName)", "List.of(lastName, \"x\")")));
        github.resetAll();
        FakeGithub.stub(github, "acme", "demo", "2222222bbbbbbb", v2);
        Resp third = post("/api/repos/" + repoId + "/reindex", null, token);
        JsonNode job3 = awaitJob(repoId, third.json().get("jobId").asLong(), token);
        assertThat(job3.get("skippedFiles").asInt()).isEqualTo(2);
        assertThat(job3.get("deletedFiles").asInt()).isEqualTo(1);
        JsonNode after = get("/api/repos/" + repoId, token).json();
        assertThat(after.get("indexVersion").asInt()).isEqualTo(2);
        assertThat(after.get("fileCount").asInt()).isEqualTo(3);
        assertThat(get("/api/repos/" + repoId + "/jobs", token).json().size()).isEqualTo(3);

        // Delete removes everything.
        assertThat(delete("/api/repos/" + repoId, token).status()).isEqualTo(204);
        assertThat(get("/api/repos/" + repoId, token).status()).isEqualTo(404);
    }

    // Uploaded Markdown and PDF documents are extracted (Tika), chunked and searchable; spoofed files are rejected.
    @Test
    void ingestsUploadedDocuments() throws Exception {
        String token = register("upload-" + UUID.randomUUID() + "@test.dev");
        LinkedMultiValueMap<String, Object> form = new LinkedMultiValueMap<>();
        form.add("name", "handbook");
        form.add("files", file("runbook.md", utf8("# Runbook\n\n## Rollback\n\nRedeploy the previous image tag.\n")));
        form.add("files", file("policy.pdf", pdf("Incident policy: page the on-call engineer within five minutes.")));
        var response = client().post().uri("/api/repos/upload").contentType(MediaType.MULTIPART_FORM_DATA)
                .headers(h -> h.setBearerAuth(token)).body(form).retrieve().toEntity(String.class);
        assertThat(response.getStatusCode().value()).isEqualTo(202);
        JsonNode accepted = JSON.readTree(response.getBody());
        long repoId = accepted.get("repoId").asLong();
        assertThat(awaitJob(repoId, accepted.get("jobId").asLong(), token).get("status").asText()).isEqualTo("SUCCEEDED");
        JsonNode hits = post("/api/search", Map.of("repoId", repoId, "query", "who is paged during an incident", "strategy", "HYBRID", "topK", 2), token).json();
        assertThat(hits.get("chunks").get(0).get("path").asText()).isEqualTo("docs/policy.pdf");

        LinkedMultiValueMap<String, Object> bad = new LinkedMultiValueMap<>();
        bad.add("name", "handbook");
        bad.add("files", file("fake.pdf", utf8("not really a pdf")));
        var rejected = client().post().uri("/api/repos/upload").contentType(MediaType.MULTIPART_FORM_DATA)
                .headers(h -> h.setBearerAuth(token)).body(bad).retrieve().toEntity(String.class);
        assertThat(rejected.getStatusCode().value()).isEqualTo(400);
    }

    // Invalid GitHub URLs and other users' repositories are rejected.
    @Test
    void validatesInputAndIsolatesUsers() throws Exception {
        String alice = register("alice-" + UUID.randomUUID() + "@test.dev");
        String bob = register("bob-" + UUID.randomUUID() + "@test.dev");
        assertThat(post("/api/repos/github", Map.of("url", "https://evil.com/acme/demo"), alice).status()).isEqualTo(400);
        assertThat(post("/api/repos/github", Map.of("url", "https://github.com/../etc"), alice).status()).isEqualTo(400);
        FakeGithub.stub(github, "acme", "private", "3333333ccccccc", FakeGithub.defaultFiles());
        Resp accepted = post("/api/repos/github", Map.of("url", "https://github.com/acme/private"), alice);
        long repoId = accepted.json().get("repoId").asLong();
        awaitJob(repoId, accepted.json().get("jobId").asLong(), alice);
        assertThat(get("/api/repos/" + repoId, bob).status()).isEqualTo(404);
        assertThat(post("/api/search", Map.of("repoId", repoId, "query", "x"), bob).status()).isEqualTo(404);
        assertThat(get("/api/repos", bob).json().size()).isZero();
        assertThat(get("/api/repos", null).status()).isEqualTo(401);
    }

    // Paths of the returned chunks.
    private static List<String> paths(JsonNode result) {
        List<String> paths = new ArrayList<>();
        result.get("chunks").forEach(c -> paths.add(c.get("path").asText()));
        return paths;
    }

    // Multipart file part with a filename.
    private static ByteArrayResource file(String name, byte[] content) {
        return new ByteArrayResource(content) {
            @Override
            public String getFilename() {
                return name;
            }
        };
    }

    // Generates a one-page PDF with PDFBox (already on the classpath via Tika's PDF module).
    private static byte[] pdf(String text) throws Exception {
        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDPage page = new PDPage();
            doc.addPage(page);
            try (PDPageContentStream content = new PDPageContentStream(doc, page)) {
                content.beginText();
                content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                content.newLineAtOffset(72, 700);
                content.showText(text);
                content.endText();
            }
            doc.save(out);
            return out.toByteArray();
        }
    }
}
