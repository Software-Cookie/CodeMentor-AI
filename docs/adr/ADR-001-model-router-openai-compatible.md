# ADR-001: One OpenAI-compatible client for all providers, behind a ModelRouter with retry and fallback

- Status: Accepted
- Date: 2026-10-26

## Context
Free LLM tiers are rate-limited (HTTP 429) and occasionally unavailable (5xx). We must support Gemini (free Flash
tier), Groq (free) and Ollama (local), switchable by configuration, without hard-coded keys.

## Decision
- All three providers expose the **OpenAI Chat Completions protocol** (Gemini at
  `generativelanguage.googleapis.com/v1beta/openai`, Groq at `api.groq.com/openai`, Ollama at `/v1`).
  We build one Spring AI `OpenAiChatModel` per provider (`LlmProviderFactory`) with explicit connect/read timeouts
  and **no internal retries**.
- `ModelRouter` implements Spring AI's `ChatModel`, so `ChatClient`, advisors and tool calling work unchanged:
  1. try providers in profile order (`gemini` / `groq` / `ollama` profiles);
  2. **RETRYABLE** errors (429, 5xx, timeouts, I/O): retry the same provider with exponential backoff and
     equal jitter (`random(exp/2, exp)`, `exp = min(max, initial * 2^attempt)`), defaults 500 ms initial, 4 s max, 2 retries;
  3. **FALLBACK** errors (401/403/404/other 4xx): skip retries, go to the next provider;
  4. a provider that exhausted retries on 429 is put in a 30 s **cooldown** and tried last (tiny circuit breaker);
  5. streaming falls back only **before the first token** (we never splice two models' text).
- Every response is tagged with metadata `provider`; tokens and list-price cost are recorded per provider.
- Providers whose key is missing are skipped at startup; keys come only from environment variables.

## Consequences
- Switching provider order is a profile change; adding a provider is configuration.
- Provider-specific features (Gemini grounding, structured output modes) are not used; we rely on prompt-level JSON
  and our own parsing (`LlmJson`), which is robust to fences and `<think>` blocks.
- Tested with WireMock: 429 -> retries -> fallback, 401 -> immediate fallback, streaming fallback, all-fail -> 503.

## Alternatives
- Native Google GenAI starter for Gemini: different protocol per provider and more auto-configuration to disable;
  the OpenAI-compatible endpoint covers what we need.
- Spring Retry around ChatClient: retries the whole pipeline (including retrieval) and cannot express "fall back to
  another provider"; the router keeps resilience at the model boundary.
