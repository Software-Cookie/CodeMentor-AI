# ADR-008: Agent loop with user-controlled tool execution; tools exposed over MCP

- Status: Accepted
- Date: 2026-10-26

## Context
Some questions need investigation ("where is the JWT validated and is it vulnerable to alg=none?"): search, open
files, follow symbols, read history. We need bounded cost, a full trace, and the same tools for external AI clients.

## Decision
- Tools (`CodeToolService`): `searchCode`, `readFile`, `grepSymbol`, `listDirectory`, `gitLog`, `explainStackTrace`.
  All are **read-only** and read only `source_file` rows of one repository (no filesystem access = sandbox).
- `AgentService` disables Spring AI's internal tool execution (`internalToolExecutionEnabled=false`) and runs the
  loop itself: max **8 steps**, max **60k tokens**, per-tool output cap, history compaction (oldest tool outputs are
  elided when the conversation exceeds `max-context-chars`), and a forced final answer when limits are hit.
- Every step (tool, arguments, latency, tokens, result preview) is persisted in `agent_step` and shown in the UI.
- Tool output is sanitised (PII/secret redaction, injection warning) before it goes back to the model; the final
  answer's citations are validated against the line ranges the tools actually returned.
- **MCP:** the same tools are published by the Spring AI MCP server (Streamable HTTP at `/mcp`) with a `repo`
  argument. Only GitHub repositories (public code) are reachable; private uploads never are. The endpoint requires a
  JWT with scope `mcp` (issued by `POST /api/auth/mcp-token`, 30-day TTL); API tokens cannot call `/mcp` and MCP
  tokens cannot call `/api/**`.

## Consequences
- The loop is provider-agnostic: each step goes through the ModelRouter (retry/fallback still apply).
- Small local models (4B) use tools correctly but can reason poorly over what they read; cloud models do better.
- Integration tests script the LLM with WireMock (tool calls, then answer) to verify the loop deterministically.
