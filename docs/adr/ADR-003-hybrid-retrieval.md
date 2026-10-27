# ADR-003: Hybrid retrieval (vector + BM25-style keyword) fused with RRF, plus ranking priors

- Status: Accepted
- Date: 2026-10-26

## Context
Code questions mix natural language ("how are owners searched") with exact identifiers ("NumberLimits",
"findByLastNameStartingWith"). Dense vectors capture meaning; keyword search captures exact tokens.

## Decision
1. **Vector search:** pgvector HNSW (`m=16`, `ef_construction=64`), cosine distance, `hnsw.ef_search=100`,
   `hnsw.iterative_scan=relaxed_order` so metadata filters do not under-fill results. 30 candidates.
2. **Keyword search:** Postgres `tsvector` (english config) over the chunk header + code + **split identifiers**
   (`validateJwtToken` -> `validate jwt token`), GIN index. Scored with **BM25 (binary term frequency)**:
   `score = sum idf(t) * (k1+1) / (1 + k1*(1 - b + b*|d|/avgdl))`, `idf = ln(1 + (N - df + 0.5)/(df + 0.5))`,
   `k1=1.2`, `b=0.75`; `df` comes from cheap GIN-index counts cached per repository state. 30 candidates.
3. **Fusion:** Reciprocal Rank Fusion, `k = 60` (implemented from scratch). Rank-based, so no score normalisation.
4. **Priors:** test files' scores are multiplied by 0.5 unless the question mentions tests; at most 3 chunks per
   file in the re-rank pool and 2 per file in the final top-K (diversity).

## Evidence (golden set: 50 questions, spring-petclinic + google/gson, pinned commits)

| Change | vector R@5 | keyword R@5 | hybrid R@5 | hybrid MRR |
|---|---:|---:|---:|---:|
| Baseline (full header embedded, ts_rank_cd only, no priors) | 0.53 | 0.33 | 0.57 | 0.50 |
| + compact embedding text, BM25 IDF scoring, test prior, per-file diversity, compact skeletons | **0.86** | **0.56** | **0.84** | **0.72** |

Failure analysis that drove the changes: (a) common terms such as "gson" and "json" dominated `ts_rank_cd`, which
has no IDF; (b) test files outranked implementations; (c) one 32-part skeleton could fill the whole top-5.

## Consequences
- On this dataset plain vector search has the best recall@5 (0.86 vs 0.84 for hybrid). Hybrid is kept because it is
  robust on exact-identifier and rare-token queries (integration-tested), which are common in real code questions,
  and it reaches the same recall@10 band (0.88 vs 0.90). This trade-off is visible on the eval dashboard.
- k = 60 is the value from the original RRF paper; with only two lists the ranking is insensitive to k in 30..100.
- Keyword latency p95 ~ 0.2 s is dominated by first-time df lookups; later queries hit the df cache.
