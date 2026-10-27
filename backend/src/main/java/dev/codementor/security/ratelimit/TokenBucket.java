package dev.codementor.security.ratelimit;

// Token-bucket algorithm, implemented from scratch.
//
// A bucket holds at most `capacity` tokens and refills continuously at `refillPerMs` tokens per millisecond.
// Each request removes one token; if fewer than one token is left the request is rejected, and the caller is
// told how long until a token is available. Capacity = allowed burst; refill rate = sustained throughput.
// Refill is computed lazily from elapsed time at each request, so no background timer is needed.
// The same math runs atomically inside Redis (rate_limit.lua) for the distributed version.
public final class TokenBucket {

    private final double capacity;
    private final double refillPerMs;
    private double tokens;
    private long lastRefillMs;

    // Creates a full bucket.
    public TokenBucket(double capacity, double refillPerMs, long nowMs) {
        if (capacity <= 0 || refillPerMs <= 0) {
            throw new IllegalArgumentException("capacity and refill rate must be > 0");
        }
        this.capacity = capacity;
        this.refillPerMs = refillPerMs;
        this.tokens = capacity;
        this.lastRefillMs = nowMs;
    }

    // Attempts to take one token at time nowMs.
    public synchronized RateLimitDecision tryConsume(long nowMs) {
        long elapsed = Math.max(0, nowMs - lastRefillMs);
        tokens = Math.min(capacity, tokens + elapsed * refillPerMs);
        lastRefillMs = Math.max(lastRefillMs, nowMs);
        if (tokens >= 1.0) {
            tokens -= 1.0;
            return new RateLimitDecision(true, (long) Math.floor(tokens), 0);
        }
        long retryAfterMs = (long) Math.ceil((1.0 - tokens) / refillPerMs);
        return new RateLimitDecision(false, 0, retryAfterMs);
    }
}
