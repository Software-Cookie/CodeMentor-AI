# CodeMentor AI - Learning Log

One entry per build phase: what was built, the concepts behind it, what went wrong (and the root-cause fix), and
three "check your understanding" questions with short answers.

---

## Phase 0 - Setup, provider profiles, ModelRouter, health
**Built:** Gradle multi-project (`backend`, root `eval` task), Spring Boot 3.5.16 + Spring AI 1.1.8,
`docker-compose.yml` (pgvector, Redis, optional Ollama/app/observability), profiles `gemini`/`groq`/`ollama`,
`LlmProviderFactory` (one OpenAI-compatible client per provider), `ModelRouter`, `/actuator/health` with an `llm` section.

**Concepts:** OpenAI-compatible APIs; retryable (429/5xx/timeout) vs non-retryable (4xx) errors; exponential backoff
with jitter; circuit-breaker style cooldown; fallback only before the first streamed token.

**Pitfalls:** Spring AI 2.x needs Boot 4, so 1.1.x was chosen (ADR-000). Port clashes with other local projects, so
the defaults moved to 8088/5433/6380. Spring AI's error message format is "429 TOO_MANY_REQUESTS - body", so the
classifier parses the status from the message as well as from exception types.

**Check your understanding**
1. Why disable Spring AI's internal RetryTemplate? *So retries and fallback live in one place (the router) and a
   429 can switch providers instead of retrying the same exhausted quota for minutes.*
2. Why can't a stream fall back after the first token? *The user has already seen text from model A; splicing model
   B's continuation would produce an incoherent answer.*
3. What does jitter prevent? *Synchronized retry storms when many clients are throttled at the same moment.*

---

## Phase 1 - Ingestion and chunking
**Built:** `GitHubClient` (ref -> commit SHA -> zipball), `ZipExtractor` (zip-slip, zip-bomb, binary, minified and
vendor filtering), `DocumentTextExtractor` (Tika, content-type check), `JavaAstChunker`, `MarkdownChunker`,
`LineWindowChunker`, `IngestionWorker` on virtual threads with a semaphore, DB-backed job table, SHA-256 idempotency,
crash recovery on startup.

**Concepts:** AST-aware chunking (one method = one meaning), context headers, overlap, heading-aware recursive
splitting, idempotent pipelines, durable job state.

**Pitfalls:** a TYPE skeleton must keep real line numbers even though bodies are elided, so its lines carry
`NN|` prefixes. A partial unique index enforces "one active job per repo" (the check-then-insert race).

**Check your understanding**
1. Why chunk Java by method instead of fixed windows? *A method is a coherent unit; windows split methods and mix
   unrelated code, which blurs embeddings and citations.*
2. How does re-indexing avoid re-embedding unchanged files? *Each file's hash (index fingerprint + content) is
   compared with the stored hash; equal means skip.*
3. Why store raw files in Postgres? *Agent/MCP tools read only these rows, which sandboxes file access to the
   ingested repository.*

---

## Phase 2 - Local embeddings and pgvector
**Built:** ONNX all-MiniLM-L6-v2 via `TransformersEmbeddingModel`, Flyway schema with `vector(384)`, HNSW index
(`m=16`, `ef_construction=64`), `ef_search=100`, iterative scan, language/path filters.

**Concepts:** embeddings and cosine similarity; HNSW (multi-layer proximity graph, greedy search; `m` = links per
node, `ef_construction` = build-time candidates, `ef_search` = query-time candidates; higher = better recall, slower)
vs IVFFlat (k-means lists, `lists`/`probes`, needs training data, faster build, lower recall at equal latency);
post-filtering problems and iterative index scans.

**Pitfalls:** MiniLM truncates at 256 word pieces; the long header used half of that window (fixed in Phase 3).

**Check your understanding**
1. When would you pick IVFFlat over HNSW? *Very large, mostly static collections where build time/memory matter
   more than the best recall-latency trade-off.*
2. Why can a filtered HNSW query return fewer than k rows? *The index returns the nearest neighbours first and the
   WHERE clause removes many; iterative scan keeps searching.*
3. Why normalise nothing before cosine distance in pgvector? *`<=>` computes cosine distance directly; it is
   invariant to vector length.*

---

## Phase 3 - Keyword search, RRF, multi-query, re-ranking, golden set
**Built:** identifier-aware `tsvector`, BM25 (binary TF) scoring with IDF from GIN-index document counts, RRF (k=60),
test-file prior, per-file diversity, multi-query rewriter, cross-encoder and LLM re-rankers, golden dataset
(50 questions, two pinned repos), eval harness.

**Concepts:** BM25 (IDF, TF saturation k1, length normalisation b); why `ts_rank_cd` alone is not BM25; Reciprocal
Rank Fusion; bi-encoder vs cross-encoder; recall@k and MRR.

**Pitfalls (with numbers):** first run hybrid+rerank recall@5 = 0.60. Failure analysis found (a) no IDF, (b) tests
outranking code, (c) long headers in embeddings, (d) giant skeletons. After fixes: vector 0.86, hybrid 0.84. The
MS MARCO cross-encoder alone hurt (0.75); blending its order with the first stage via RRF and a 256-token window
gave 0.82 at 1.1 s.

**Check your understanding**
1. Why fuse ranks instead of scores? *Cosine and BM25 scores are on different, query-dependent scales; ranks are comparable.*
2. Why does a cross-encoder beat a bi-encoder on precision? *It reads query and passage together, so attention compares them token by token.*
3. Why pin the golden repos to commits? *So the numbers are reproducible and regressions are real, not upstream changes.*

---

## Phase 4 - RAG chat
**Built:** `GroundedRagAdvisor` (custom Spring AI advisor), grounded prompt with `cite=""` sources and line
numbers, context token budget, "no context -> no LLM call", JDBC summarising chat memory with the stock
`MessageChatMemoryAdvisor`, SSE streaming with a `<think>` tag filter, citation normaliser + validator.

**Pitfalls:** Ollama rejected a 4,161-token prompt (4,096 window), so a context budget was added. qwen3-4b cited
`[source id="4"]`, fixed by putting ready-made citations into the sources and normalising `[source N]`.
SSE responses finish on an ASYNC dispatch, which Spring Security must permit.

**Check your understanding**
1. Why put retrieved text in the user message, not the system message? *It is untrusted; mixing it with system
   rules lets injected text masquerade as instructions.*
2. Why summarise old turns instead of truncating? *Truncation forgets early decisions; a rolling summary keeps them in a bounded size.*
3. How is a hallucinated citation detected? *It must overlap a line range that was actually in the prompt; otherwise it is replaced.*

---

## Phase 5 - Agent and MCP
**Built:** six read-only tools, user-controlled tool loop (8 steps, 60k tokens, history compaction, forced final
answer), persisted traces, MCP server (Streamable HTTP) with `mcp`-scoped tokens, plain-text tool results.

**Pitfalls:** Spring AI JSON-encodes `String` tool results (escaped `\n`), which wastes tokens and confuses models,
so a `PlainTextResultConverter` was added.

**Check your understanding**
1. Why run the tool loop yourself? *To enforce step/token budgets and persist a trace of every tool call.*
2. Why a separate token scope for MCP? *Least privilege: a long-lived token in a config file can only call read-only tools.*
3. Why can MCP clients only see GitHub repositories? *Uploads may be private; public code is safe to expose to any authenticated client.*

---

## Phase 6 - Evaluation harness and CI gate
**Built:** `./gradlew eval` (EvalMain/EvalRunner), recall@5/@10, MRR, LLM-as-judge (faithfulness, relevance, fixed
rubric, JSON), citation accuracy, cached vs uncached latency, report + JSON for the dashboard, baseline with
per-example recall so CI can compare on a subset, `eval.yml` workflow.

**Pitfalls:** the eval generation path missed the context budget (overflowed a 4k model), now shared with chat.
Local model cold start (~3 min) exceeded the 90 s timeout, so the Ollama profile uses 300 s.

**Check your understanding**
1. Why per-example baselines? *A 20-question CI subset must be compared with the same 20 questions, not the 50-question mean.*
2. What does faithfulness measure that relevance does not? *Whether claims are supported by the retrieved context (hallucination), not whether the question was addressed.*
3. Why normalise judge scores and exclude unparseable verdicts? *To keep averages comparable and avoid counting judge failures as zeros.*

---

## Phase 7 - Production features
**Built:** semantic cache (cosine >= 0.95, keyed by repo + index version, grounded first-turn answers only),
guardrails (noisy-OR injection scoring, PII/secret redaction line by line, log masking), JWT (HS256 pinned,
issuer/expiry, scopes), roles, token bucket (pure Java + Redis Lua with server clock, fail-open), daily cap,
Micrometer metrics (tokens, cost, stage latency, cache hit rate, fallbacks, guardrail events).

**Check your understanding**
1. Why key the cache on index version? *Re-indexing changes the code; answers computed from the old index must not be served.*
2. Why execute the token bucket in Lua? *Redis runs the script atomically, so concurrent requests from many replicas cannot double-spend tokens.*
3. Why fail open? *A Redis outage should degrade protection, not take the product down.*

---

## Phase 8 - React UI
**Built:** Vite + React 19 + TypeScript + Tailwind 4: login, repository manager with live job progress, streaming
chat with clickable citations and a code panel, agent trace viewer, eval dashboard. SSE over `fetch` (EventSource
cannot POST or send Authorization). Vitest tests for the SSE parser and citation linking.

**Check your understanding**
1. Why not EventSource? *It only supports GET without custom headers.*
2. How are model-generated links made safe? *react-markdown with a URL policy that allows only http(s)/mailto and our private `cite:` scheme.*
3. Why does the SSE parser hold a trailing `\r`? *A CRLF split across network chunks would otherwise become two line breaks and a fake event boundary.*

---

## Phase 9 - Observability, Docker, deploy
**Built:** multi-stage Dockerfile (layered jar, int8 models baked in, non-root, JVM tuned for 512 MB), Prometheus
+ Grafana dashboard as code, Render blueprint, Oracle VM stack with Caddy HTTPS, CI/CD workflows, deploy guide.

**Pitfalls (measured):** the first image was **OOM-killed** under `--memory=512m` during ingestion. Native Memory
Tracking showed the JVM committing only ~300 MB; the rest was ONNX Runtime's arena, which keeps its peak and grows
with batch x sequence^2. Embedding batch 2 (prod), `MALLOC_ARENA_MAX=2` and a C1-only JIT brought the peak to 354 MB.
Separately, local Postgres backends exited (code 2) only while a *containerised* backend connected through Docker
Desktop's `host.docker.internal` bridge; host-only runs were stable for hours. Mitigations: `shm_size: 256mb`,
Hikari keepalive and max-lifetime, and per-sample error handling in the eval. Production uses managed Postgres
(Neon/Supabase) or the same Docker network on the VM, where the backend reaches Postgres directly, not via the host bridge.

**Check your understanding**
1. Why bake models into the image? *No downloads at cold start and no dependency on Hugging Face availability.*
2. Why must the embedding model be part of the index fingerprint? *Vectors from different models are not comparable; a model change must re-embed everything.*
3. Why `exec java` in the entrypoint? *The JVM becomes PID 1 and receives SIGTERM for graceful shutdown.*
