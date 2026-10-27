# ADR-004: Re-ranker - local cross-encoder, blended with RRF, 256-token window; disabled on 512 MB hosts

- Status: Accepted
- Date: 2026-10-26

## Context
The spec asks to re-rank top-30 to top-8 with either an LLM re-ranker (structured scores) or a local cross-encoder
(ms-marco-MiniLM ONNX), configurable. Both are implemented (`app.retrieval.reranker = cross-encoder | llm | none`).

## Decision
- Default locally: **cross-encoder** `ms-marco-MiniLM-L6-v2` (ONNX Runtime in the JVM), input window **256** tokens,
  passage = compact label + code.
- **Blend instead of replace** (`rerank-blend: true`): final order = RRF(first-stage order, cross-encoder order).
- Production on Render free (shared 0.1 CPU, 512 MB): `reranker: none` by default (prod profile); enable with
  `RERANKER=cross-encoder` on stronger hardware (for example the Oracle VM).
- The LLM re-ranker remains available for cloud models with large context windows (30 passages do not fit a
  4k-token local model).

## Evidence (golden set, hybrid first stage recall@5 = 0.84, CPU laptop)

| Variant | Recall@5 | Recall@10 | MRR | p50 latency |
|---|---:|---:|---:|---:|
| No re-ranker (hybrid) | 0.84 | 0.88 | 0.718 | 26 ms |
| Cross-encoder, replace order, 512 window | 0.75 | 0.87 | 0.632 | 2.7 s |
| Cross-encoder, **blend**, 512 window | 0.81 | 0.90 | 0.657 | 2.7 s |
| Cross-encoder int8, blend, 512 window | 0.79 | 0.90 | 0.665 | 2.7 s |
| **Cross-encoder, blend, 256 window** | **0.82** | **0.90** | 0.667 | **1.1 s** |

## Consequences
- The MS MARCO cross-encoder was trained on web passages, not code; used alone it overruled good first-stage
  evidence (0.84 -> 0.75). Blending keeps its benefit at depth (recall@10 0.88 -> 0.90) without that loss.
- Re-ranking costs ~1 s of CPU per query here; on a free shared CPU this would be many seconds, hence `none` in prod.
- A code-specific cross-encoder (or an LLM re-ranker on a fast hosted model) is the next experiment; the eval
  harness makes that a one-command comparison.
