-- Phase 3: keyword search. A generated tsvector over search_text (content + split camelCase/snake_case identifiers)
-- and a GIN inverted index; ranked with ts_rank_cd (cover density) as a BM25-like signal.
ALTER TABLE chunk ADD COLUMN tsv tsvector GENERATED ALWAYS AS (to_tsvector('english', search_text)) STORED;
CREATE INDEX idx_chunk_tsv ON chunk USING gin (tsv);

-- Trigram index makes grepSymbol (substring search over raw files) fast.
CREATE EXTENSION IF NOT EXISTS pg_trgm;
CREATE INDEX idx_source_file_content_trgm ON source_file USING gin (content gin_trgm_ops);
