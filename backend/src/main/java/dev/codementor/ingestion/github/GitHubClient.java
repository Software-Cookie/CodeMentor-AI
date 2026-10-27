package dev.codementor.ingestion.github;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.codementor.config.AppProperties;
import dev.codementor.ingestion.RepoFile;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

// Minimal GitHub REST client (java.net.http): resolve a ref to a commit, download the zipball, read commit history.
// Works unauthenticated (60 requests/hour) or with GITHUB_TOKEN (5000/hour). The token is sent only as a header
// and never logged.
@Component
public class GitHubClient {

    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9._-]{1,100}");
    private static final Pattern REF = Pattern.compile("[A-Za-z0-9._/-]{1,200}");

    private final AppProperties.Github cfg;
    private final AppProperties.Ingestion ingestion;
    private final HttpClient http;
    private final ObjectMapper mapper = new ObjectMapper();

    // A downloaded snapshot of a repository at one commit.
    public record Snapshot(String ref, String commitSha, List<RepoFile> files) {
    }

    // One commit in a file's history.
    public record Commit(String sha, String author, String date, String message) {
    }

    // HTTP client follows redirects because /zipball redirects to codeload.github.com.
    public GitHubClient(AppProperties props) {
        this.cfg = props.github();
        this.ingestion = props.ingestion();
        this.http = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(cfg.timeout())
                .build();
    }

    // Downloads owner/name at ref (default branch when ref is blank) and extracts its text files.
    public Snapshot fetch(String owner, String name, String ref) throws IOException, InterruptedException {
        validate(owner, name);
        String resolvedRef = ref == null || ref.isBlank() ? defaultBranch(owner, name) : ref;
        if (!REF.matcher(resolvedRef).matches() || resolvedRef.contains("..")) {
            throw new IllegalArgumentException("Invalid git ref");
        }
        String sha = resolveCommit(owner, name, resolvedRef);
        byte[] zip = download(api("/repos/" + owner + "/" + name + "/zipball/" + sha), ingestion.maxArchiveBytes());
        ZipExtractor.Limits limits = new ZipExtractor.Limits(ingestion.maxFiles(), ingestion.maxFileBytes(),
                ingestion.maxTotalBytes(), new HashSet<>(ingestion.skipDirectories()));
        return new Snapshot(resolvedRef, sha, ZipExtractor.extract(zip, limits));
    }

    // Latest commits touching a path (used by the gitLog agent tool).
    public List<Commit> commits(String owner, String name, String ref, String path, int limit) throws IOException, InterruptedException {
        validate(owner, name);
        StringBuilder url = new StringBuilder("/repos/" + owner + "/" + name + "/commits?per_page=" + Math.min(20, limit));
        if (ref != null && !ref.isBlank()) {
            url.append("&sha=").append(URLEncoder.encode(ref, StandardCharsets.UTF_8));
        }
        if (path != null && !path.isBlank()) {
            url.append("&path=").append(URLEncoder.encode(path, StandardCharsets.UTF_8));
        }
        JsonNode array = getJson(url.toString());
        List<Commit> commits = new ArrayList<>();
        for (JsonNode c : array) {
            String message = c.path("commit").path("message").asText("");
            int nl = message.indexOf('\n');
            commits.add(new Commit(c.path("sha").asText("").substring(0, Math.min(7, c.path("sha").asText("").length())),
                    c.path("commit").path("author").path("name").asText("?"),
                    c.path("commit").path("author").path("date").asText(""),
                    nl > 0 ? message.substring(0, nl) : message));
        }
        return commits;
    }

    // GET /repos/{owner}/{name} -> default_branch.
    private String defaultBranch(String owner, String name) throws IOException, InterruptedException {
        return getJson("/repos/" + owner + "/" + name).path("default_branch").asText("main");
    }

    // GET /repos/{owner}/{name}/commits/{ref} -> full commit SHA (pins the snapshot for reproducibility).
    private String resolveCommit(String owner, String name, String ref) throws IOException, InterruptedException {
        JsonNode commit = getJson("/repos/" + owner + "/" + name + "/commits/" + ref);
        String sha = commit.path("sha").asText("");
        if (sha.isEmpty()) {
            throw new IOException("Could not resolve ref '" + ref + "'");
        }
        return sha;
    }

    // GET a JSON resource with GitHub headers and friendly error messages.
    private JsonNode getJson(String pathAndQuery) throws IOException, InterruptedException {
        HttpResponse<String> response = http.send(request(api(pathAndQuery)), HttpResponse.BodyHandlers.ofString());
        check(response.statusCode());
        return mapper.readTree(response.body());
    }

    // Downloads binary content with a hard size limit (a hostile server cannot exhaust memory).
    private byte[] download(URI uri, long maxBytes) throws IOException, InterruptedException {
        HttpResponse<InputStream> response = http.send(request(uri), HttpResponse.BodyHandlers.ofInputStream());
        check(response.statusCode());
        try (InputStream in = response.body()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[64 * 1024];
            long total = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > maxBytes) {
                    throw new IOException("Repository archive exceeds " + (maxBytes / (1024 * 1024)) + " MB");
                }
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    // Builds a request with the API version header and optional token.
    private HttpRequest request(URI uri) {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri)
                .timeout(cfg.timeout().multipliedBy(6))
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .header("User-Agent", "codementor-ai");
        if (cfg.token() != null && !cfg.token().isBlank()) {
            b.header("Authorization", "Bearer " + cfg.token());
        }
        return b.GET().build();
    }

    // Translates HTTP errors to messages a user can act on.
    private static void check(int status) throws IOException {
        if (status == 404) {
            throw new IOException("Repository or ref not found (only public repositories are supported)");
        }
        if (status == 403 || status == 429) {
            throw new IOException("GitHub rate limit reached; set GITHUB_TOKEN to raise the limit");
        }
        if (status >= 400) {
            throw new IOException("GitHub API returned HTTP " + status);
        }
    }

    // Absolute API URI.
    private URI api(String pathAndQuery) {
        return URI.create(cfg.apiUrl() + pathAndQuery);
    }

    // Rejects anything that is not a plain GitHub owner/repo name.
    private static void validate(String owner, String name) {
        if (!NAME.matcher(owner).matches() || !NAME.matcher(name).matches() || owner.contains("..") || name.contains("..")) {
            throw new IllegalArgumentException("Invalid GitHub owner or repository name");
        }
    }
}
