# CodeMentor AI - Master Build Guide

## 1. Executive summary

**What it is.** CodeMentor AI lets a developer connect a public GitHub repository (or upload PDF/DOCX/Markdown
documents) and then (1) ask questions and get streamed answers with verified `[path:Lstart-Lend]` citations,
(2) run an investigation agent that searches, opens files, follows symbols and reads git history, and (3) use the
same tools from Claude Code, Claude Desktop or Gemini CLI through an MCP server.

**How it is built.** Java 21, Spring Boot 3.5, Spring AI 1.1 (ChatClient advisors, tool calling, MCP server), PostgreSQL 16
with pgvector (HNSW) and full-text search, Redis, ONNX Runtime embeddings inside the JVM, React + Vite UI, Docker,
GitHub Actions. LLMs: Gemini Flash and Groq free tiers plus local Ollama, behind a router with retry and fallback.
Total running cost: **$0**.

**Live demo.** Not hosted from this workstation. The project ships everything needed to publish one in about
30 minutes on free tiers (`render.yaml`, Cloudflare Pages workflow, `deploy/README.md`, section 7). Demo mode
pre-indexes spring-petclinic so visitors can ask questions immediately.

### Headline results (measured, reproducible with `./gradlew eval`)

| Metric | Value |
|---|---|
| Golden set | 50 questions, spring-petclinic + google/gson at pinned commits (393 files, 4,785 chunks) |
| Recall@5 / @10 / MRR, hybrid (vector + BM25, RRF) | **0.84 / 0.88 / 0.72** |
| Recall@5 / @10, hybrid + cross-encoder (blended) | **0.82 / 0.90** (target >= 0.80 met) |
| Recall@5, vector-only / keyword-only | 0.86 / 0.56 |
| First end-to-end run, before failure analysis | recall@5 0.60 |
| Retrieval latency p50 (hybrid / with CPU re-ranker) | 26 ms / 1.1 s |
| Semantic cache hit vs uncached answer (local 4B model) | 0.33 s vs 53 s |
| Ingestion throughput (local ONNX, laptop CPU) | ~18 chunks/s (fp32), 2-6 chunks/s inside the 512 MB container (batch 2, C1 JIT) |
| Production container under a hard 512 MB limit | 354 MB peak during a full ingestion (after fixing two OOM kills) |
| Automated tests | 86 backend (unit + Testcontainers + WireMock) + 5 frontend; JaCoCo >= 75% on core packages |

**Generation** (local qwen3-4b on a GTX 1650, judged by the same model with a fixed rubric, sample of 4, so
treat these as a smoke test): faithfulness 1.00, relevance 1.00, citation accuracy 1.00, refusal rate 0.25,
semantic-cache hits p50 **57 ms** vs uncached p50 5.8 s / p95 46 s.

### What makes it interview-worthy
1. **Evidence-driven retrieval engineering:** a failure analysis took recall@5 from 0.60 to 0.84 (BM25 IDF on Postgres,
   embedding window budget, test-file prior, diversity), and the re-ranker that *hurt* was blended rather than trusted.
2. **Production thinking on a $0 budget:** provider fallback, semantic cache with index-version invalidation, Redis
   Lua rate limiting, guardrails, scoped JWTs, metrics, and a container proven to fit 512 MB.
3. **Agentic and interoperable:** a bounded, traced tool loop, and an MCP server reusing the same tools.

### How to read this guide
Section 2 shows the architecture; section 3 is the phase-by-phase build log (rebuild it yourself from it);
section 4 explains every concept; sections 5-6 justify decisions with numbers; section 7 runs and deploys it;
sections 8-9 prepare you for interviews and your resume; section 10 is a glossary.
