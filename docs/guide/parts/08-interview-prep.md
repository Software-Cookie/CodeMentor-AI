## 8. Interview preparation

### 8.1 The 60-second pitch
"CodeMentor AI is a retrieval-augmented assistant for codebases, built in Java 21 with Spring Boot and Spring AI. You
point it at a GitHub repo or upload docs; it chunks Java by AST (one method per chunk plus class skeletons), embeds
locally with an ONNX MiniLM model, and stores everything in Postgres with pgvector. Questions go through hybrid
retrieval: HNSW vector search plus a BM25 scorer I built on Postgres full-text, fused with Reciprocal Rank Fusion
and re-ranked. The answer streams over SSE, and every claim carries a file-and-line citation that is validated
against what the model actually saw. There's also a tool-using agent with a persisted trace, and the same tools are
exposed as an MCP server for Claude Code and Gemini CLI. I built an eval harness with 50 golden questions: a failure
analysis took recall@5 from 0.60 to 0.84 for hybrid. A semantic cache cuts repeated questions from tens of seconds to
a third of a second. It all runs on free tiers, with a model router that falls back from Gemini to Groq on 429s."

### 8.2 The 5-minute deep dive (structure)
1. **Problem (30 s).** Generic chatbots hallucinate about private code; developers need answers they can verify.
2. **Ingestion (60 s).** Async jobs on virtual threads, durable job table, idempotency by hashing (index fingerprint
   + content), AST chunking and why (semantic units, exact line ranges), zip-slip/zip-bomb defences.
3. **Retrieval (90 s).** Why hybrid (paraphrases vs exact identifiers); HNSW knobs; why `ts_rank_cd` is not BM25
   and how I added IDF; RRF and why ranks not scores; the failure analysis and numbers; the re-ranker that *hurt*
   until blended.
4. **Generation (60 s).** Custom Spring AI advisor, grounded prompt with numbered lines and `cite` attributes,
   context budget, skip-LLM-when-no-evidence, citation validation, SSE.
5. **Production (60 s).** ModelRouter (retry, jitter, cooldown, fallback), semantic cache keyed by index version,
   Redis Lua token bucket, JWT with pinned algorithm and scopes, guardrails, metrics, 512 MB Docker image.
6. **What I'd do next (30 s).** Code-specific re-ranker or LLM re-ranker on a fast hosted model, larger golden set,
   online feedback loop, durable queue for ingestion.

### 8.3 Whiteboard diagram (draw this)

```mermaid
flowchart LR
  U[User / MCP client] --> API[API + auth + rate limit]
  API --> C{Semantic cache}
  C -- hit --> U
  C -- miss --> R[Retriever]
  R --> V[(HNSW vectors)]
  R --> K[(BM25 inverted index)]
  V & K --> F[RRF fusion] --> RR[Re-ranker] --> P[Grounded prompt]
  P --> M[Model router] --> L1[Gemini] & L2[Groq] & L3[Ollama]
  M --> G[Citation check] --> U
  I[Ingestion workers] --> E[Embedder] --> V
  I --> K
```

### 8.4 "Design ChatGPT-for-your-docs at Google scale"
**Clarify:** tenants (enterprises), corpus size (say 10k tenants x 1M docs = 10B chunks), QPS (100k peak), latency
SLO (first token < 1.5 s p95), freshness (minutes), ACLs per document, regions/data residency, cost targets.

**Architecture.**
- **Ingestion:** connectors publish change events to a queue (Pub/Sub); stateless workers parse, chunk (format-aware),
  and embed on accelerator pools in large batches; idempotency by content hash; write to a sharded vector index and
  an inverted index; per-tenant index versions for cache invalidation; backfills via batch jobs.
- **Indexes:** shard by tenant (small tenants co-located, large tenants sharded by doc-id hash); ANN with ScaNN/HNSW
  per shard and product quantisation to cut memory; an inverted index (BM25) per shard; ACLs as filter attributes
  (pre-filter by allowed groups, or per-ACL partitions for large groups).
- **Serving:** query understanding (rewrite, language, intent) -> parallel sparse + dense retrieval per relevant
  shard -> fusion -> cross-encoder re-rank on accelerators (top-100 -> top-10) -> grounded generation with streaming
  -> citation and safety checks. Caches at three levels: exact (normalised query), semantic (embedding, per tenant
  and index version), and retrieval results.
- **Models:** a router across model sizes (small model for easy/cached-adjacent queries, large for hard ones),
  quota-aware fallback, speculative decoding and prompt caching for the shared system prompt.
- **Safety and privacy:** ACL enforcement in retrieval *and* at citation time, PII redaction, injection defences,
  audit logs, per-tenant encryption keys.
- **Quality:** offline golden sets per vertical, LLM-judge plus human raters, online A/B tests on answer acceptance,
  citation click-through, and regression gates on every model/index change.
- **Operations:** SLOs per stage (retrieve < 150 ms p95, re-rank < 200 ms, TTFT < 1.5 s), autoscaling on queue depth
  and accelerator utilisation, regional deployments, graceful degradation (drop the re-ranker, smaller model, cached
  answers) under load.

### 8.5 Cost and latency at 1M users
Assume 1M monthly users, 20 questions/user/month = 20M questions/month (about 8 QPS average, 80 QPS peak).
- **Tokens:** about 2,500 input (context) + 300 output per uncached answer.
- **Cache:** at a 30% semantic-cache hit rate, 14M answers reach the LLM: 35B input + 4.2B output tokens/month.
  At Flash-class prices ($0.30/M input, $2.50/M output) that is about $10.5k + $10.5k = **about $21k/month**.
  Each uncached answer costs about $0.0015 (2,500 x $0.30/M + 300 x $2.50/M). Raising the hit rate to 45% avoids 3M
  answers (about $4.5k/month); trimming context from 2,500 to 1,500 tokens saves about $4.2k/month.
- **Levers:** semantic + exact caching; smaller model for simple questions (routing by a classifier); context budget
  and better re-ranking (fewer, better chunks); prompt caching for the static system prompt; batch embedding on cheap
  CPUs (MiniLM int8); answer streaming (perceived latency); rate limits per user.
- **Latency budget (p95):** auth + cache lookup 10 ms; embedding 15 ms; vector + BM25 in parallel 40 ms; re-rank 150 ms
  on GPU (1 s on CPU here, hence disabled on tiny instances); time to first token 400-800 ms; streaming thereafter.
- **Storage:** 384-dim float32 = 1.5 KB per chunk; 100M chunks = 150 GB of vectors (+ HNSW overhead about 1.5-2x),
  or about 40 GB with int8/PQ.

### 8.6 Twenty questions with model answers
1. **Why RAG instead of fine-tuning?** Fresh, private, citable knowledge without retraining; fine-tuning teaches
   style or format, not facts you can cite, and goes stale.
2. **Why hybrid retrieval?** Dense finds meaning, sparse finds exact rare tokens (identifiers, error codes). Fusing
   both is robust across query types; measured hybrid 0.84 vs keyword 0.56 recall@5.
3. **Explain RRF and k.** Sum of 1/(k + rank) across lists; k = 60 damps top-rank dominance; rank-based, so no score
   normalisation is needed.
4. **HNSW parameters?** m (graph degree), ef_construction (build candidates), ef_search (query candidates); raise
   ef_search for recall at the cost of latency.
5. **How do you prevent hallucinated citations?** Number lines, provide `cite` strings, validate every citation
   overlaps shown evidence, replace invalid ones, measure citation accuracy.
6. **What happens when retrieval finds nothing?** The advisor returns a fixed "I don't know" without calling the LLM.
7. **How does the cache avoid stale answers?** It is keyed by repository index version, which bumps on any content
   change; only grounded first-turn answers are stored.
8. **Why 0.95?** Paraphrases score 0.96-0.99, related-but-different questions 0.85-0.93; a wrong cached answer is
   worse than a miss.
9. **How do you handle 429s?** Retry with exponential backoff and jitter, cooldown the provider, fall back to the next
   provider; streams fall back only before the first token.
10. **Why run the agent loop yourself?** Budgets (steps, tokens), traces, sanitising tool output, and compaction.
11. **How is file access sandboxed?** Tools read only database rows of one repository; no filesystem path ever
    reaches the OS; paths are validated against traversal.
12. **What is MCP and why expose it?** A JSON-RPC protocol for tools/resources; it lets Claude Code or Gemini CLI use
    the same tools; scoped tokens keep it least-privilege.
13. **How do you defend against prompt injection?** Delimit untrusted text, heuristics on input and context,
    read-only tools, output validation, never act on side effects without a human.
14. **How do you evaluate?** Golden set with expected files: recall@k, MRR; LLM-as-judge for faithfulness and
    relevance; citation accuracy; latency percentiles; CI gate on regressions.
15. **Your re-ranker made things worse. What did you do?** Measured it, found the domain mismatch, blended its ranking
    with the first stage via RRF, tuned the window to 256 tokens (0.82 at 1.1 s), and disabled it on small hosts.
16. **How does idempotent ingestion work?** Hash of (pipeline version + embedding model + content) per file; unchanged
    files skip; vanished files delete; index version bumps only on change.
17. **How do you make the rate limiter correct across replicas?** Redis Lua script runs atomically and uses Redis's
    clock; fail open on Redis outage.
18. **Why JWT and how do you stop `alg=none`?** Stateless API for an SPA; the decoder is pinned to HS256 and checks
    issuer and expiry, so unsigned or re-signed tokens fail.
19. **How did you fit into 512 MB?** `-Xmx300m`, SerialGC, int8 ONNX models, lazy re-ranker, virtual threads,
    excluded PyTorch, small connection pool.
20. **What would you improve first?** Code-aware re-ranking, a larger golden set with harder multi-hop questions,
    an online feedback loop, and a durable ingestion queue.

### 8.7 STAR story: "a time your metrics surprised you"
- **Situation:** first end-to-end eval: hybrid+rerank recall@5 0.60 against a 0.80 target.
- **Task:** find the root causes without overfitting the 50 questions.
- **Action:** per-question failure analysis showed four systematic issues (no IDF, tests crowding out code, embedding
  window wasted on imports, oversized skeletons); fixed each at the root; measured each strategy separately; found
  the re-ranker hurting and blended it instead of dropping it blindly.
- **Result:** hybrid 0.84, hybrid+rerank 0.82 (at 2.4x lower re-rank latency), vector 0.86; decisions recorded in ADRs
  with numbers; a CI gate now protects these gains.
