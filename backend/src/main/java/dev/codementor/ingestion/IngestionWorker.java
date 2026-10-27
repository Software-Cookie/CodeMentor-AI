package dev.codementor.ingestion;

import dev.codementor.common.Hashing;
import dev.codementor.config.AppProperties;
import dev.codementor.embedding.EmbeddingService;
import dev.codementor.ingestion.chunk.Chunk;
import dev.codementor.ingestion.chunk.ChunkingService;
import dev.codementor.ingestion.github.GitHubClient;
import dev.codementor.observability.AppMetrics;
import dev.codementor.retrieval.ChunkStore;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Semaphore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

// Executes ingestion jobs on virtual threads (at most N concurrently, enforced by a semaphore).
//
// Per job:  fetch files -> for each file: hash -> unchanged? skip : chunk -> embed (batched) -> replace rows in ONE
// transaction -> delete files that disappeared -> bump repo.index_version if anything changed.
// Idempotent: re-running a job on an unchanged repository embeds nothing and leaves index_version unchanged,
// so semantic-cache entries stay valid. Progress is written to ingestion_job so the UI can poll it.
@Component
public class IngestionWorker {

    private static final Logger log = LoggerFactory.getLogger(IngestionWorker.class);

    // Version of the chunking + embedding pipeline. Together with the embedding model it forms the "index
    // fingerprint" that is hashed with every file, so changing how files are chunked or which model embeds them
    // re-embeds everything on the next ingestion, while unchanged files under an unchanged pipeline are skipped.
    static final String PIPELINE_VERSION = "pipeline-v2";
    private static final int PROGRESS_EVERY_FILES = 10;

    private final RepoRepository repos;
    private final JobRepository jobs;
    private final SourceFileRepository files;
    private final ChunkStore chunks;
    private final ChunkingService chunking;
    private final EmbeddingService embeddings;
    private final GitHubClient github;
    private final TransactionTemplate tx;
    private final AppMetrics metrics;
    private final ExecutorService executor;
    private final Semaphore permits;
    private final String indexFingerprint;

    // What to ingest: a GitHub snapshot (full replace) or uploaded files (additive).
    public sealed interface Source permits GithubSource, UploadSource {
    }

    // Download owner/name@ref from GitHub.
    public record GithubSource(String owner, String name, String ref) implements Source {
    }

    // Already-extracted uploaded documents.
    public record UploadSource(List<RepoFile> files) implements Source {
    }

    // Counters accumulated while indexing.
    record Stats(int processed, int skipped, int deleted, int chunks, boolean changed) {
    }

    // All collaborators are injected; the executor is the virtual-thread pool from AsyncConfig.
    public IngestionWorker(RepoRepository repos, JobRepository jobs, SourceFileRepository files, ChunkStore chunks,
                           ChunkingService chunking, EmbeddingService embeddings, GitHubClient github,
                           TransactionTemplate tx, AppMetrics metrics,
                           @Qualifier("ingestionExecutor") ExecutorService executor, AppProperties props) {
        this.repos = repos;
        this.jobs = jobs;
        this.files = files;
        this.chunks = chunks;
        this.chunking = chunking;
        this.embeddings = embeddings;
        this.github = github;
        this.tx = tx;
        this.metrics = metrics;
        this.executor = executor;
        this.permits = new Semaphore(Math.max(1, props.ingestion().maxConcurrentJobs()));
        // Vectors from different embedding models are not comparable, so the model identity is part of the hash too.
        String model = props.embedding().modelUri();
        this.indexFingerprint = PIPELINE_VERSION + "|" + props.embedding().provider() + "|"
                + (model == null || model.isBlank() ? "all-MiniLM-L6-v2-default" : model);
    }

    // Queues a job for asynchronous execution and returns immediately.
    public void submit(long jobId, long repoId, Source source) {
        executor.submit(() -> run(jobId, repoId, source));
    }

    // Runs a job on the calling thread (used by the evaluation harness and tests). Never throws.
    public void run(long jobId, long repoId, Source source) {
        try {
            permits.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            jobs.markFailed(jobId, "Interrupted before start");
            return;
        }
        long start = System.nanoTime();
        try {
            jobs.markRunning(jobId);
            repos.updateStatus(repoId, Repo.RepoStatus.INDEXING);
            String ref = null;
            String sha = null;
            List<RepoFile> input;
            boolean fullSnapshot;
            if (source instanceof GithubSource gh) {
                GitHubClient.Snapshot snapshot = github.fetch(gh.owner(), gh.name(), gh.ref());
                input = snapshot.files();
                ref = snapshot.ref();
                sha = snapshot.commitSha();
                fullSnapshot = true;
            } else {
                input = ((UploadSource) source).files();
                fullSnapshot = false;
            }
            Stats stats = index(jobId, repoId, input, fullSnapshot);
            double seconds = Math.max(1e-3, (System.nanoTime() - start) / 1e9);
            double chunksPerSecond = stats.chunks() / seconds;
            repos.markReady(repoId, ref, sha, stats.changed(), files.count(repoId), chunks.countByRepo(repoId));
            jobs.markSucceeded(jobId, stats.processed(), stats.skipped(), stats.deleted(), stats.chunks(), chunksPerSecond);
            log.info("Ingestion job {} done: files={} skipped={} deleted={} chunks={} ({} chunks/s)",
                    jobId, stats.processed(), stats.skipped(), stats.deleted(), stats.chunks(), Math.round(chunksPerSecond));
        } catch (Exception e) {
            log.warn("Ingestion job {} failed: {}", jobId, e.getMessage());
            jobs.markFailed(jobId, safeMessage(e));
            repos.updateStatus(repoId, chunks.countByRepo(repoId) > 0 ? Repo.RepoStatus.READY : Repo.RepoStatus.FAILED);
        } finally {
            permits.release();
        }
    }

    // Indexes the files: skip unchanged (same SHA-256), re-chunk changed/new ones, delete vanished ones.
    Stats index(long jobId, long repoId, List<RepoFile> input, boolean fullSnapshot) {
        Map<String, SourceFileRepository.FileState> existing = files.statesByPath(repoId);
        jobs.setTotal(jobId, input.size());
        int processed = 0;
        int skipped = 0;
        int chunkCount = 0;
        boolean changed = false;
        for (RepoFile file : input) {
            String hash = Hashing.sha256(indexFingerprint + "\n" + file.content());
            SourceFileRepository.FileState state = existing.remove(file.path());
            if (state != null && state.hash().equals(hash)) {
                skipped++;
            } else {
                List<Chunk> fileChunks = chunking.chunk(file.path(), file.language(), file.content());
                List<float[]> vectors = embeddings.embedDocuments(fileChunks.stream().map(Chunk::embeddingText).toList());
                tx.executeWithoutResult(status -> {
                    long fileId = files.upsert(repoId, file, hash);
                    chunks.deleteByFile(fileId);
                    if (!fileChunks.isEmpty()) {
                        chunks.insert(repoId, fileId, fileChunks, vectors);
                    }
                });
                chunkCount += fileChunks.size();
                metrics.recordChunks(fileChunks.size());
                changed = true;
            }
            processed++;
            if (processed % PROGRESS_EVERY_FILES == 0) {
                jobs.progress(jobId, processed, skipped, chunkCount);
            }
        }
        int deleted = 0;
        if (fullSnapshot) {
            for (SourceFileRepository.FileState gone : existing.values()) {
                files.delete(gone.id());
                deleted++;
                changed = true;
            }
        }
        return new Stats(processed, skipped, deleted, chunkCount, changed);
    }

    // Error text stored in the job row: the exception message only (no stack traces, no secrets).
    private static String safeMessage(Exception e) {
        String m = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        return m.length() > 500 ? m.substring(0, 500) : m;
    }
}
