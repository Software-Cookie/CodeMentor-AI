> Ablation run for ADR-007: same harness, embedding model = all-MiniLM-L6-v2 int8 (model_qint8_avx512.onnx).

# CodeMentor AI - Evaluation Report

Generated: 2026-10-26T10:02:19.817023300Z  
Dataset version: 1, examples evaluated: 50

## Indexed repositories

| Repository | Commit | Files | Chunks |
|---|---|---:|---:|
| spring-projects/spring-petclinic | `500158f732` | 103 | 356 |
| google/gson | `57731049da` | 290 | 4429 |

## Retrieval quality by strategy

| Strategy | Recall@5 | Recall@10 | MRR | p50 latency | p95 latency |
|---|---:|---:|---:|---:|---:|
| vector-only | 0.860 | 0.890 | 0.744 | 12 ms | 18 ms |
| keyword-only | 0.560 | 0.740 | 0.495 | 98 ms | 197 ms |
| hybrid (RRF) | 0.860 | 0.880 | 0.705 | 85 ms | 189 ms |
| hybrid + rerank | 0.820 | 0.890 | 0.677 | 1211 ms | 1386 ms |

Recall@k = share of the expected source files that appear in the top-k retrieved chunks. MRR = mean reciprocal rank of the first chunk from an expected file. Latency includes query embedding.

## Generation quality (LLM-as-judge)

Not run in this evaluation (run `./gradlew eval -PevalArgs="--generation --sample=10"` with an LLM provider configured).

## End-to-end latency (cached vs uncached)

Not measured in this run (requires --generation).

## Ingestion throughput

9.9 chunks/second (chunk + embed + store, local ONNX embeddings).

## CI regression gate

Strategy gated: HYBRID_RERANK  
Result: **PASSED** - Gate skipped

## Configuration

| Setting | Value |
|---|---|
| embeddingModel | all-MiniLM-L6-v2 (ONNX, 384 dims) |
| reranker | cross-encoder |
| rrfK | 60 |
| vectorCandidates | 30 |
| keywordCandidates | 30 |
| rerankCandidates | 30 |
| finalTopK | 8 |
| hnswEfSearch | 100 |
| codeMaxTokens | 450 |
| docTargetTokens | 600 |
| chunkKinds | [METHOD, TYPE, WINDOW, SECTION] |
| llmProviders | [ollama] |

Reproduce: `docker compose up -d` then `./gradlew eval` (add `-PevalArgs="--generation --sample=10"` for generation metrics).
