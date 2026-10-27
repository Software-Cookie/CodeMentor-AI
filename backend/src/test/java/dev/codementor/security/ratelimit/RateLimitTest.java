package dev.codementor.security.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.codementor.config.AppProperties;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

// Tests the from-scratch token bucket math and the in-memory limiter.
class RateLimitTest {

    // A full bucket allows `capacity` requests, then rejects with an exact retry-after.
    @Test
    void bucketAllowsBurstThenRejects() {
        TokenBucket bucket = new TokenBucket(3, 1.0 / 1000, 0); // 3 tokens, 1 token per second
        assertThat(bucket.tryConsume(0).allowed()).isTrue();
        assertThat(bucket.tryConsume(0).allowed()).isTrue();
        RateLimitDecision third = bucket.tryConsume(0);
        assertThat(third.allowed()).isTrue();
        assertThat(third.remaining()).isZero();
        RateLimitDecision rejected = bucket.tryConsume(0);
        assertThat(rejected.allowed()).isFalse();
        assertThat(rejected.retryAfterMs()).isBetween(1000L, 1001L); // 1 token / (1/1000 per ms), float rounding
    }

    // Tokens refill continuously with elapsed time and never exceed capacity.
    @Test
    void bucketRefillsOverTime() {
        TokenBucket bucket = new TokenBucket(2, 1.0 / 1000, 0);
        bucket.tryConsume(0);
        bucket.tryConsume(0);
        assertThat(bucket.tryConsume(500).allowed()).isFalse();
        assertThat(bucket.tryConsume(1000).allowed()).isTrue();
        RateLimitDecision later = bucket.tryConsume(1_000_000);
        assertThat(later.allowed()).isTrue();
        assertThat(later.remaining()).isEqualTo(1); // capped at capacity 2, minus the one just taken
        assertThat(bucket.tryConsume(10).allowed()).isTrue(); // clock going backwards does not add tokens
        assertThatThrownBy(() -> new TokenBucket(0, 1, 0)).isInstanceOf(IllegalArgumentException.class);
    }

    // The in-memory limiter keeps one bucket per key and enforces the daily cap.
    @Test
    void inMemoryLimiterIsolatesKeysAndCountsDaily() {
        AtomicLong now = new AtomicLong(Instant.parse("2026-01-01T00:00:00Z").toEpochMilli());
        Clock clock = new Clock() {
            @Override
            public ZoneOffset getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return Instant.ofEpochMilli(now.get());
            }
        };
        InMemoryRateLimiter limiter = new InMemoryRateLimiter(clock);
        AppProperties.Bucket b = new AppProperties.Bucket(1, 60);
        assertThat(limiter.tryConsume("u1", b).allowed()).isTrue();
        assertThat(limiter.tryConsume("u1", b).allowed()).isFalse();
        assertThat(limiter.tryConsume("u2", b).allowed()).isTrue();
        now.addAndGet(1000);
        assertThat(limiter.tryConsume("u1", b).allowed()).isTrue();

        assertThat(limiter.tryDailyQuota("u1", 2)).isTrue();
        assertThat(limiter.tryDailyQuota("u1", 2)).isTrue();
        assertThat(limiter.tryDailyQuota("u1", 2)).isFalse();
        now.addAndGet(86_400_000L);
        assertThat(limiter.tryDailyQuota("u1", 2)).isTrue();
    }

    // Only POSTs to LLM-backed endpoints are classified as expensive.
    @Test
    void classifiesLlmEndpoints() {
        assertThat(RateLimitFilter.isLlmEndpoint("/api/chat/stream", "POST")).isTrue();
        assertThat(RateLimitFilter.isLlmEndpoint("/api/agent/run", "POST")).isTrue();
        assertThat(RateLimitFilter.isLlmEndpoint("/api/chat/conversations/x/messages", "GET")).isFalse();
        assertThat(RateLimitFilter.isLlmEndpoint("/api/repos", "POST")).isFalse();
    }
}
