# CodeMentor AI - Architecture

CodeMentor AI is an agentic RAG platform: users connect a public GitHub repository or upload documents, then ask
questions and get grounded answers with `[path:Lstart-Lend]` citations, run an investigation agent, or use the same
tools from Claude Code / Gemini CLI over MCP.

## Components

```mermaid
flowchart LR
  subgraph Client
    UI["React + Vite UI<br/>(Cloudflare Pages)"]
    MCPC["MCP client<br/>(Claude Code / Gemini CLI)"]
  end
  subgraph Backend["Spring Boot 3.5 backend (Java 21)"]
    SEC["Security: JWT + scopes<br/>rate limiter"]
    ING["Ingestion<br/>GitHub zip / Tika<br/>AST + Markdown chunkers"]
    RET["Retrieval<br/>vector + BM25 + RRF<br/>priors + re-ranker"]
    GEN["Generation<br/>ChatClient + RAG advisor<br/>memory + SSE"]
    AG["Agent loop<br/>6 read-only tools"]
    MCP["MCP server<br/>Streamable HTTP /mcp"]
    GR["Guardrails<br/>PII, injection, citations"]
    CACHE["Semantic cache"]
    RT["ModelRouter<br/>retry + fallback"]
    EMB["ONNX embeddings<br/>MiniLM 384d"]
  end
  PG[("PostgreSQL 16<br/>+ pgvector + tsvector")]
  RD[("Redis<br/>cache + rate limits")]
  LLM["Gemini / Groq / Ollama<br/>(OpenAI-compatible)"]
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

## Ingestion flow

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

## Query flow (chat)

```mermaid
flowchart TD
  Q[Question] --> G1{"Injection score >= 0.85?"}
  G1 -- yes --> R400[400 rejected]
  G1 -- no --> PII[Redact PII and secrets]
  PII --> C{"Semantic cache hit?<br/>cosine >= 0.95, same repo + index version"}
  C -- hit --> A1[Cached answer, about 0.3 s]
  C -- miss --> MEM[Memory advisor: summary + last 6 messages]
  MEM --> RAG[GroundedRagAdvisor]
  RAG --> V[Vector top-30 HNSW]
  RAG --> K[BM25 keyword top-30]
  V & K --> F[RRF k=60, test-file prior]
  F --> RR[Cross-encoder blend, top-8, max 2 per file]
  RR --> GC[Context guardrails + token budget]
  GC --> LLM[ModelRouter -> LLM, streamed over SSE]
  LLM --> OUT[Normalise + validate citations, redact secrets]
  OUT --> CW[Cache if grounded] --> ANS[Answer + sources + timings]
```

## Agent loop

```mermaid
flowchart TD
  S[System rules + question] --> L{"step <= 8 and tokens < 60k?"}
  L -- no --> FIN[Ask for the final answer from gathered evidence]
  L -- yes --> M[ModelRouter call with tool definitions]
  M --> T{"tool calls?"}
  T -- yes --> X[Execute tools: searchCode, readFile, grepSymbol,<br/>listDirectory, gitLog, explainStackTrace]
  X --> SAN[Sanitise output, record evidence, persist trace step]
  SAN --> CMP[Compact old tool outputs if history too large] --> L
  T -- no --> ANS[Final answer]
  FIN --> ANS
  ANS --> VAL[Validate citations against tool evidence] --> OUT[Answer + full trace]
```

## MCP integration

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
  MCP-->>CC: listRepositories, searchCode, readFile, grepSymbol, listDirectory, gitLog, explainStackTrace
  CC->>MCP: tools/call searchCode {repo: "owner/name", query}
  MCP->>T: same CodeToolService as the agent (GitHub repos only)
  T-->>CC: plain-text results with path:line ranges
```

## Data model (Flyway V1-V5)

| Table | Purpose |
|---|---|
| `app_user` | email, BCrypt hash, role |
| `repo` | owner, source (GITHUB/UPLOAD), commit, status, `index_version`, counts, `shared` (demo) |
| `ingestion_job` | durable job state + progress; partial unique index = at most one active job per repo |
| `source_file` | raw file content + content hash (sandbox for agent/MCP tools); trigram index for grep |
| `chunk` | path, kind, symbol, lines, header, content, `search_text`, `embedding vector(384)` (HNSW), `tsv` (GIN) |
| `conversation`, `conversation_message` | windowed + summarised chat memory |
| `agent_run`, `agent_step` | agent traces |

## Package map (`backend/src/main/java/dev/codementor`)

| Package | Responsibility |
|---|---|
| `llm` | provider factory, `ModelRouter` (retry/backoff/fallback/cooldown), error classifier, health |
| `ingestion` (+`chunk`, `github`) | repos, jobs, GitHub client, zip extraction, Tika, chunkers, worker |
| `embedding` | ONNX embedding model config, batching + query LRU, vector math |
| `retrieval` (+`rerank`) | `ChunkStore` (HNSW + BM25 SQL), RRF, ranking priors, query rewriter, re-rankers, pipeline |
| `generation` (+`memory`) | grounded prompt, RAG advisor, context budget, chat service (SSE), JDBC summarising memory |
| `agent`, `mcp` | tool implementations, agent loop + traces, MCP tool registration |
| `cache` | semantic cache (Redis / in-memory) |
| `guardrails` | PII/secret redaction, injection detection, citation normaliser/validator, log masking |
| `security` (+`ratelimit`) | JWT, users, scopes/roles, token bucket (Lua), rate-limit filter |
| `eval` | golden dataset, IR metrics, LLM judge, runner, report, CI gate |
| `observability` | metrics facade, admin metrics endpoint |
