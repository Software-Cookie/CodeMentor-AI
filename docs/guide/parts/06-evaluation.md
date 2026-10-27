## 6. Evaluation report and how to reproduce it

### 6.1 Method
- **Golden set** (`eval/datasets/golden.json`, generated and verified by `eval/datasets/build_golden.py`): 50 questions,
  25 over `spring-projects/spring-petclinic@500158f` and 25 over `google/gson@5773104`. Each lists the files that must
  be retrieved and a short reference answer. Every expected file was checked to exist at the pinned commit.
- **Retrieval metrics** (from scratch, `RetrievalMetrics`): recall@5, recall@10 (share of expected files present in
  the top-k chunks), MRR (first chunk from an expected file), latency p50/p95 per strategy.
- **Generation metrics**: grounded answers built exactly like the chat path (same prompt, same context budget), judged
  by an LLM with a fixed 1-5 rubric for faithfulness and relevance (normalised to 0-1); citation accuracy = valid
  citations / all citations; share of answers citing an expected file; refusal rate.
- **Latency**: each sampled question is asked twice through the real `ChatService`; the first is uncached, the
  second should hit the semantic cache.
- **Gate**: hybrid+rerank recall@5 is compared per example with `eval/baseline.json`; a drop of more than 5 points fails CI.

### 6.2 Retrieval results

| Strategy | Recall@5 | Recall@10 | MRR | p50 | p95 |
|---|---:|---:|---:|---:|---:|
| vector-only | 0.860 | 0.900 | 0.774 | 14 ms | 22 ms |
| keyword-only (BM25) | 0.560 | 0.740 | 0.495 | 28 ms | 195 ms |
| hybrid (RRF) | 0.840 | 0.880 | 0.718 | 26 ms | 191 ms |
| hybrid + rerank (blended cross-encoder, 256 tokens) | 0.820 | 0.900 | 0.667 | 1,090 ms | 1,268 ms |

### 6.3 Ablations (how the numbers were reached)

| Run | vector R@5 | keyword R@5 | hybrid R@5 | hybrid+rerank R@5 |
|---|---:|---:|---:|---:|
| 1. First run: full header embedded, `ts_rank_cd` only, no priors | 0.53 | 0.33 | 0.57 | 0.60 |
| 2. + compact embedding text, BM25 IDF, test prior, diversity, compact skeletons | 0.86 | 0.56 | 0.84 | 0.75 (re-ranker replaces order) |
| 3. + re-ranker blended with first stage (RRF) | 0.86 | 0.56 | 0.84 | 0.81 |
| 4. + cross-encoder window 512 -> 256 tokens | 0.86 | 0.56 | 0.84 | **0.82** (2.4x faster) |
| int8 embeddings (production image) | 0.86 | 0.56 | 0.86 | 0.82 |

### 6.4 Generation and latency results

Answering model and judge: `qwen3:4b-instruct` via Ollama (local GPU). Sample: 4 questions spread across both
repositories (generation with a local 4B model takes 1-2 minutes per answer on this laptop).

| Metric | Value |
|---|---:|
| Faithfulness (judge, 0-1) | 1.00 |
| Answer relevance (judge, 0-1) | 1.00 |
| Citation accuracy (valid / all) | 1.00 |
| Answers citing an expected file | 0.50 |
| "I don't know" rate | 0.25 |
| Uncached answer latency p50 / p95 | 5.8 s / 46.0 s |
| Semantic-cache hit latency p50 / p95 | 57 ms / 221 ms |
| Cache hit rate on repeated questions | 0.75 (the refusal is deliberately not cached) |

Reading the numbers: the refusal shows the "I don't know" path working instead of guessing; citations were always
valid because the validator only accepts lines that were shown to the model; the judge and the answering model are
the same small model, which inflates scores, so this is a smoke test rather than a benchmark. With a hosted model
the same command evaluates 10-50 samples in a few minutes.

### 6.5 Reproduce
```powershell
docker compose up -d
.\gradlew.bat eval                                              # retrieval, ~5 min the first time (indexes 393 files)
.\gradlew.bat eval -PevalArgs="--generation --sample=10"        # + judge and latency (needs an LLM)
.\gradlew.bat eval -PevalArgs="--subset=20 --skip-gate"         # what CI runs on pull requests (plus generation on 5)
$env:LLM_PROFILE="groq"; .\gradlew.bat eval -PevalArgs="--generation --sample=10"   # judge with a hosted model
```
Outputs: `docs/eval/report.md` (tables), `docs/eval/results.json` (UI dashboard), `eval/baseline.json` (with `--update-baseline`).

### 6.6 Limits of this evaluation
- 50 questions over two Java repositories: enough to catch regressions and compare strategies, not to claim
  general performance. Expected files were chosen by the author; graded relevance (nDCG) is not used.
- The local judge is a 4B model; a hosted model (Groq/Gemini) as judge, plus spot-checking by hand, is more reliable.
- Latency was measured on a laptop with a GTX 1650 shared with other workloads.
