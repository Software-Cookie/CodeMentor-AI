package dev.codementor.ingestion;

import dev.codementor.common.ApiException;
import dev.codementor.ingestion.chunk.SourceLines;
import dev.codementor.security.AuthUser;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

// REST API for the repository manager: add GitHub repos, upload docs, list/delete, poll job progress,
// and fetch code snippets for the citations side panel.
@RestController
@RequestMapping("/api/repos")
public class RepoController {

    private static final int MAX_SNIPPET_LINES = 400;
    private static final int MAX_UPLOAD_FILES = 20;

    private final IngestionService ingestion;
    private final RepoRepository repos;
    private final JobRepository jobs;
    private final SourceFileRepository files;
    private final RepoAccess access;
    private final DocumentTextExtractor extractor;

    // Collaborators are injected.
    public RepoController(IngestionService ingestion, RepoRepository repos, JobRepository jobs,
                          SourceFileRepository files, RepoAccess access, DocumentTextExtractor extractor) {
        this.ingestion = ingestion;
        this.repos = repos;
        this.jobs = jobs;
        this.files = files;
        this.access = access;
        this.extractor = extractor;
    }

    // Body of POST /api/repos/github.
    public record AddGithubRequest(@NotBlank @Size(max = 300) String url,
                                   @Size(max = 200) @Pattern(regexp = "^[A-Za-z0-9._/-]*$") String ref) {
    }

    // A snippet of a file for the UI.
    public record Snippet(String path, String language, int startLine, int endLine, int totalLines, List<String> lines) {
    }

    // POST /api/repos/github -> 202 {repoId, jobId}; ingestion continues in the background.
    @PostMapping("/github")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public IngestionService.Accepted addGithub(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody AddGithubRequest body) {
        return ingestion.addGithub(AuthUser.from(jwt).id(), body.url(), body.ref(), false);
    }

    // POST /api/repos/upload (multipart: name + files[]) -> 202. Text is extracted synchronously, indexing async.
    @PostMapping("/upload")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public IngestionService.Accepted upload(@AuthenticationPrincipal Jwt jwt,
                                            @RequestParam("name") @Size(min = 1, max = 80) String name,
                                            @RequestParam("files") List<MultipartFile> uploads) throws IOException {
        if (!name.matches("[A-Za-z0-9 _.-]{1,80}")) {
            throw ApiException.badRequest("Collection name may only contain letters, digits, space, _ . -");
        }
        if (uploads.size() > MAX_UPLOAD_FILES) {
            throw ApiException.badRequest("At most " + MAX_UPLOAD_FILES + " files per upload");
        }
        List<RepoFile> extracted = new ArrayList<>();
        for (MultipartFile f : uploads) {
            extracted.add(extractor.extract(f.getOriginalFilename(), f.getBytes()));
        }
        return ingestion.addUploads(AuthUser.from(jwt).id(), name.strip(), extracted);
    }

    // GET /api/repos -> repositories visible to the caller.
    @GetMapping
    public List<Repo> list(@AuthenticationPrincipal Jwt jwt) {
        AuthUser user = AuthUser.from(jwt);
        return repos.listVisible(user.id(), user.isAdmin());
    }

    // GET /api/repos/{id}.
    @GetMapping("/{id}")
    public Repo get(@AuthenticationPrincipal Jwt jwt, @PathVariable long id) {
        return access.requireReadable(AuthUser.from(jwt), id);
    }

    // DELETE /api/repos/{id} -> removes the repo and everything derived from it.
    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@AuthenticationPrincipal Jwt jwt, @PathVariable long id) {
        Repo repo = access.requireWritable(AuthUser.from(jwt), id);
        if (jobs.hasActiveJob(repo.id())) {
            throw ApiException.conflict("Wait for the running ingestion job to finish");
        }
        repos.delete(repo.id());
    }

    // POST /api/repos/{id}/reindex -> re-ingests; unchanged files are skipped by content hash.
    @PostMapping("/{id}/reindex")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public IngestionService.Accepted reindex(@AuthenticationPrincipal Jwt jwt, @PathVariable long id) {
        return ingestion.reindex(access.requireWritable(AuthUser.from(jwt), id));
    }

    // GET /api/repos/{id}/jobs -> latest ingestion jobs with progress.
    @GetMapping("/{id}/jobs")
    public List<IngestionJob> jobs(@AuthenticationPrincipal Jwt jwt, @PathVariable long id) {
        access.requireReadable(AuthUser.from(jwt), id);
        return jobs.listByRepo(id, 10);
    }

    // GET /api/repos/{id}/jobs/{jobId} -> one job (polled by the UI progress bar).
    @GetMapping("/{id}/jobs/{jobId}")
    public IngestionJob job(@AuthenticationPrincipal Jwt jwt, @PathVariable long id, @PathVariable long jobId) {
        access.requireReadable(AuthUser.from(jwt), id);
        IngestionJob job = jobs.findById(jobId).orElseThrow(() -> ApiException.notFound("Job"));
        if (job.repoId() != id) {
            throw ApiException.notFound("Job");
        }
        return job;
    }

    // GET /api/repos/{id}/file?path=..&start=..&end=.. -> lines of an ingested file (citations panel).
    @GetMapping("/{id}/file")
    public Snippet file(@AuthenticationPrincipal Jwt jwt, @PathVariable long id, @RequestParam String path,
                        @RequestParam(defaultValue = "1") int start, @RequestParam(defaultValue = "0") int end) {
        access.requireReadable(AuthUser.from(jwt), id);
        SourceFileRepository.StoredFile file = files.find(id, path).orElseThrow(() -> ApiException.notFound("File"));
        String[] lines = SourceLines.split(file.content());
        int from = Math.max(1, start);
        int to = end <= 0 ? Math.min(lines.length, from + MAX_SNIPPET_LINES - 1) : Math.min(lines.length, end);
        to = Math.min(to, from + MAX_SNIPPET_LINES - 1);
        List<String> slice = from > to ? List.of() : List.of(lines).subList(from - 1, to);
        return new Snippet(file.path(), file.language(), from, to, lines.length, slice);
    }

    // GET /api/repos/{id}/paths?prefix=src/ -> file paths under a prefix (repo browser).
    @GetMapping("/{id}/paths")
    public List<String> paths(@AuthenticationPrincipal Jwt jwt, @PathVariable long id,
                              @RequestParam(defaultValue = "") String prefix) {
        access.requireReadable(AuthUser.from(jwt), id);
        List<String> all = files.listPaths(id, prefix);
        return all.size() > 2000 ? all.subList(0, 2000) : all;
    }
}
