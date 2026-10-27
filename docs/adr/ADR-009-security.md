# ADR-009: Security - JWT with pinned algorithm and scopes, token-bucket rate limiting, guardrails

- Status: Accepted
- Date: 2026-10-26

## Decision
- **Authentication:** stateless JWT (HS256) issued after BCrypt-verified login. The decoder is pinned to HS256 and
  validates issuer and expiry, so `alg=none` and algorithm-confusion tokens are rejected (tested in `AuthIT`).
  `JWT_SECRET` (>= 32 bytes) comes from the environment; the prod profile refuses to start without it.
- **Authorisation:** roles USER/ADMIN (admin emails from config) plus scopes `api` and `mcp`. Per-user repositories:
  owners (or admins) can modify; shared demo repos are readable by all; forbidden and missing return the same 404.
- **Rate limiting:** token bucket implemented from scratch; in Redis it runs as an atomic Lua script using the Redis
  clock, so replicas share limits. LLM endpoints: 10 burst, 10/min per user, plus a daily cap. Auth endpoints:
  per-IP bucket. 429 + `Retry-After`. Fails open if Redis is down (availability over strictness).
- **Guardrails:** prompt-injection heuristics (weighted rules combined with noisy-OR) on user input (block >= 0.85)
  and retrieved chunks (quarantine >= 0.8); PII and secret redaction before anything reaches an LLM; secrets masked
  in every log line by a Logback converter; citations validated in outputs.
- **Input validation:** Bean Validation on every request; strict regexes for GitHub URLs, refs, paths and symbols;
  zip extraction defends against zip-slip and zip bombs; uploaded files must match their declared type (Tika).
- CORS restricted to the configured frontend origin; CSRF disabled because no cookies are used.

## Consequences
- Tokens are stored in the browser's localStorage (simple for an SPA on another origin); the trade-off is XSS
  exposure, mitigated by rendering model output through react-markdown with a restricted URL policy. A
  backend-for-frontend with httpOnly cookies is the stronger option for a commercial product.
