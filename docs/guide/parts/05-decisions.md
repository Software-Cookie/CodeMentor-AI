## 5. Design decisions and trade-offs (ADRs)

Full records live in `docs/adr/`. Each decision below states the choice, the evidence, and what was given up.

| ADR | Decision | Evidence / reason | Trade-off |
|---|---|---|---|
| 000 | Java 21 + Spring Boot 3.5 + Spring AI 1.1.8; Postgres + pgvector | Spring AI 2.x needs Boot 4; one datastore for relational data, vectors and full-text | Very large scale needs sharding or a dedicated vector engine |
| 001 | One OpenAI-compatible client; ModelRouter with retry, jittered backoff, cooldown, fallback | Gemini, Groq and Ollama all speak the protocol; WireMock tests prove 429 -> fallback | No provider-specific features |
| 002 | AST method chunks + skeletons (450 tok), heading-aware docs (400-800), compact embedding label | Vector recall@5 0.53 -> 0.86 with the compact label, comment-free skeletons and ranking priors | chars/4 token estimate is approximate |
| 003 | Hybrid: HNSW + BM25 (binary TF) over identifier-split tsvector, RRF k=60, test prior, per-file diversity | Hybrid recall@5 0.57 -> 0.84 after failure analysis | Vector-only is slightly higher on this set (0.86) |
| 004 | Cross-encoder blended via RRF, 256-token window; `none` on 512 MB hosts | Replace: 0.75; blend 512: 0.81 at 2.7 s; blend 256: 0.82 at 1.1 s | Web-trained re-ranker; costs CPU |
| 005 | Semantic cache: cosine >= 0.95, key (repo, index version), grounded first-turn answers only | Paraphrase hit at 0.998: 53 s -> 0.33 s locally | Lower hit rate than a looser threshold |
| 006 | Rules in system msg, numbered `<source cite>` context in user msg, token budget, citation normaliser + validator | Small model citations went from 0 valid to all valid | Narrow ranges outside a source are rejected |
| 007 | 512 MB budget: `-Xmx300m`, SerialGC, int8 models baked in, re-ranker off | Fits Render free | int8 may be slower on CPUs without AVX-512 VNNI |
| 008 | User-controlled agent loop (8 steps, 60k tokens, compaction), traces; MCP Streamable HTTP with `mcp` scope | Deterministic WireMock tests; least privilege | Small local models reason weakly |
| 009 | HS256 JWT pinned + scopes, Redis Lua token bucket (fail open), noisy-OR injection heuristics, redaction | `alg=none` and tampered tokens rejected in tests | localStorage token (XSS trade-off) |

### Parameters and why these values

| Parameter | Value | Why |
|---|---|---|
| RRF k | 60 | Value from the original paper; ranking insensitive to k in 30-100 with two lists |
| Candidates per retriever | 30 | Enough depth for fusion and re-ranking; recall@10 plateaus around here |
| Final top-K | 8 (max 2 per file) | Fits the context budget of a 4k-token local model; diversity for multi-file questions |
| HNSW m / ef_construction / ef_search | 16 / 64 / 100 | pgvector defaults for build; ef_search raised for recall, still about 14 ms |
| Code chunk budget / overlap | 450 tokens / 15% | Most methods fit whole; parts overlap so no line is lost at a boundary |
| Doc chunk target (min-max) / overlap | 600 (400-800) / 12% | Spec range; heading boundaries preferred |
| Cache threshold | 0.95 cosine | Paraphrases score 0.96-0.99; related-but-different questions 0.85-0.93 |
| Test-file prior | x0.5 | Tests repeat the identifiers of the code they test and crowded out implementations |
| Agent limits | 8 steps, 60k tokens | Bounded cost per investigation; typical runs use 2-4 steps |
| Rate limits | 10 burst, 10/min, 200/day per user | Protects free LLM quotas without hurting interactive use |
| Context budget | 2,000 tokens (Ollama) / 6,000 (Gemini/Groq) | Ollama's default 4,096-token window holds prompt + answer |
