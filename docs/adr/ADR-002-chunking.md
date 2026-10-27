# ADR-002: Chunking strategy and chunk sizes

- Status: Accepted
- Date: 2026-10-26

## Context
Retrieval quality is bounded by chunk quality: a chunk must be a meaningful unit (so its embedding is about one
thing), small enough for the embedding model's window, and carry enough context to be understood alone.
The embedding model (all-MiniLM-L6-v2) reads at most **256 word pieces**.

## Decision
| Content | Chunker | Unit | Budget | Overlap |
|---|---|---|---|---|
| Java | `JavaAstChunker` (JavaParser) | one chunk per method / constructor / initializer, Javadoc and annotations included; plus a TYPE skeleton (declaration, fields, signatures; bodies and member comments elided) | 450 tokens; larger methods split into "part i/n" | 15% |
| Other code / config | `LineWindowChunker` | line windows | 450 tokens | 15% |
| Markdown, text, PDF, DOCX | `MarkdownChunker` | heading-aware recursive: sections -> paragraphs -> lines, greedy packing | target 600, min 400, max 800 | 12% |

- Token counts use `chars / 4` (`TokenEstimator`): budgets only need to be approximately right, and one estimator
  works for every language without loading tokenizers.
- Every chunk keeps exact `start_line..end_line`, so citations are precise. TYPE skeleton lines carry their real line
  numbers (`NN| code`) because body lines are elided.
- **Header vs embedding text.** The full header (file, package, imports summary, enclosing type) is used for keyword
  search and in the LLM prompt. The text sent to the embedding model is a **compact label** (`symbol | path`) plus
  the code, because the long imports list consumed about half of MiniLM's 256-token window.
- Unparseable Java falls back to line windows instead of being dropped.

## Evidence (golden set, 50 questions)
Changing the embedding text from "full header + code" to "compact label + code" and eliding member comments in
skeletons, shipped together with the ranking priors of ADR-003 (test-file demotion, per-file diversity), moved
vector-only recall@5 from **0.53 to 0.86**. The changes were applied as one batch after a failure analysis, so the
individual contributions are not separated; ADR-003 has the full table.

## Consequences
- Methods are the natural unit of code questions ("what does X do", "where is Y validated").
- Class-level questions ("which fields does Owner have") are answered by skeleton chunks.
- Large generated or minified files are skipped at ingestion (`ZipExtractor.looksMinified`).
- Changing chunking or the embedding model changes the **index fingerprint** (pipeline version + model) that is
  hashed with every file, so the next ingestion re-embeds everything automatically.
