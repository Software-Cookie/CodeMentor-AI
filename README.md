<div align="center">

<img src=".github/assets/banner.svg" alt="CodeMentor AI: ask any codebase a question, get answers with verified citations" width="100%">

<br>

![Java 21](https://img.shields.io/badge/Java_21-1e1b4b?style=for-the-badge&logo=openjdk&logoColor=white)
![Spring AI 1.1](https://img.shields.io/badge/Spring_AI_1.1-1e1b4b?style=for-the-badge&logo=spring&logoColor=6DB33F)
![pgvector](https://img.shields.io/badge/pgvector-1e1b4b?style=for-the-badge&logo=postgresql&logoColor=4169E1)
![MCP server](https://img.shields.io/badge/MCP_server-1e1b4b?style=for-the-badge&logo=anthropic&logoColor=white)
![React](https://img.shields.io/badge/React-1e1b4b?style=for-the-badge&logo=react&logoColor=61DAFB)
![Recall@10 0.90](https://img.shields.io/badge/Recall@10_0.90-22d3ee?style=for-the-badge)

**[Results](#results-golden-set-50-questions-over-spring-petclinic-and-googlegson-pinned-commits) · [Features](#features) · [Quick start](#quick-start) · [MCP](#connect-an-mcp-client) · [Deploy](#deploy-for-0) · [Docs](#documentation)**

</div>

<br>

**Ask questions about any codebase and get grounded answers with verified `[file:Lstart-Lend]` citations.**
An agentic RAG platform in Java 21 / Spring Boot 3.5 / Spring AI 1.1 that indexes a public GitHub repository or
uploaded documents (PDF, DOCX, Markdown), answers with streamed, cited responses, runs a tool-using investigation
agent, and exposes the same tools as an **MCP server** for Claude Code, Claude Desktop and Gemini CLI.
Everything runs on free tiers ($0).

## Results (golden set: 50 questions over spring-petclinic and google/gson, pinned commits)

| Retrieval strategy | Recall@5 | Recall@10 | MRR | p50 latency |
|---|---:|---:|---:|---:|
| vector-only (pgvector HNSW) | 0.86 | 0.90 | 0.77 | 14 ms |
| keyword-only (BM25 on Postgres full-text) | 0.56 | 0.74 | 0.50 | 28 ms |
| hybrid (RRF k=60) | 0.84 | 0.88 | 0.72 | 26 ms |
| hybrid + cross-encoder re-rank (blended) | 0.82 | 0.90 | 0.67 | 1.1 s (CPU) |

| Generation (local qwen3-4b, LLM-as-judge, sample of 4) | Value |
|---|---:|
| Faithfulness / answer relevance (0-1) | 1.00 / 1.00 |
| Citation accuracy (valid / all citations) | 1.00 |
| Answer latency p50 / p95, uncached vs semantic-cache hit | 5.8 s / 46 s vs **57 ms / 221 ms** |

The generation sample is small because answers come from a 4B model on a laptop GPU; run it with Groq or Gemini
for larger samples (`LLM_PROFILE=groq ./gradlew eval -PevalArgs="--generation --sample=20"`).

Full report: [docs/eval/report.md](docs/eval/report.md). How the numbers moved from recall@5 0.60 to 0.84:
[ADR-003](docs/adr/ADR-003-hybrid-retrieval.md) and [ADR-004](docs/adr/ADR-004-reranker.md).

## Features
- **Ingestion:** GitHub zipball at a pinned commit, or uploads via Apache Tika; AST-aware Java chunking with
  JavaParser (one chunk per method + class skeletons), heading-aware Markdown chunking, line windows for everything
  else; async jobs on virtual threads with progress; idempotent re-indexing by content hash.
- **Retrieval:** local ONNX embeddings (all-MiniLM-L6-v2, 384 dims) in pgvector with HNSW; BM25-style keyword
  search over identifier-split `tsvector`; Reciprocal Rank Fusion; test-file prior and per-file diversity;
  cross-encoder or LLM re-ranker (configurable); optional multi-query rewriting.
- **Generation:** Spring AI `ChatClient` with a custom grounding advisor; numbered, citable context; token budget;
  "I don't know" without an LLM call when nothing relevant is found; SSE streaming; JDBC conversation memory
  (windowed + summarised); citation normalisation and validation.
- **Agent + MCP:** `searchCode`, `readFile`, `grepSymbol`, `listDirectory`, `gitLog`, `explainStackTrace`;
  8-step / 60k-token budgets; persisted trace; the same tools over MCP (Streamable HTTP, scoped tokens).
- **Production:** model router (Gemini -> Groq -> Ollama) with jittered backoff, cooldown and fallback; Redis
  semantic cache keyed by index version; prompt-injection and PII guardrails; JWT auth with roles and scopes;
  Redis Lua token-bucket rate limiting + daily caps; Micrometer/Prometheus metrics and a Grafana dashboard.
- **Evaluation:** `./gradlew eval` computes recall@5/@10, MRR, LLM-as-judge faithfulness and relevance, citation
  accuracy, cached vs uncached latency; CI fails if recall@5 drops more than 5 points.
- **UI:** React + Vite + TypeScript + Tailwind: repository manager, streaming chat with a citations panel, agent
  trace viewer, evaluation dashboard.

## Quick start

**You need:** JDK 21, Docker, Node.js 20+, and either [Ollama](https://ollama.com) (fully local) or a free Gemini or
Groq API key.

```bash
git clone https://github.com/Software-Cookie/CodeMentor-AI.git
cd CodeMentor-AI
```

Then start the databases, the API and the UI (Windows PowerShell shown):

```powershell
docker compose up -d                                   # Postgres+pgvector :5433, Redis :6380
ollama pull qwen3:4b-instruct                          # or set GEMINI_API_KEY / GROQ_API_KEY
$env:JWT_SECRET="local-dev-secret-change-me-0123456789abcdef"
.\gradlew.bat :backend:bootRun --args="--spring.profiles.active=ollama"   # API on http://localhost:8088
cd frontend; npm ci; npm run dev                       # UI on http://localhost:5173
```
macOS/Linux: `./gradlew` and `export JWT_SECRET=...`. Profiles: `ollama`, `gemini`, `groq` (fallback order), `prod`.

```powershell
.\gradlew.bat :backend:check                           # 86 tests: unit + Testcontainers + WireMock (no real LLM calls)
.\gradlew.bat eval -PevalArgs="--generation --sample=10"
cd frontend; npm test; npm run build
```

## Connect an MCP client
```bash
# get a 30-day MCP-only token (requires a normal API token)
curl -X POST http://localhost:8088/api/auth/mcp-token -H "Authorization: Bearer <api-token>"
claude mcp add --transport http codementor http://localhost:8088/mcp --header "Authorization: Bearer <mcp-token>"
```
Gemini CLI and Claude Desktop instructions: [deploy/README.md](deploy/README.md#connecting-an-mcp-client-to-the-deployed-server).

## Deploy for $0
Render (Docker, 512 MB) + Neon/Supabase (pgvector) + Upstash (Redis) + Cloudflare Pages, or one Oracle Always Free
VM with Docker Compose and Caddy. Step-by-step: [deploy/README.md](deploy/README.md).

## Documentation
| Document | Contents |
|---|---|
| [docs/architecture.md](docs/architecture.md) | components, ingestion/query/agent/MCP flows, data model |
| [docs/adr/](docs/adr/) | 10 architecture decision records with evaluation evidence |
| [docs/LEARNING_LOG.md](docs/LEARNING_LOG.md) | per-phase concepts, pitfalls and self-check questions |
| [docs/eval/report.md](docs/eval/report.md) | latest evaluation report |
| [docs/guide/CodeMentor_Build_Guide.pdf](docs/guide/CodeMentor_Build_Guide.pdf) | master build guide (also as Markdown) |

## API overview
| Method | Path | Purpose |
|---|---|---|
| POST | `/api/auth/register`, `/api/auth/login` | get an API token |
| POST | `/api/auth/mcp-token` | 30-day token valid only for `/mcp` |
| POST | `/api/repos/github`, `/api/repos/upload` | start ingestion (202) |
| GET | `/api/repos`, `/api/repos/{id}/jobs/{jobId}` | repositories, job progress |
| GET | `/api/repos/{id}/file?path&start&end` | code snippet for citations |
| POST | `/api/search` | raw retrieval (choose strategy) |
| POST | `/api/chat`, `/api/chat/stream` | grounded answer (JSON or SSE) |
| POST | `/api/agent/run`; GET `/api/agent/runs/{id}` | agent run and trace |
| GET | `/api/eval/report`, `/api/admin/metrics` | eval dashboard data, admin metrics |
| POST | `/mcp` | MCP Streamable HTTP endpoint |
| GET | `/actuator/health`, `/actuator/prometheus` | health, metrics |

## Tech stack
Java 21, Spring Boot 3.5.16, Spring AI 1.1.8, Spring Security (OAuth2 resource server, JWT), JDBC + Flyway,
PostgreSQL 16 + pgvector, Redis, JavaParser, Apache Tika, ONNX Runtime, Micrometer + OpenTelemetry, JUnit 5,
Testcontainers, WireMock, React 19, Vite 7, TypeScript 5.9, Tailwind 4, Docker, GitHub Actions.


<div align="center">
<br>
<img src=".github/assets/footer.svg" width="100%" alt="">
<sub>Built by <a href="https://github.com/Software-Cookie">Sivaprasad Pearlapaati</a> · <a href="https://sivaprasad.live">sivaprasad.live</a></sub>
</div>
