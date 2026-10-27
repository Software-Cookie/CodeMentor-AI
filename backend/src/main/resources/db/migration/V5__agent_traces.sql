-- Phase 5: persisted agent runs and a trace row for every step (tool, arguments, latency, tokens).
CREATE TABLE agent_run (
    id                BIGSERIAL PRIMARY KEY,
    user_id           BIGINT      NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    repo_id           BIGINT      NOT NULL REFERENCES repo (id) ON DELETE CASCADE,
    question          TEXT        NOT NULL,
    answer            TEXT,
    status            VARCHAR(16) NOT NULL,           -- RUNNING | COMPLETED | BUDGET_EXHAUSTED | FAILED
    steps             INT         NOT NULL DEFAULT 0,
    prompt_tokens     INT         NOT NULL DEFAULT 0,
    completion_tokens INT         NOT NULL DEFAULT 0,
    provider          VARCHAR(32),
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    finished_at       TIMESTAMPTZ
);

CREATE TABLE agent_step (
    id                BIGSERIAL PRIMARY KEY,
    run_id            BIGINT      NOT NULL REFERENCES agent_run (id) ON DELETE CASCADE,
    step_no           INT         NOT NULL,
    kind              VARCHAR(16) NOT NULL,           -- TOOL | ANSWER | ERROR
    tool_name         VARCHAR(64),
    arguments         TEXT,
    result_preview    TEXT,
    latency_ms        BIGINT      NOT NULL,
    prompt_tokens     INT         NOT NULL DEFAULT 0,
    completion_tokens INT         NOT NULL DEFAULT 0,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_agent_run_user ON agent_run (user_id, created_at DESC);
CREATE INDEX idx_agent_step_run ON agent_step (run_id, step_no);
