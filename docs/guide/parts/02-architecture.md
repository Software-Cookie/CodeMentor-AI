## 2. Architecture

### 2.1 The big picture

CodeMentor AI has one backend (Spring Boot, Java 21), one database (PostgreSQL 16 with pgvector), one cache
(Redis), a React UI, and three interchangeable LLM providers behind a router. Every box below is a package in
`backend/src/main/java/dev/codementor`.

```mermaid
flowchart TB
  subgraph Client
    UI["React + Vite UI<br/>(Cloudflare Pages)"]
    MCPC["MCP client<br/>(Claude Code / Gemini CLI)"]
  end
  subgraph Backend["Spring Boot 3.5 backend (Java 21)"]
    SEC["security<br/>JWT + scopes, rate limiter"]
    ING["ingestion<br/>GitHub zip, Tika, chunkers"]
    RET["retrieval<br/>vector + BM25 + RRF + re-rank"]
    GEN["generation<br/>ChatClient + RAG advisor + SSE"]
    AG["agent<br/>tool loop + traces"]
    MCP["mcp<br/>Streamable HTTP /mcp"]
    GR["guardrails"]
    CACHE["cache<br/>semantic"]
    RT["llm<br/>ModelRouter"]
    EMB["embedding<br/>ONNX MiniLM"]
  end
  PG[("PostgreSQL 16<br/>pgvector + tsvector")]
  RD[("Redis")]
  LLM["Gemini / Groq / Ollama"]
  GH["GitHub API"]
  UI --> SEC --> GEN & ING & AG
  MCPC --> SEC --> MCP --> AG
  ING --> GH
  ING --> EMB --> PG
  GEN --> CACHE --> RD
  GEN --> RET --> PG
  AG --> RET
  GEN & AG --> GR
  GEN & AG & RET --> RT --> LLM
```

**Why this shape?** Everything that must be consistent (users, repos, jobs, files, chunks, vectors, keyword index,
conversations, agent traces) lives in one Postgres database, so there is one thing to back up and one transaction
model. Redis holds only disposable, shared state (semantic cache, rate-limit buckets). The LLM is an external,
unreliable dependency, so it sits behind a router with retries and fallback.

### 2.2 Ingestion flow

```mermaid
sequenceDiagram
  participant U as User
  participant API as RepoController
  participant W as IngestionWorker (virtual thread)
  participant GH as GitHub API
  participant C as Chunkers
  participant E as ONNX embedder
  participant DB as Postgres
  U->>API: POST /api/repos/github {url}
  API->>DB: insert repo + job (QUEUED)
  API-->>U: 202 {repoId, jobId}
  W->>GH: resolve ref -> commit SHA, download zipball
  W->>W: safe unzip (zip-slip, size limits, skip binaries/vendor)
  loop each file
    W->>DB: compare sha256(fingerprint + content)
    alt unchanged
      W->>W: skip
    else new or changed
      W->>C: AST (Java) / heading-aware (docs) / line windows
      W->>E: embed batch (compact label + code)
      W->>DB: one transaction: upsert file, replace chunks
    end
  end
  W->>DB: delete vanished files, bump index_version if changed, job SUCCEEDED
  U->>API: GET /api/repos/{id}/jobs/{jobId} (progress polling)
```

Key properties: the HTTP request returns immediately (202); the job state is durable in `ingestion_job`, so the UI
can poll and a restart can mark interrupted jobs as failed; re-running is cheap because unchanged files are skipped.

### 2.3 Query flow (chat)

```mermaid
flowchart TD
  Q[Question] --> G1{"Injection score >= 0.85?"}
  G1 -- yes --> R400[400 rejected]
  G1 -- no --> PII[Redact PII and secrets]
  PII --> C{"Semantic cache hit?<br/>cosine >= 0.95, same repo + index version"}
  C -- hit --> A1[Cached answer]
  C -- miss --> MEM[Memory advisor: summary + last 6 messages]
  MEM --> RAG[GroundedRagAdvisor]
  RAG --> V[Vector top-30 HNSW]
  RAG --> K[BM25 keyword top-30]
  V & K --> F[RRF k=60 + test-file prior]
  F --> RR[Cross-encoder blend -> top-8, max 2 per file]
  RR --> GC[Context guardrails + token budget]
  GC --> LLM[ModelRouter -> LLM, streamed over SSE]
  LLM --> OUT[Normalise + validate citations, redact secrets]
  OUT --> CW[Cache if grounded] --> ANS[Answer + sources + timings]
```

### 2.4 Agent loop

```mermaid
flowchart TD
  S[System rules + question] --> L{"step <= 8 and tokens < 60k?"}
  L -- no --> FIN[Ask for the final answer from gathered evidence]
  L -- yes --> M[ModelRouter call with tool definitions]
  M --> T{"tool calls?"}
  T -- yes --> X[Run tools: searchCode, readFile, grepSymbol,<br/>listDirectory, gitLog, explainStackTrace]
  X --> SAN[Sanitise output, record evidence, persist trace step]
  SAN --> CMP[Compact old tool outputs if history is too large] --> L
  T -- no --> ANS[Final answer]
  FIN --> ANS
  ANS --> VAL[Validate citations against tool evidence] --> OUT[Answer + full trace]
```

### 2.5 MCP integration

```mermaid
sequenceDiagram
  participant CC as Claude Code / Gemini CLI
  participant API as /api/auth/mcp-token
  participant MCP as /mcp (Streamable HTTP)
  participant T as McpCodeTools
  CC->>API: (once) Bearer api-token
  API-->>CC: 30-day token with scope "mcp"
  CC->>MCP: initialize (Bearer mcp-token)
  MCP-->>CC: serverInfo + Mcp-Session-Id
  CC->>MCP: tools/list
  MCP-->>CC: 7 tools
  CC->>MCP: tools/call searchCode {repo: "owner/name", query}
  MCP->>T: same CodeToolService as the agent (GitHub repos only)
  T-->>CC: plain-text results with path:line ranges
```

### 2.6 Data model

| Table | Purpose | Notable detail |
|---|---|---|
| `app_user` | accounts | BCrypt hash, role USER/ADMIN |
| `repo` | a GitHub repo or a document collection | `index_version` (cache key), `shared` (demo) |
| `ingestion_job` | durable job + progress | partial unique index: one active job per repo |
| `source_file` | raw file text + hash | sandbox for tools; trigram GIN index for grep |
| `chunk` | retrievable units | `embedding vector(384)` HNSW; generated `tsv` GIN |
| `conversation(_message)` | chat memory | rolling `summary` + `summarized_upto` |
| `agent_run`, `agent_step` | traces | tool, args, latency, tokens per step |

### 2.7 Repository layout

```text
CodeMenterAI/                      (project folder; the product is "CodeMentor AI")
  README.md  docker-compose.yml  render.yaml  build.gradle.kts  settings.gradle.kts  gradlew(.bat)
  .github/workflows/  ci.yml  eval.yml  deploy.yml
  backend/
    build.gradle.kts  Dockerfile
    src/main/java/dev/codementor/
      agent/ cache/ common/ config/ embedding/ eval/ generation/ guardrails/
      ingestion/ (chunk/, github/) llm/ mcp/ observability/ retrieval/ (rerank/) security/ (ratelimit/)
    src/main/resources/  application*.yml  logback-spring.xml  db/migration/V1..V5  scripts/token_bucket.lua
    src/test/java/...  (unit tests + Testcontainers/WireMock integration tests)
  frontend/  (React + Vite + TypeScript + Tailwind)
  eval/datasets/golden.json  eval/baseline.json
  docs/  architecture.md  adr/  LEARNING_LOG.md  eval/  guide/
  deploy/  README.md  observability/  oracle/
  scripts/build_guide_pdf.py
```
