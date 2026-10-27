package dev.codementor.security.ratelimit;

import dev.codementor.config.AppProperties;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

// Distributed token bucket: the bucket state lives in Redis and is updated by a Lua script, which Redis executes
// atomically (no other command interleaves), so concurrent requests from many app replicas cannot double-spend.
// Fails OPEN: if Redis is unreachable we allow the request and log it, preferring availability over strictness.
public class RedisRateLimiter implements RateLimiter {

    private static final Logger log = LoggerFactory.getLogger(RedisRateLimiter.class);

    private final StringRedisTemplate redis;
    private final DefaultRedisScript<List> script;

    // Loads the Lua script once; Spring sends it with EVALSHA (cached by SHA on the server).
    @SuppressWarnings("rawtypes")
    public RedisRateLimiter(StringRedisTemplate redis) {
        this.redis = redis;
        this.script = new DefaultRedisScript<>();
        this.script.setLocation(new ClassPathResource("scripts/token_bucket.lua"));
        this.script.setResultType(List.class);
    }

    // Runs the token-bucket script for the key.
    @Override
    @SuppressWarnings("unchecked")
    public RateLimitDecision tryConsume(String key, AppProperties.Bucket bucket) {
        try {
            double refillPerMs = bucket.refillPerMinute() / 60_000.0;
            List<Long> result = redis.execute(script, List.of("rl:" + key),
                    String.valueOf(bucket.capacity()), String.valueOf(refillPerMs));
            if (result == null || result.size() < 3) {
                return new RateLimitDecision(true, bucket.capacity(), 0);
            }
            return new RateLimitDecision(result.get(0) == 1L, result.get(1), result.get(2));
        } catch (RuntimeException e) {
            log.warn("Rate limiter unavailable, failing open: {}", e.getMessage());
            return new RateLimitDecision(true, bucket.capacity(), 0);
        }
    }

    // INCR a per-day key (expires after 2 days) and compare with the limit.
    @Override
    public boolean tryDailyQuota(String key, int dailyLimit) {
        try {
            String dayKey = "quota:" + key + ":" + LocalDate.now(ZoneOffset.UTC);
            Long count = redis.opsForValue().increment(dayKey);
            if (count != null && count == 1L) {
                redis.expire(dayKey, Duration.ofDays(2));
            }
            return count == null || count <= dailyLimit;
        } catch (RuntimeException e) {
            log.warn("Daily quota store unavailable, failing open: {}", e.getMessage());
            return true;
        }
    }
}
