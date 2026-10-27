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
