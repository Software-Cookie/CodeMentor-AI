package dev.codementor.security.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import dev.codementor.cache.RedisSemanticCache;
import dev.codementor.config.AppProperties;
import java.time.Duration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Testcontainers;

// The Redis implementations against a real Redis 7: the Lua token bucket, the daily quota and the semantic cache.
@Testcontainers(disabledWithoutDocker = true)
class RedisBackedIT {

    static GenericContainer<?> redis;
    static LettuceConnectionFactory factory;
    static StringRedisTemplate template;

    // Starts Redis and a Lettuce connection.
    @BeforeAll
    static void start() {
        redis = new GenericContainer<>("redis:7.4-alpine").withExposedPorts(6379);
        redis.start();
        factory = new LettuceConnectionFactory(new RedisStandaloneConfiguration(redis.getHost(), redis.getMappedPort(6379)));
        factory.afterPropertiesSet();
        factory.start();
        template = new StringRedisTemplate(factory);
        template.afterPropertiesSet();
    }

    // Stops Redis.
    @AfterAll
    static void stop() {
        factory.destroy();
        redis.stop();
    }

    // The Lua script enforces burst capacity atomically and reports retry-after.
    @Test
    void luaTokenBucketLimitsBursts() {
        RedisRateLimiter limiter = new RedisRateLimiter(template);
        AppProperties.Bucket bucket = new AppProperties.Bucket(3, 6); // 3 burst, 1 token / 10 s
        assertThat(limiter.tryConsume("it:u1", bucket).allowed()).isTrue();
        assertThat(limiter.tryConsume("it:u1", bucket).allowed()).isTrue();
        RateLimitDecision third = limiter.tryConsume("it:u1", bucket);
        assertThat(third.allowed()).isTrue();
        assertThat(third.remaining()).isZero();
        RateLimitDecision fourth = limiter.tryConsume("it:u1", bucket);
        assertThat(fourth.allowed()).isFalse();
        assertThat(fourth.retryAfterMs()).isBetween(1L, 10_000L);
        assertThat(limiter.tryConsume("it:u2", bucket).allowed()).isTrue();
        assertThat(template.getExpire("rl:it:u1")).isPositive();
    }

    // Daily quota counts per key with an expiry.
    @Test
    void dailyQuotaCounts() {
        RedisRateLimiter limiter = new RedisRateLimiter(template);
        assertThat(limiter.tryDailyQuota("it:q", 2)).isTrue();
        assertThat(limiter.tryDailyQuota("it:q", 2)).isTrue();
        assertThat(limiter.tryDailyQuota("it:q", 2)).isFalse();
    }

    // The Redis semantic cache returns near-duplicates, isolates index versions and caps size.
    @Test
    void redisSemanticCacheWorks() {
        RedisSemanticCache cache = new RedisSemanticCache(template, new AppProperties.Cache(true, 0.95, 2, Duration.ofMinutes(5)));
        cache.put(7, 1, "q1", new float[] {1, 0, 0}, "{\"answer\":\"a1\"}");
        assertThat(cache.lookup(7, 1, new float[] {0.98f, 0.02f, 0}).orElseThrow().payloadJson()).contains("a1");
        assertThat(cache.lookup(7, 2, new float[] {1, 0, 0})).isEmpty();
        cache.put(7, 1, "q2", new float[] {0, 1, 0}, "{}");
        cache.put(7, 1, "q3", new float[] {0, 0, 1}, "{}");
        assertThat(template.opsForHash().size("semcache:7:v1")).isEqualTo(2);
    }

    // Unreachable Redis fails open (requests allowed, cache misses) instead of breaking the app.
    @Test
    void failsOpenWhenRedisIsDown() {
        LettuceConnectionFactory dead = new LettuceConnectionFactory(new RedisStandaloneConfiguration("localhost", 1));
        dead.afterPropertiesSet();
        dead.start();
        StringRedisTemplate broken = new StringRedisTemplate(dead);
        broken.afterPropertiesSet();
        assertThat(new RedisRateLimiter(broken).tryConsume("x", new AppProperties.Bucket(1, 1)).allowed()).isTrue();
        assertThat(new RedisRateLimiter(broken).tryDailyQuota("x", 1)).isTrue();
        RedisSemanticCache cache = new RedisSemanticCache(broken, new AppProperties.Cache(true, 0.95, 2, Duration.ofMinutes(1)));
        assertThat(cache.lookup(1, 1, new float[] {1})).isEmpty();
        cache.put(1, 1, "q", new float[] {1}, "{}");
        dead.destroy();
    }
}
