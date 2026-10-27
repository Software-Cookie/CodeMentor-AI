package dev.codementor.security.ratelimit;

import dev.codementor.config.AppProperties;

// Rate limiting contract: a per-key token bucket plus a per-key daily request cap (protects free LLM quotas).
public interface RateLimiter {

    // Takes one token from the bucket identified by key.
    RateLimitDecision tryConsume(String key, AppProperties.Bucket bucket);

    // Increments today's counter for key; returns false when the daily limit is already reached.
    boolean tryDailyQuota(String key, int dailyLimit);
}
