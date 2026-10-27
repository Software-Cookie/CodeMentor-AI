package dev.codementor.ingestion;

import dev.codementor.common.ApiException;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

// Use-cases for adding and re-indexing repositories. Creates the repo/job rows and hands work to IngestionWorker.
@Service
public class IngestionService {

    // https://github.com/owner/repo[.git][/]  (owner <= 39 chars per GitHub rules)
    private static final Pattern GITHUB_URL =
            Pattern.compile("^https://github\\.com/([A-Za-z0-9](?:[A-Za-z0-9-]{0,38}))/([A-Za-z0-9._-]{1,100}?)(?:\\.git)?/?$");

    private final RepoRepository repos;
    private final JobRepository jobs;
    private final IngestionWorker worker;

    // Identifiers of the created/reused repository and its job.
    public record Accepted(long repoId, long jobId) {
    }

    // Collaborators are injected.
    public IngestionService(RepoRepository repos, JobRepository jobs, IngestionWorker worker) {
        this.repos = repos;
        this.jobs = jobs;
        this.worker = worker;
    }

    // Parsed owner/name of a GitHub URL.
    public record GithubCoordinates(String owner, String name) {
    }

    // Validates and parses a GitHub repository URL.
    public static GithubCoordinates parseGithubUrl(String url) {
        Matcher m = GITHUB_URL.matcher(url == null ? "" : url.strip());
        if (!m.matches()) {
            throw ApiException.badRequest("Expected a URL like https://github.com/owner/repo");
        }
        return new GithubCoordinates(m.group(1), m.group(2));
    }

    // Adds (or re-indexes, if the user already has it) a public GitHub repository. Returns immediately (HTTP 202).
    public Accepted addGithub(long userId, String url, String ref, boolean shared) {
        GithubCoordinates c = parseGithubUrl(url);
        String name = c.owner() + "/" + c.name();
        Repo repo = repos.findByOwnerAndName(userId, name)
                .orElseGet(() -> repos.create(userId, name, Repo.RepoSource.GITHUB, c.owner(), c.name(), ref, shared));
        return enqueue(repo, new IngestionWorker.GithubSource(c.owner(), c.name(), ref == null || ref.isBlank() ? repo.gitRef() : ref));
    }

    // Adds uploaded documents to a named document collection (created on first upload).
    public Accepted addUploads(long userId, String collectionName, List<RepoFile> files) {
        if (files.isEmpty()) {
            throw ApiException.badRequest("No files uploaded");
        }
        String name = "docs:" + collectionName;
        Repo repo = repos.findByOwnerAndName(userId, name)
                .orElseGet(() -> repos.create(userId, name, Repo.RepoSource.UPLOAD, null, null, null, false));
        if (repo.source() != Repo.RepoSource.UPLOAD) {
            throw ApiException.conflict("A repository with that name already exists");
        }
        return enqueue(repo, new IngestionWorker.UploadSource(files));
    }

    // Re-indexes an existing GitHub repository at its stored ref (only changed files are re-embedded).
    public Accepted reindex(Repo repo) {
        if (repo.source() != Repo.RepoSource.GITHUB) {
            throw ApiException.badRequest("Only GitHub repositories can be re-indexed; upload documents again instead");
        }
        return enqueue(repo, new IngestionWorker.GithubSource(repo.githubOwner(), repo.githubName(), repo.gitRef()));
    }

    // Creates the job row and submits it, refusing if the repository is already being indexed.
    private Accepted enqueue(Repo repo, IngestionWorker.Source source) {
        if (jobs.hasActiveJob(repo.id())) {
            throw ApiException.conflict("An ingestion job is already running for this repository");
        }
        IngestionJob job;
        try {
            job = jobs.create(repo.id());
        } catch (DuplicateKeyException e) {
            throw ApiException.conflict("An ingestion job is already running for this repository");
        }
        worker.submit(job.id(), repo.id(), source);
        return new Accepted(repo.id(), job.id());
    }
}
