-- Phase 2: chunks with 384-dim embeddings (all-MiniLM-L6-v2) and an HNSW index for cosine distance.
CREATE EXTENSION IF NOT EXISTS vector;

CREATE TABLE chunk (
    id          BIGSERIAL PRIMARY KEY,
    repo_id     BIGINT      NOT NULL REFERENCES repo (id) ON DELETE CASCADE,
    file_id     BIGINT      NOT NULL REFERENCES source_file (id) ON DELETE CASCADE,
    path        TEXT        NOT NULL,
    language    VARCHAR(32) NOT NULL,
    kind        VARCHAR(16) NOT NULL,                 -- METHOD | TYPE | WINDOW | SECTION
    symbol      TEXT,                                 -- e.g. OwnerController#processFindForm(Owner,BindingResult,Model)
    start_line  INT         NOT NULL,
    end_line    INT         NOT NULL,
    header      TEXT        NOT NULL,                 -- context header: file, package, imports summary, enclosing type
    content     TEXT        NOT NULL,                 -- exact source lines start_line..end_line
    search_text TEXT        NOT NULL,                 -- content + split identifiers, feeds the tsvector (Phase 3)
    embedding   vector(384) NOT NULL
);

-- HNSW graph index. m = max links per node (graph degree), ef_construction = candidate list size while building.
-- Higher values => better recall, slower build, more memory. Query-time recall is tuned with hnsw.ef_search.
CREATE INDEX idx_chunk_embedding_hnsw ON chunk USING hnsw (embedding vector_cosine_ops) WITH (m = 16, ef_construction = 64);

-- Metadata filters: repo is always filtered; path prefix uses text_pattern_ops so LIKE 'src/main/%' can use the index.
CREATE INDEX idx_chunk_repo_path ON chunk (repo_id, path text_pattern_ops);
CREATE INDEX idx_chunk_repo_language ON chunk (repo_id, language);
CREATE INDEX idx_chunk_file ON chunk (file_id);
