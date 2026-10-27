# CodeMentor AI - Evaluation Report

Generated: 2026-10-26T12:22:25.013308500Z  
Dataset version: 1, examples evaluated: 50

## Indexed repositories

| Repository | Commit | Files | Chunks |
|---|---|---:|---:|
| spring-projects/spring-petclinic | `500158f732` | 103 | 356 |
| google/gson | `57731049da` | 290 | 4429 |

## Retrieval quality by strategy

| Strategy | Recall@5 | Recall@10 | MRR | p50 latency | p95 latency |
|---|---:|---:|---:|---:|---:|
| vector-only | 0.860 | 0.900 | 0.774 | 20 ms | 2357 ms |
| keyword-only | 0.560 | 0.740 | 0.495 | 164 ms | 2069 ms |
| hybrid (RRF) | 0.840 | 0.880 | 0.718 | 118 ms | 2341 ms |
| hybrid + rerank | 0.820 | 0.900 | 0.667 | 1203 ms | 3230 ms |

Recall@k = share of the expected source files that appear in the top-k retrieved chunks. MRR = mean reciprocal rank of the first chunk from an expected file. Latency includes query embedding.

## Generation quality (LLM-as-judge)

| Metric | Value |
|---|---:|
| Sample size (judged) | 4 (4) |
| Answering model | ollama |
| Faithfulness (0-1) | 1.000 |
| Answer relevance (0-1) | 1.000 |
| Citation accuracy | 1.000 |
| Answers citing an expected file | 0.500 |
| "I don't know" rate | 0.250 |

## End-to-end latency (cached vs uncached)

| Path | p50 | p95 |
|---|---:|---:|
| Uncached (retrieve + rerank + generate) | 5768 ms | 45963 ms |
| Semantic cache hit | 57 ms | 221 ms |

Cache hit rate on repeated questions: 0.750 over 4 questions.

## Ingestion throughput

15.1 chunks/second (chunk + embed + store, local ONNX embeddings).

## CI regression gate

Strategy gated: HYBRID_RERANK  
Result: **PASSED** - recall@5 0.820 vs baseline 0.820 on 50 examples (drop 0.000, allowed 0.050)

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
