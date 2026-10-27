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
