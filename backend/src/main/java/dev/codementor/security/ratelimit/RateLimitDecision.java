package dev.codementor.security.ratelimit;

// Result of a rate-limit check: allowed?, tokens left, and how long to wait when rejected.
public record RateLimitDecision(boolean allowed, long remaining, long retryAfterMs) {
}
