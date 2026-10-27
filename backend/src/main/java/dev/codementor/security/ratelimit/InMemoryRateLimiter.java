package dev.codementor.security.ratelimit;

import dev.codementor.config.AppProperties;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

// Single-instance rate limiter used when Redis is disabled (local dev, tests).
// Not shared across replicas: with N instances a user would get N times the limit -> use Redis in production.
public class InMemoryRateLimiter implements RateLimiter {

    private final Map<String, TokenBucket> buckets = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> daily = new ConcurrentHashMap<>();
    private final Clock clock;

    // Clock is injectable for deterministic tests.
    public InMemoryRateLimiter(Clock clock) {
        this.clock = clock;
    }

    // Lazily creates the bucket for a key and consumes one token.
    @Override
    public RateLimitDecision tryConsume(String key, AppProperties.Bucket bucket) {
        long now = clock.millis();
        TokenBucket b = buckets.computeIfAbsent(key,
                k -> new TokenBucket(bucket.capacity(), bucket.refillPerMinute() / 60_000.0, now));
        return b.tryConsume(now);
    }

    // Counter keyed by (key, UTC date); old days are pruned opportunistically.
    @Override
    public boolean tryDailyQuota(String key, int dailyLimit) {
        String today = LocalDate.now(clock.withZone(ZoneOffset.UTC)).toString();
        daily.keySet().removeIf(k -> !k.endsWith(today));
        int count = daily.computeIfAbsent(key + ":" + today, k -> new AtomicInteger()).incrementAndGet();
        return count <= dailyLimit;
    }
}
