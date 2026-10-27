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

## 3. Step-by-step build log (how it was built, and how you rebuild it yourself)

Each phase lists the **goal**, the **files**, the **key code**, **how it works**, **how to run/test it**, and the
**pitfalls** met during the real build. Follow the phases in order to rebuild the project from an empty folder.

### Prerequisites (Windows, all free)

| Tool | Version used | Check |
|---|---|---|
| JDK | 21 (Temurin or Oracle) | `java -version` |
| Node.js | 20+ (22 used) | `node -v` |
| Docker Desktop | any recent | `docker version` |
| Git | any | `git --version` |
| Ollama (optional, local LLM) | any | `ollama list` |

PowerShell equivalents are given where shell syntax differs. Gradle is not installed globally: the Gradle Wrapper
(`gradlew` / `gradlew.bat`) downloads the right version (8.14.3) on first use.

---

### Phase 0 - Project skeleton, local stack, provider profiles, ModelRouter

**Goal.** A compiling Spring Boot app, a local Postgres+pgvector and Redis, three switchable LLM providers with
automatic fallback, and a health endpoint.

**Files.** `settings.gradle.kts`, `build.gradle.kts` (root `eval` task), `backend/build.gradle.kts`,
`docker-compose.yml`, `application.yml` + `application-{gemini,groq,ollama,prod,eval}.yml`,
`config/AppProperties.java`, `llm/LlmProviderFactory.java`, `llm/ModelRouter.java`, `llm/LlmErrorClassifier.java`,
`llm/LlmHealthIndicator.java`.

**Steps to reproduce.**
1. Create the Gradle files. The backend imports the Spring AI BOM and uses the *non-starter* OpenAI module, so no
   auto-configuration demands an API key at startup:
   ```kotlin
   dependencyManagement { imports { mavenBom("org.springframework.ai:spring-ai-bom:1.1.8") } }
   implementation("org.springframework.ai:spring-ai-openai")        // client only, we build models ourselves
   implementation("org.springframework.ai:spring-ai-transformers")  // ONNX embeddings
   implementation("org.springframework.ai:spring-ai-starter-mcp-server-webmvc")
   ```
2. Start the stack: `docker compose up -d` (Postgres on host port 5433, Redis on 6380).
3. Configure providers. All three speak the OpenAI protocol, so only the base URL, path, key and model differ:
   ```yaml
   app.llm.providers:
     gemini: { base-url: https://generativelanguage.googleapis.com/v1beta/openai, completions-path: /chat/completions, api-key: ${GEMINI_API_KEY:}, model: gemini-2.5-flash }
     groq:   { base-url: https://api.groq.com/openai, completions-path: /v1/chat/completions, api-key: ${GROQ_API_KEY:}, model: llama-3.3-70b-versatile }
     ollama: { base-url: http://localhost:11434, completions-path: /v1/chat/completions, model: qwen3:4b-instruct, requires-key: false }
   ```
   A profile only changes the order: `application-gemini.yml` sets `app.llm.order: [gemini, groq, ollama]`.

**Key code - the router loop** (`ModelRouter.call`, simplified):
```java
for (int i = 0; i < chain.size(); i++) {
    LlmProvider provider = chain.get(i);
    for (int attempt = 0; ; attempt++) {
        try {
            ChatResponse response = provider.chatModel().call(prompt);
            recordUsage(provider, usageOf(response));          // tokens + cost metrics
            return tag(response, provider.name());              // metadata "provider"
        } catch (RuntimeException e) {
            Kind kind = LlmErrorClassifier.classify(e);         // RETRYABLE (429/5xx/IO) or FALLBACK (4xx)
            if (kind == RETRYABLE && attempt < config.maxRetries()) { sleep(backoff(attempt)); continue; }
            if (kind == RETRYABLE) cooldownUntil.put(provider.name(), now.plus(config.cooldown()));
            break;                                              // next provider
        }
    }
}
throw new LlmUnavailableException("All LLM providers failed", last);   // -> HTTP 503
```
`backoff(attempt)` = random between `exp/2` and `exp`, with `exp = min(4 s, 500 ms * 2^attempt)`.

**How it works.** `ModelRouter implements ChatModel`, so Spring AI's `ChatClient`, advisors and tool calling run on
top of it unchanged. Streaming uses the same policy but can only fall back before the first token.

**Run/test.** `.\gradlew.bat :backend:test --tests "*ModelRouterTest"`: two WireMock servers impersonate providers;
tests cover 429 -> 2 retries -> fallback, 401 -> immediate fallback, all-fail -> exception, streaming fallback,
cooldown ordering, token/cost metrics.

**Pitfalls.** (1) Spring AI 2.x requires Spring Boot 4, so 1.1.8 is the newest valid choice for Boot 3. (2) Spring
AI formats errors as `"429 TOO_MANY_REQUESTS - body"`; the classifier parses that as well as exception types.
(3) Other local projects used ports 8080/5432/6379, so CodeMentor defaults to 8088/5433/6380.

---

### Phase 1 - Ingestion pipeline and chunkers

**Goal.** Turn a GitHub URL or uploaded documents into well-formed chunks, asynchronously, idempotently.

**Files.** `ingestion/github/GitHubClient.java`, `ingestion/github/ZipExtractor.java`,
`ingestion/DocumentTextExtractor.java`, `ingestion/chunk/*` (JavaAstChunker, MarkdownChunker, LineWindowChunker,
ChunkingService, Languages, TokenEstimator, SourceLines), `ingestion/IngestionWorker.java`,
`ingestion/IngestionService.java`, `ingestion/RepoController.java`, `ingestion/StartupTasks.java`,
`db/migration/V1__users_repos_jobs.sql`.

**How it works.**
1. `POST /api/repos/github` validates the URL with a strict regex, creates `repo` + `ingestion_job` rows and returns
   **202** immediately. A partial unique index guarantees one active job per repository.
2. `IngestionWorker` runs on a **virtual thread** (a semaphore bounds concurrency). It resolves the ref to a commit
   SHA (reproducible snapshots), downloads the zipball with a hard byte limit and extracts it **in memory**:
   unsafe names (`..`, absolute paths) are rejected, sizes are enforced while reading (zip bombs), binaries,
   minified files and vendor/build directories are skipped.
3. Each file is hashed: `sha256(indexFingerprint + content)`. Same hash -> skip. Otherwise chunk -> embed -> replace
   the file's rows in **one transaction**. Files missing from the new snapshot are deleted. `index_version` is bumped
   only if something changed.
4. Uploads (PDF/DOCX via Tika, MD/TXT directly) must match their declared type; they become `docs/<name>` files.

**Key code - AST chunking** (`JavaAstChunker`, simplified):
```java
for (BodyDeclaration<?> member : type.getMembers()) {
    if (member instanceof CallableDeclaration<?> callable) {
        int begin = beginLine(member);                 // includes Javadoc; annotations are in the node range
        int end   = member.getEnd().get().line;
        String symbol = typeName + "#" + callableSignature(callable);   // e.g. OwnerController#processFindForm(int,Owner,...)
        if (tokens(lines, begin, end) <= maxTokens) emit(METHOD, symbol, begin, end);
        else for (int[] w : LineWindowChunker.windows(lines, begin - 1, end, maxTokens, overlap))
                 emit(METHOD, symbol + " [part i/n]", w[0], w[1]);   // overlapping parts
    }
}
// plus one TYPE skeleton per class: declaration + fields + signatures, bodies and member comments elided,
// every kept line prefixed with its real number ("19|     public List<Owner> find(...)")
```
Every chunk gets a header: `// File`, `// Package`, `// Imports` (first 12), `// In: @Controller class OwnerController`.

**Markdown/doc chunking** (`MarkdownChunker`): split at headings (ignoring `#` inside code fences) with breadcrumbs
("Guide > Install > Docker"); split oversized sections into paragraphs, then line windows; greedily pack units to
~600 tokens (min 400, max 800), cutting at `#`/`##` boundaries; add ~12% overlap from the previous chunk.

**Run/test.** `JavaAstChunkerTest` (exact line ranges, Javadoc, nested types, records, large-method split with
overlap, parse-failure fallback), `MarkdownChunkerTest`, `LineWindowChunkerTest`, `IngestionIT` (full GitHub flow
against WireMock + real Postgres: skip node_modules/PNG, re-index skips 4/4 files, a changed + a deleted file).

**Pitfalls.** The skeleton must keep real line numbers although bodies are removed, hence the `NN|` prefixes. A
"check then insert" for active jobs races, so the database enforces it.

---

### Phase 2 - Local embeddings and pgvector

**Goal.** Embed chunks locally (free, private, no network at query time) and search them with an ANN index.

**Files.** `embedding/EmbeddingConfig.java`, `embedding/EmbeddingService.java`, `embedding/VectorMath.java`,
`retrieval/ChunkStore.java`, `db/migration/V2__chunks_vector_index.sql`.

**Key code.**
```sql
CREATE TABLE chunk (..., embedding vector(384) NOT NULL);
CREATE INDEX idx_chunk_embedding_hnsw ON chunk USING hnsw (embedding vector_cosine_ops) WITH (m = 16, ef_construction = 64);
```
```java
// inside a transaction so SET LOCAL applies to this query only
jdbc.execute("SET LOCAL hnsw.ef_search = " + efSearch);              // 100: recall vs latency knob
jdbc.execute("SET LOCAL hnsw.iterative_scan = relaxed_order");       // keep searching when filters remove rows
SELECT ..., 1 - (embedding <=> CAST(? AS vector)) AS score FROM chunk
 WHERE repo_id = ? [AND language = ?] [AND path LIKE ? ESCAPE '\']
 ORDER BY embedding <=> CAST(? AS vector) LIMIT ?
```
**How it works.** `TransformersEmbeddingModel` runs all-MiniLM-L6-v2 with ONNX Runtime inside the JVM (mean pooling,
384 dims). Documents are embedded in batches of 32; query embeddings sit in a 512-entry LRU (the cache and the
retriever embed the same question). The text embedded is a **compact label + code** (`// symbol | path`) because
MiniLM reads only 256 word pieces.

**Pitfalls.** Embedding the full header (with imports) wasted half the 256-token window, which was the main cause of
the low first recall (0.53). Changing models invalidates vectors, so the model identity is part of the file hash.

---

### Phase 3 - Keyword search, fusion, multi-query, re-ranking, golden set

**Goal.** Combine semantic and exact matching, then improve precision at the top.

**Files.** `retrieval/IdentifierTokenizer.java`, `retrieval/ChunkStore.java` (BM25 SQL),
`retrieval/ReciprocalRankFusion.java`, `retrieval/RankingPolicy.java`, `retrieval/QueryRewriter.java`,
`retrieval/rerank/*`, `retrieval/RetrievalPipeline.java`, `V3__keyword_search.sql`, `eval/datasets/golden.json`.

**Key code - BM25 on Postgres.**
```java
// idf from document frequency (cheap COUNT through the GIN index, cached per repository state)
idf = Math.log(1 + (N - df + 0.5) / (df + 0.5));
// SQL: sum of idf for matched terms, BM25 length normalisation with k1 = 1.2, b = 0.75
SELECT ..., (0 + CASE WHEN tsv @@ to_tsquery('english', ?) THEN ? ELSE 0 END + ...)
          * 2.2 / (1 + 1.2 * (1 - 0.75 + 0.75 * length(tsv) / ?)) + 0.01 * ts_rank_cd(tsv, q, 1) AS score
  FROM chunk, to_tsquery('english', ?) q WHERE repo_id = ? AND tsv @@ q ORDER BY score DESC LIMIT ?
```
**Key code - RRF** (`ReciprocalRankFusion.fuse`):
```java
for (List<RetrievedChunk> ranking : rankings)
    for (int i = 0; i < ranking.size(); i++)
        scores.merge(ranking.get(i).id(), 1.0 / (k + i + 1), Double::sum);   // k = 60
// sort by score desc, ties by id (deterministic)
```
**Pipeline.** For each query (the original, plus optional LLM rewrites): vector top-30 and BM25 top-30, then RRF,
then the test-file prior (x0.5 unless the question mentions tests), then a diverse pool (max 3 per file) for the
cross-encoder; its order is blended with the first-stage order by RRF; the final top-8 has at most 2 chunks per file.

**Run/test.** `RetrievalUnitTest` (RRF math by hand, identifier splitting, safe tsquery, filters, IR metrics),
`RankingPolicyTest`, `IngestionIT` (hybrid, keyword with split identifiers, language and path filters).

**Pitfalls (measured).** First hybrid+rerank recall@5 was 0.60. A failure analysis showed common terms dominating
(no IDF), tests outranking implementations, long headers in embeddings, and 32-part skeletons. The fixes gave
hybrid 0.84. The cross-encoder used alone dropped it to 0.75; blending + a 256-token window gave 0.82 at 1.1 s.

---

### Phase 4 - Grounded RAG chat with streaming and memory

**Goal.** Answers that use only retrieved code, cite exact lines, refuse when unsure, stream token by token, and
remember the conversation.

**Files.** `generation/GroundedRagAdvisor.java`, `GroundedPrompt.java`, `ContextBudget.java`, `ChatService.java`,
`ChatController.java`, `ThinkTagFilter.java`, `memory/SummarizingChatMemory.java`, `memory/ConversationRepository.java`,
`guardrails/CitationNormalizer.java`, `guardrails/CitationValidator.java`, `V4__conversations.sql`.

**Key code - the advisor** (`GroundedRagAdvisor`, simplified):
```java
public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
    RagContext ctx = (RagContext) request.context().get(CONTEXT_KEY);
    RetrievalResult result = retrieval.retrieve(ctx.repoId(), ctx.question(), ctx.filters());
    List<RetrievedChunk> safe = ContextBudget.fit(guardrails.sanitizeContext(result.chunks()), maxContextTokens);
    ctx.complete(result, safe);
    if (safe.isEmpty()) return idontKnow(request);              // no evidence -> no LLM call
    Prompt prompt = request.prompt()
        .augmentSystemMessage(sm -> sm.mutate().text(GroundedPrompt.system(repo) + summaryIfAny).build())
        .augmentUserMessage(um -> um.mutate().text(GroundedPrompt.user(ctx.question(), safe)).build());
    return chain.nextCall(request.mutate().prompt(prompt).build());
}
```
The user message looks like:
```text
<context>
<source n="1" cite="[src/main/java/.../OwnerController.java:L94-L130]" symbol="OwnerController#processFindForm(...)">
94| 	@GetMapping("/owners")
95| 	public String processFindForm(@RequestParam(defaultValue = "1") int page, Owner owner, ...
...
</source>
</context>
Question: How are owners searched by last name?
```
**Order of advisors.** The stock `MessageChatMemoryAdvisor` runs first (stores the raw question, loads summary +
last 6 messages), then the RAG advisor augments the prompt, so memory never stores the large context.

**Streaming.** `POST /api/chat/stream` returns an `SseEmitter`: `meta` (conversation id + sources), many `token`
events, then `done` (the validated answer). The browser reads it with `fetch` + a stream reader.

**Pitfalls.** (1) Ollama rejected a 4,161-token prompt (4,096-token window), hence `ContextBudget`. (2) qwen3-4b
cited `[source id="4"]`, hence `cite=` attributes and `CitationNormalizer`. (3) Spring Security blocked the async
dispatch that completes an SSE response; `dispatcherTypeMatchers(ASYNC, ERROR).permitAll()` fixed it.

---

### Phase 5 - Agent tools, loop, traces, MCP server

**Files.** `agent/CodeToolService.java`, `AgentTools.java`, `AgentService.java`, `AgentRunRepository.java`,
`AgentController.java`, `PlainTextResultConverter.java`, `mcp/McpCodeTools.java`, `mcp/McpConfig.java`,
`V5__agent_traces.sql`.

**Key code - user-controlled tool execution** (`AgentService`, simplified):
```java
ToolCallingChatOptions options = ToolCallingChatOptions.builder()
        .toolCallbacks(callbacks).internalToolExecutionEnabled(false).build();   // WE run the loop
for (int step = 1; step <= 8; step++) {
    if (tokens >= maxTokens) { status = "BUDGET_EXHAUSTED"; break; }
    compactHistory(messages, maxContextChars);
    ChatResponse response = router.call(new Prompt(messages, options));
    AssistantMessage out = response.getResult().getOutput();
    if (!out.hasToolCalls()) { answer = out.getText(); break; }
    messages.add(out);
    List<ToolResponse> results = new ArrayList<>();
    for (ToolCall call : out.getToolCalls()) {
        String result = guardrails.sanitizeToolOutput(byName.get(call.name()).call(call.arguments()));
        results.add(new ToolResponse(call.id(), call.name(), result));
        runs.addStep(runId, new Step(step, "TOOL", call.name(), call.arguments(), preview(result), latency, ...));
    }
    messages.add(ToolResponseMessage.builder().responses(results).build());
}
```
**MCP.** `McpConfig` registers `MethodToolCallbackProvider.builder().toolObjects(mcpCodeTools)`; Spring AI's MCP
server publishes it at `/mcp` (`spring.ai.mcp.server.protocol=STREAMABLE`).

**Run/test.** `AgentIT`: WireMock scripts the LLM (searchCode -> readFile -> gitLog -> answer); the test checks the
trace, token totals, plain-text tool results, citation validation, the 8-step limit, tool errors returned to the
model, and the MCP endpoint (initialize, tools/list, tools/call, scope rejection).

**Pitfall.** Spring AI JSON-encodes `String` tool results by default; `PlainTextResultConverter` returns them
verbatim (fewer tokens, easier for models).

---

### Phase 6 - Evaluation harness and CI gate

**Files.** `eval/*` (GoldenDataset, RetrievalMetrics, LlmJudge, EvalRunner, EvalReportWriter, EvalMain,
EvalController), `eval/datasets/golden.json` (+ `build_golden.py`), `eval/baseline.json`, `.github/workflows/eval.yml`.

**How it works.** `./gradlew eval` starts the app without a web server (`eval` profile + `LLM_PROFILE`), ingests both
repositories at pinned commits (idempotent), then for every strategy computes recall@5/@10, MRR and latency
percentiles. With `--generation` it answers a sample with the real prompt, judges faithfulness/relevance with a fixed
rubric, measures citation accuracy, and asks each question twice through `ChatService` to measure uncached vs cached
latency. It writes `docs/eval/report.md` and `results.json`, and fails (exit 1) if hybrid+rerank recall@5 drops more
than 5 points versus the per-example baseline.

```powershell
docker compose up -d
.\gradlew.bat eval                                                     # retrieval only
.\gradlew.bat eval -PevalArgs="--generation --sample=10"               # + LLM judge + latency
.\gradlew.bat eval -PevalArgs="--update-baseline"                      # accept new numbers
.\gradlew.bat eval -PevalArgs="--skip-gate --app.retrieval.cross-encoder.max-length=256"   # ad-hoc experiment
```

---

### Phase 7 - Cache, guardrails, auth, rate limiting, metrics

**Files.** `cache/*`, `guardrails/*`, `security/*`, `security/ratelimit/*`, `resources/scripts/token_bucket.lua`,
`observability/AppMetrics.java`, `observability/AdminController.java`, `logback-spring.xml`.

**Key code - token bucket in Redis (Lua, atomic):**
```lua
local t = redis.call('TIME'); local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
local state = redis.call('HMGET', KEYS[1], 'tokens', 'ts')
local tokens = tonumber(state[1]) or capacity; local ts = tonumber(state[2]) or now
tokens = math.min(capacity, tokens + math.max(0, now - ts) * refill_per_ms)
if tokens >= 1 then tokens = tokens - 1; allowed = 1 else retry_after = math.ceil((1 - tokens) / refill_per_ms) end
redis.call('HSET', KEYS[1], 'tokens', tostring(tokens), 'ts', tostring(now))
redis.call('PEXPIRE', KEYS[1], math.ceil(capacity / refill_per_ms) + 60000)
```
**Run/test.** `RateLimitTest` (bucket math with a fake clock), `RedisBackedIT` (Lua script, daily quota, Redis
semantic cache, fail-open against a dead Redis), `GuardrailsTest`, `AuthIT` (forged `alg=none` and tampered tokens
rejected, scopes, roles), `ChatIT` (cache only after a grounded answer; a paraphrase hits without an LLM call).

---

### Phase 8 - React UI

**Files.** `frontend/src/App.tsx`, `components/{Login,RepoManager,Chat,CodePanel,AgentView,EvalDashboard,Markdown,ui}.tsx`,
`lib/{api,sse,citations,types}.ts`, `lib/lib.test.ts`.

```powershell
cd frontend; npm ci; npm test; npm run dev       # http://localhost:5173 (VITE_API_URL defaults to http://localhost:8088)
```
**How it works.** Streaming uses `fetch` + `ReadableStream` because `EventSource` cannot POST or send an
Authorization header. Answers are rendered with react-markdown; citations become `cite:` links that open the code
panel (`GET /api/repos/{id}/file?path&start&end`) with the cited lines highlighted.

---

### Phase 9 - Observability, Docker, deployment

**Files.** `backend/Dockerfile`, `.dockerignore`, `deploy/observability/*` (Prometheus, Grafana provisioning and
dashboard), `render.yaml`, `deploy/oracle/*`, `.github/workflows/{ci,deploy}.yml`, `deploy/README.md`.

```powershell
docker build -f backend/Dockerfile -t codementor-ai-backend .
docker compose --profile observability up -d     # Prometheus :9091, Grafana :3001 (dashboard "CodeMentor AI")
```
The image is multi-stage (Gradle build -> Spring Boot layers on a JRE), runs as a non-root user, bakes int8 ONNX
models in, and uses `-Xmx300m -XX:+UseSerialGC -XX:MaxMetaspaceSize=128m` for a 512 MB instance.

---

### Phase 10 - Documentation and this guide
`docs/architecture.md`, ten ADRs in `docs/adr/`, `docs/LEARNING_LOG.md`, `docs/eval/report.md`, and this guide
(`docs/guide/parts/*.md` -> `scripts/build_guide_pdf.py` -> `docs/guide/CodeMentor_Build_Guide.pdf`, with Mermaid
diagrams rendered in headless Chrome).

## 4. Concept deep dives

Each concept: the intuition, the math or mechanism, how CodeMentor AI uses it, and what an interviewer will probe.

### 4.1 Embeddings
An embedding model maps text to a fixed-length vector so that texts with similar meaning are close together.
all-MiniLM-L6-v2 is a 6-layer, 22M-parameter transformer distilled for sentence similarity: tokens -> contextual
token vectors -> **mean pooling** -> one 384-dimensional vector. It reads at most 256 word pieces; anything longer is
truncated, which is why chunk sizes and the compact embedding label matter (ADR-002).

*In this project:* ONNX export run by ONNX Runtime inside the JVM (no Python, no network, $0). Documents are
embedded in batches at ingestion; queries are embedded at request time (about 10-20 ms on a laptop CPU) and cached.

*Interview probes:* bi-encoder (query and document encoded separately, so documents are pre-computable) vs
cross-encoder; why domain matters (MiniLM was trained mostly on natural language, not code); dimensionality vs
memory (384 floats = 1.5 KB per chunk; int8 quantisation shrinks the model 4x).

### 4.2 Cosine similarity
`cos(a, b) = (a . b) / (|a| |b|)`, in [-1, 1]: the angle between vectors, independent of length. pgvector's `<=>`
operator returns **cosine distance** = 1 - cosine similarity. For L2-normalised vectors cosine, dot product and
Euclidean distance give the same ranking (`|a-b|^2 = 2 - 2 cos`). `VectorMath.cosine` implements it from scratch
for the semantic cache.

### 4.3 Approximate nearest neighbour search: HNSW vs IVFFlat
Exact k-NN is O(N x d) per query. ANN indexes trade a little recall for orders-of-magnitude speed.

- **HNSW** (Hierarchical Navigable Small World): a multi-layer proximity graph. Upper layers are sparse "express
  lanes", layer 0 contains every vector. A search greedily walks from an entry point towards the query, keeping a
  candidate list of size `ef_search`. Build parameters: `m` (links per node; more = better recall, more memory) and
  `ef_construction` (candidates while inserting; more = better graph, slower build). Query knob: `ef_search`.
  No training step; inserts are incremental; memory-hungry.
- **IVFFlat**: k-means clusters the vectors into `lists`; a query scans the `probes` nearest clusters. Needs data to
  train the centroids (build after loading), cheaper to build, but usually lower recall at the same latency.
- **Filters:** a `WHERE repo_id = ?` is applied after the ANN search; if most neighbours belong to other repos the
  result is under-filled. pgvector 0.8's `hnsw.iterative_scan` keeps searching until enough rows pass the filter.

*In this project:* HNSW `m=16, ef_construction=64`, `ef_search=100`, `iterative_scan=relaxed_order`; vector top-30
p50 is about 14 ms on the golden set.

### 4.4 Keyword search: full-text, BM25 and why IDF matters
Postgres full-text search turns text into a `tsvector` (normalised lexemes, stemmed with the english dictionary) and
queries into a `tsquery`; a GIN inverted index finds matching rows. Its built-in ranking `ts_rank_cd` (cover
density) rewards terms appearing close together but has **no inverse document frequency**: a term in every chunk
counts as much as a rare one.

**BM25** scores a document d for query q as
`sum over t in q of IDF(t) * tf(t,d) * (k1 + 1) / (tf(t,d) + k1 * (1 - b + b * |d| / avgdl))`, with
`IDF(t) = ln(1 + (N - df(t) + 0.5) / (df(t) + 0.5))`. `k1` (about 1.2) saturates repeated terms; `b` (0.75)
normalises by length so long documents do not win just by containing more words.

*In this project:* BM25 with term frequency clipped to 1 (chunks are method-sized), `df` from GIN-index counts
cached per repository state, and a tiny `ts_rank_cd` tie-breaker. **Identifier splitting** makes code searchable:
`validateJwtToken` is indexed as itself and as `validate jwt token`. Adding IDF raised keyword recall@5 from 0.33 to 0.56.

### 4.5 Hybrid search and Reciprocal Rank Fusion
Dense retrieval finds paraphrases ("search owners by surname" -> `findByLastNameStartingWith`); sparse retrieval
finds exact rare tokens (`NumberLimits`, error messages, config keys). Hybrid runs both and fuses them.

**RRF:** `score(d) = sum over rankings r of 1 / (k + rank_r(d))`, k = 60. Only ranks are used, so incompatible score
scales (cosine 0..1 vs BM25 unbounded) need no normalisation. k flattens the curve: rank 1 gives 1/61, rank 10 gives
1/70, so a document that is decent in both lists beats one that is top in only one. Subtle point (unit-tested):
because the curve is convex, ranks (1, 3) score 1/61 + 1/63 = 0.03227, slightly above (2, 2) = 2/62 = 0.03226.

Alternatives: weighted score fusion (needs per-query normalisation and tuned weights), learned fusion (needs labels).

### 4.6 Re-ranking
Two-stage retrieval: a cheap first stage maximises **recall** (top-30), an expensive second stage maximises
**precision** at the top (top-8). A **cross-encoder** reads `[CLS] query [SEP] passage [SEP]` together, so
attention compares every query token with every passage token. It is far more accurate per pair, but must run once
per pair at query time (30 forward passes per question). An **LLM re-ranker** asks a chat model to score numbered
passages and return JSON: strong reasoning, but slow, costly and non-deterministic.

*Lesson from this build:* a re-ranker trained on another domain can **hurt**. The MS MARCO cross-encoder used alone
lowered recall@5 (0.84 -> 0.75); blending its order with the first stage via RRF recovered most of it and improved
recall@10. Always measure; never assume a re-ranker helps.

### 4.7 Chunking trade-offs
- Too large: the vector averages several topics (blurry), wastes context window, and exceeds the embedding window.
- Too small: loses context ("which class is this?"), more chunks to search and store, fragmented citations.
- Structure-aware chunking (AST methods, Markdown sections) keeps natural units; context headers restore the missing
  "where am I"; overlap protects content near boundaries; skeleton chunks answer class-level questions.

### 4.8 Prompt design for grounding
1. Rules in the **system** message; untrusted retrieved text in the **user** message inside delimiters.
2. Number every line and provide ready-made citation strings, so the model can cite precisely.
3. A fixed refusal sentence makes "I don't know" detectable (not cached, measured in eval).
4. Keep the context within a token budget; order sources best-first so truncation drops the weakest.

### 4.9 Hallucination control
Defence in depth: retrieve better (hybrid + re-rank), give less noise (diversity, budget), constrain the prompt,
**skip the LLM when there is no evidence**, validate the output (citations must overlap what was shown), measure
faithfulness with an LLM judge, and show users what is verified ("3/3 citations verified").

### 4.10 Tool calling and agents
With tool calling, the model returns structured requests (`name` + JSON `arguments`) matching JSON schemas we
provide; our code executes them and returns results as `tool` messages; the model continues until it answers. A
ReAct-style agent alternates reasoning and tool use. Production concerns: step and token budgets, timeouts,
read-only tools, sandboxing (our tools read only database rows of one repository), tool output treated as untrusted,
history compaction for long runs, and a persisted trace for debugging and evaluation.

### 4.11 Model Context Protocol (MCP)
MCP is an open protocol (JSON-RPC 2.0) that lets AI applications discover and call tools, read resources and use
prompts exposed by servers. Lifecycle: `initialize` (capabilities), `tools/list`, `tools/call`. Transports: stdio
(local processes) and **Streamable HTTP** (one `/mcp` endpoint; responses as JSON or SSE; session id header).
CodeMentor AI is an MCP *server*: Claude Code, Claude Desktop (via `mcp-remote`) and Gemini CLI become clients of
the same code tools the internal agent uses.

### 4.12 Semantic caching
An exact-match cache misses paraphrases; a semantic cache embeds the question and returns a stored answer when a
previous question is similar enough. Risks: returning an answer to a *different* question (threshold too low), stale
answers after content changes (we key by index version), and context-dependent follow-ups (we only cache first-turn
questions). Precision matters more than hit rate, hence 0.95.

### 4.13 Guardrails and prompt injection
**Direct injection:** the user tries to override instructions. **Indirect injection:** retrieved content (a README,
a code comment) contains instructions. Mitigations, from weakest to strongest: heuristics (our weighted rules
combined with noisy-OR, `score = 1 - prod(1 - w_i)`), delimiting and labelling untrusted text, least-privilege tools
(read-only, sandboxed), output validation, and humans in the loop for side-effecting actions (we have none). PII and
secret redaction protects data sent to third-party LLMs and logs.

### 4.14 Evaluating LLM systems
- **Retrieval:** recall@k (did the evidence reach the model?), MRR (how high is the first relevant hit?), nDCG
  (graded relevance), latency percentiles. Requires a golden set with known relevant files.
- **Generation:** faithfulness/groundedness (claims supported by context), answer relevance, citation accuracy,
  refusal rate. LLM-as-judge with a fixed rubric and JSON output scales this; known biases are verbosity, position
  and self-preference, so keep rubrics strict, use a different model as judge when possible, and spot-check by hand.
- **Regression gating:** store a baseline and fail CI on meaningful drops; compare on the same examples.
- **Online:** cache hit rate, fallback rate, guardrail events, thumbs up/down, cost per answer.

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

## 7. Run locally and deploy for free

### 7.1 Run locally (Windows PowerShell)

```powershell
# 1. Infrastructure: Postgres 16 + pgvector (host port 5433) and Redis (6380)
cd "D:\Crack - Google or  Die\Projects\CodeMenterAI"
docker compose up -d

# 2. An LLM. Either local Ollama (no key needed) ...
ollama pull qwen3:4b-instruct
# ... and/or free cloud keys (never commit them):
$env:GEMINI_API_KEY = "<key from https://aistudio.google.com/apikey>"
$env:GROQ_API_KEY   = "<key from https://console.groq.com/keys>"

# 3. Backend (Java 21). First start downloads the ONNX embedding model (~90 MB) once.
$env:JAVA_HOME = "C:\Program Files\Java\jdk-21.0.12"
$env:JWT_SECRET = "local-dev-secret-change-me-0123456789abcdef"
$env:ADMIN_EMAILS = "you@example.com"
.\gradlew.bat :backend:bootRun --args="--spring.profiles.active=ollama"   # or gemini / groq
# API on http://localhost:8088 ; health: http://localhost:8088/actuator/health

# 4. Frontend
cd frontend; npm ci; npm run dev     # http://localhost:5173
```
Bash/macOS/Linux: use `./gradlew`, `export VAR=value`, and the same commands otherwise.

**Use it.** Register (an email listed in `ADMIN_EMAILS` becomes ADMIN), add
`https://github.com/spring-projects/spring-petclinic`, watch the progress bar (about 20 s), then ask
"How are owners searched by last name?" and click a citation.

**API with curl** (Git Bash):
```bash
TOKEN=$(curl -s -X POST localhost:8088/api/auth/login -H 'Content-Type: application/json' \
  -d '{"email":"you@example.com","password":"your-password"}' | python -c "import sys,json;print(json.load(sys.stdin)['token'])")
curl -s -X POST localhost:8088/api/repos/github -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"url":"https://github.com/spring-projects/spring-petclinic"}'
curl -s -X POST localhost:8088/api/chat -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"repoId":1,"question":"Which validation rules apply when a new pet is added?"}'
curl -N -X POST localhost:8088/api/chat/stream -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"repoId":1,"question":"What database is used by default?"}'
curl -s -X POST localhost:8088/api/agent/run -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"repoId":1,"question":"How is a new visit created and validated?"}'
```

**Tests and evaluation.**
```powershell
.\gradlew.bat :backend:check                         # 86 tests (unit + Testcontainers/WireMock) + coverage gate
cd frontend; npm test; npm run build; cd ..
.\gradlew.bat eval -PevalArgs="--generation --sample=10"
```

**Observability.**
```powershell
$env:PUBLIC_METRICS="true"   # before starting the backend, so Prometheus can scrape it
docker compose --profile observability up -d    # Grafana http://localhost:3001 -> dashboard "CodeMentor AI"
```

### 7.2 Connect an MCP client
1. Get an MCP token: `POST /api/auth/mcp-token` with your API token (30-day token, scope `mcp`).
2. **Claude Code:** `claude mcp add --transport http codementor http://localhost:8088/mcp --header "Authorization: Bearer <mcp-token>"`
   then ask Claude: "Use codementor to find where owners are searched in spring-projects/spring-petclinic."
3. **Gemini CLI** (`~/.gemini/settings.json`): `{"mcpServers":{"codementor":{"httpUrl":"http://localhost:8088/mcp","headers":{"Authorization":"Bearer <mcp-token>"}}}}`
4. **Claude Desktop** (stdio only): bridge with `npx -y mcp-remote http://localhost:8088/mcp --header "Authorization: Bearer <mcp-token>"`
   as the server command in `claude_desktop_config.json`.

### 7.3 Deploy for $0
Full instructions: `deploy/README.md`. Summary of Path A:

1. **Neon** (or Supabase): create a project, run `CREATE EXTENSION vector; CREATE EXTENSION pg_trgm;`, build
   `DATABASE_URL=jdbc:postgresql://<host>/<db>?sslmode=require`.
2. **Upstash** Redis: copy `REDIS_URL=rediss://default:<password>@<host>:6379`.
3. **Render** free web service from `render.yaml` (Docker, `backend/Dockerfile`), with secrets: database, Redis,
   `GEMINI_API_KEY`/`GROQ_API_KEY`, `ADMIN_EMAILS`, `CORS_ALLOWED_ORIGINS`. Note the free plan sleeps after 15
   minutes (cold start about a minute); demo mode pre-indexes spring-petclinic.
4. **Cloudflare Pages**: root `frontend`, build `npm ci && npm run build`, output `dist`, `VITE_API_URL` = backend URL.
5. **GitHub Actions**: `ci.yml` (tests, image to GHCR), `eval.yml` (quality gate), `deploy.yml` (Render hook +
   Pages). Secrets: `GROQ_API_KEY`, `RENDER_DEPLOY_HOOK_URL`, `CLOUDFLARE_API_TOKEN`, `CLOUDFLARE_ACCOUNT_ID`.
6. **Protect quotas:** rate limit + daily cap, semantic cache, demo repository, provider fallback.

Path B (Oracle Always Free VM, Docker Compose + Caddy auto-HTTPS + DuckDNS) is in `deploy/oracle/`.

### 7.4 Production-readiness checklist (what to do before real users)

| Area | Done in this build | Before real production |
|---|---|---|
| Secrets | env vars only; prod refuses to start without `JWT_SECRET`; secrets masked in logs | Use a secret manager; rotate `JWT_SECRET` (supports re-login) |
| Auth | JWT HS256 pinned, scopes, roles, BCrypt | Refresh tokens, email verification, httpOnly-cookie BFF, account lockout |
| Abuse | token bucket + daily cap + injection heuristics | WAF/CDN rate limits, CAPTCHA on register, per-IP limits on uploads |
| Data | Flyway migrations, cascades, idempotent ingestion | Automated backups (Neon PITR), retention policy for conversations/traces |
| Reliability | provider fallback, cooldown, fail-open cache/limiter, crash recovery for jobs | Durable queue for ingestion (e.g. a DB-polling worker or Pub/Sub) so jobs survive restarts |
| Observability | Prometheus metrics, Grafana dashboard, OTel tracing bridge | Alerts on 5xx rate, p95 latency, fallback spikes, cost per day |
| Quality | golden set + CI gate | Larger/curated golden sets per domain, human review of judge scores, online feedback |
| Scale | single instance | See section 8.5 (sharding, async workers, caching tiers) |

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

## 10. Glossary and further reading

### 10.1 Glossary
| Term | Meaning |
|---|---|
| Advisor (Spring AI) | Interceptor around a `ChatClient` call that can modify the request/response (memory, RAG) |
| ANN | Approximate nearest neighbour search; trades exactness for speed |
| AST | Abstract syntax tree; the parsed structure of source code |
| BM25 | Probabilistic keyword ranking with IDF, term-frequency saturation (k1) and length normalisation (b) |
| Bi-encoder | Encodes query and document separately (embeddings); documents can be pre-computed |
| Chunk | A retrievable unit of text with metadata (path, lines, symbol) |
| Citation | `[path:Lstart-Lend]` reference to evidence lines |
| Cosine similarity | Dot product of length-normalised vectors; 1 = same direction |
| Cross-encoder | Scores a (query, passage) pair jointly; precise but expensive |
| ef_search | HNSW query-time candidate list size; higher = better recall, slower |
| Embedding | Dense vector representation of text |
| Faithfulness | Degree to which an answer's claims are supported by the provided context |
| GIN | Generalised inverted index in Postgres (full-text, trigram) |
| Golden set | Curated questions with known relevant sources/answers for evaluation |
| Grounding | Constraining answers to provided evidence |
| HNSW | Hierarchical Navigable Small World graph index for ANN |
| IDF | Inverse document frequency; rare terms weigh more |
| Index version | Counter bumped when a repository's indexed content changes; used to invalidate caches |
| LLM-as-judge | Using an LLM with a rubric to score outputs |
| MCP | Model Context Protocol; JSON-RPC protocol for exposing tools/resources to AI clients |
| MRR | Mean reciprocal rank of the first relevant result |
| Noisy-OR | Combining independent signals: 1 - product of (1 - w_i) |
| pgvector | Postgres extension adding a vector type, distance operators and ANN indexes |
| Prompt injection | Untrusted text trying to override the model's instructions (direct or indirect) |
| RAG | Retrieval-augmented generation |
| Recall@k | Share of relevant items found in the top k results |
| RRF | Reciprocal Rank Fusion: sum of 1/(k + rank) across rankings |
| Semantic cache | Cache keyed by embedding similarity rather than exact text |
| SSE | Server-Sent Events; one-way HTTP streaming of events |
| Token bucket | Rate limiting with a refilling budget (burst = capacity, rate = refill) |
| tsvector / tsquery | Postgres full-text document / query types |
| Virtual threads | Lightweight JVM threads (Java 21) ideal for blocking I/O |

### 10.2 Further reading
- Lewis et al., *Retrieval-Augmented Generation for Knowledge-Intensive NLP Tasks* (NeurIPS 2020) - the RAG paper.
- Cormack, Clarke and Buettcher, *Reciprocal Rank Fusion outperforms Condorcet and individual rank learning methods* (SIGIR 2009).
- Malkov and Yashunin, *Efficient and robust approximate nearest neighbor search using Hierarchical Navigable Small World graphs* (2016/2018).
- Robertson and Zaragoza, *The Probabilistic Relevance Framework: BM25 and Beyond* (2009).
- Reimers and Gurevych, *Sentence-BERT* (2019) - bi-encoders; Nogueira and Cho, *Passage Re-ranking with BERT* (2019) - cross-encoders.
- Spring AI reference documentation: https://docs.spring.io/spring-ai/reference/ (ChatClient, Advisors, Tool Calling, MCP).
- Model Context Protocol specification: https://modelcontextprotocol.io/specification
- pgvector: https://github.com/pgvector/pgvector (HNSW, IVFFlat, iterative index scans).
- PostgreSQL full-text search: https://www.postgresql.org/docs/current/textsearch.html
- OWASP Top 10 for LLM Applications: https://owasp.org/www-project-top-10-for-large-language-model-applications/
- Zheng et al., *Judging LLM-as-a-Judge with MT-Bench and Chatbot Arena* (2023) - judge biases.
