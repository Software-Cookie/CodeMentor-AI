# ADR-005: Semantic cache - cosine >= 0.95, scoped to (repo, index version), grounded first-turn answers only

- Status: Accepted
- Date: 2026-10-26

## Context
Free LLM quotas are small and generation is the slowest stage (seconds), while many users ask the same questions
with different wording.

## Decision
- Key = **(repoId, indexVersion)**; value = list of (question, embedding, serialized answer).
  `indexVersion` increases only when ingestion changes content, so re-indexing silently invalidates stale answers
  without deleting anything (old keys expire by TTL, 24 h).
- Hit = best cosine similarity >= **0.95** between question embeddings (MiniLM, same model as retrieval).
- Only **stand-alone** questions (first turn of a conversation, no filters) are looked up/stored: a follow-up such as
  "and where is it tested?" depends on conversation history.
- Only **grounded** answers are stored: at least one citation and every citation valid; refusals are not cached.
- Storage: Redis hash per (repo, version), linear cosine scan over at most 300 entries (works on Upstash free tier,
  which has no vector-search module); in-memory implementation when Redis is disabled. Failures degrade to a miss.

## Evidence
- Local test: a reworded question hit with similarity 0.998 and returned in **0.33 s instead of 53 s** (Ollama).
- `ChatIT` verifies: invalid-citation answers are not cached; a paraphrase is served from cache without an LLM call.
- See docs/eval/report.md for cached vs uncached p50/p95 measured by the harness.

## Why 0.95
MiniLM similarities for paraphrases of the same code question are typically 0.96-0.99; different questions about
the same file ("what does X do" vs "where is X called") often score 0.85-0.93. 0.95 favours precision: a wrong
cached answer is worse than a cache miss. The threshold is configurable (`app.cache.similarity-threshold`).

## Consequences
- Linear scan is O(entries x 384) per lookup, fine for <= 300 entries; at scale use Redis Stack / pgvector HNSW
  for the cache, plus per-tenant partitioning.
