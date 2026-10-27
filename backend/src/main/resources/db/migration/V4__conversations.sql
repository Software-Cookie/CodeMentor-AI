-- Phase 4: JDBC-backed conversation memory (windowed + summarised).
CREATE TABLE conversation (
    id               UUID PRIMARY KEY,
    user_id          BIGINT      NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    repo_id          BIGINT      NOT NULL REFERENCES repo (id) ON DELETE CASCADE,
    summary          TEXT,                            -- rolling summary of messages older than the window
    summarized_upto  BIGINT      NOT NULL DEFAULT 0,  -- last message id folded into the summary
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE conversation_message (
    id              BIGSERIAL PRIMARY KEY,
    conversation_id UUID        NOT NULL REFERENCES conversation (id) ON DELETE CASCADE,
    role            VARCHAR(16) NOT NULL,             -- USER | ASSISTANT
    content         TEXT        NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_message_conversation ON conversation_message (conversation_id, id);
