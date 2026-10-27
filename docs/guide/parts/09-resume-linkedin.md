## 9. Resume bullets and LinkedIn post

### 9.1 Resume bullets (pick one per role/application)
1. Built **CodeMentor AI**, an agentic RAG platform in Java 21 / Spring Boot / Spring AI (pgvector, ONNX embeddings,
   MCP server) that answers codebase questions with validated file-and-line citations; raised retrieval recall@5
   from **0.60 to 0.84** on a 50-question golden set through failure analysis (BM25-style IDF on Postgres full-text,
   AST-aware chunking, ranking priors), enforced by a CI regression gate.
2. Designed a resilient multi-provider LLM layer (Gemini, Groq, Ollama behind one OpenAI-compatible router with
   jittered backoff, cooldown and fallback) and a semantic cache keyed by index version that served repeated questions
   in **0.33 s instead of 53 s**, running the whole stack on **$0** free tiers inside a 512 MB container.
3. Implemented a tool-using code-investigation agent (8-step/60k-token budgets, persisted traces) and exposed its
   tools over the **Model Context Protocol** for Claude Code and Gemini CLI, secured with scoped JWTs, a Redis-Lua
   token-bucket rate limiter and prompt-injection/PII guardrails; 86 automated tests (Testcontainers + WireMock).

### 9.2 LinkedIn post draft
I built CodeMentor AI: ask questions about any GitHub repo and get answers that cite the exact file and lines,
with every citation checked against the code the model actually saw.

What surprised me most was evaluation, not prompting. My first end-to-end run scored recall@5 = 0.60 on a 50-question
golden set. Looking at each failure showed four root causes:
- Postgres `ts_rank_cd` has no IDF, so "json" counted as much as "NumberLimits". I added BM25-style IDF on top of
  full-text search.
- Test files outranked the code they test.
- Long import headers used half of the embedding model's 256-token window.
- One giant class skeleton could fill the whole top 5.

After fixing those, hybrid retrieval reached 0.84. Then the off-the-shelf cross-encoder re-ranker made it *worse*
(0.75); blending its ranking with the first stage instead of replacing it brought it back to 0.82, at 2.4x lower
latency with a smaller window.

Stack: Java 21, Spring Boot 3.5, Spring AI 1.1 (ChatClient advisors, tool calling, MCP server), PostgreSQL +
pgvector (HNSW), ONNX Runtime embeddings in the JVM, Redis, React + Vite, GitHub Actions. Everything runs on free tiers,
with a model router that falls back from Gemini to Groq to a local model when rate-limited.

#RAG #Java #SpringAI #LLM #MCP #pgvector #SoftwareEngineering
