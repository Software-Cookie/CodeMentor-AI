-- Phase 1: users, repositories, ingestion jobs and the raw source files.
-- Raw file content lives in the database so agent tools (readFile, grepSymbol, listDirectory)
-- can only ever read what was ingested: a natural sandbox with no filesystem access at all.

CREATE TABLE app_user (
    id            BIGSERIAL PRIMARY KEY,
    email         VARCHAR(254) NOT NULL UNIQUE,
    password_hash VARCHAR(100) NOT NULL,
    role          VARCHAR(16)  NOT NULL DEFAULT 'USER',
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE repo (
    id            BIGSERIAL PRIMARY KEY,
    owner_id      BIGINT       NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    name          VARCHAR(200) NOT NULL,
    source        VARCHAR(16)  NOT NULL,              -- GITHUB | UPLOAD
    github_owner  VARCHAR(100),
    github_name   VARCHAR(100),
    git_ref       VARCHAR(200),
    commit_sha    VARCHAR(64),
    shared        BOOLEAN      NOT NULL DEFAULT FALSE, -- demo repos readable by every user
    status        VARCHAR(16)  NOT NULL DEFAULT 'NEW', -- NEW | INDEXING | READY | FAILED
    index_version INT          NOT NULL DEFAULT 0,     -- bumped on every content change; part of the semantic-cache key
    file_count    INT          NOT NULL DEFAULT 0,
    chunk_count   INT          NOT NULL DEFAULT 0,
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT uq_repo_owner_name UNIQUE (owner_id, name)
);

CREATE TABLE ingestion_job (
    id                BIGSERIAL PRIMARY KEY,
    repo_id           BIGINT      NOT NULL REFERENCES repo (id) ON DELETE CASCADE,
    status            VARCHAR(16) NOT NULL,           -- QUEUED | RUNNING | SUCCEEDED | FAILED
    total_files       INT         NOT NULL DEFAULT 0,
    processed_files   INT         NOT NULL DEFAULT 0,
    skipped_files     INT         NOT NULL DEFAULT 0,
    deleted_files     INT         NOT NULL DEFAULT 0,
    chunks_created    INT         NOT NULL DEFAULT 0,
    chunks_per_second DOUBLE PRECISION,
    error_message     TEXT,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    started_at        TIMESTAMPTZ,
    finished_at       TIMESTAMPTZ
);

CREATE INDEX idx_job_repo ON ingestion_job (repo_id, created_at DESC);
CREATE INDEX idx_job_status ON ingestion_job (status);
-- At most one active job per repository, enforced by the database (no race between "check" and "insert").
CREATE UNIQUE INDEX uq_job_active_per_repo ON ingestion_job (repo_id) WHERE status IN ('QUEUED', 'RUNNING');

CREATE TABLE source_file (
    id           BIGSERIAL PRIMARY KEY,
    repo_id      BIGINT      NOT NULL REFERENCES repo (id) ON DELETE CASCADE,
    path         TEXT        NOT NULL,
    language     VARCHAR(32) NOT NULL,
    content      TEXT        NOT NULL,
    content_hash CHAR(64)    NOT NULL,                -- SHA-256: unchanged hash => file skipped on re-ingestion
    line_count   INT         NOT NULL,
    size_bytes   INT         NOT NULL,
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_file_repo_path UNIQUE (repo_id, path)
);
