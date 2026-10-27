package dev.codementor.ingestion;

import java.time.Instant;

// A row of ingestion_job: the durable record of one (re-)indexing run and its progress.
public record IngestionJob(
        long id,
        long repoId,
        JobStatus status,
        int totalFiles,
        int processedFiles,
        int skippedFiles,
        int deletedFiles,
        int chunksCreated,
        Double chunksPerSecond,
        String errorMessage,
        Instant createdAt,
        Instant startedAt,
        Instant finishedAt) {

    // Job lifecycle.
    public enum JobStatus { QUEUED, RUNNING, SUCCEEDED, FAILED }

    // Progress in percent (0-100) for the UI progress bar.
    public int percent() {
        if (status == JobStatus.SUCCEEDED) {
            return 100;
        }
        return totalFiles == 0 ? 0 : (int) Math.min(100, (processedFiles * 100L) / totalFiles);
    }
}
