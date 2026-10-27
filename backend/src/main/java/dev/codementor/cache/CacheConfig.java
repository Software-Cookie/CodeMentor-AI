package dev.codementor.cache;

import dev.codementor.config.AppProperties;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

// Chooses the semantic cache implementation: Redis when app.redis.enabled=true, otherwise in-memory.
@Configuration
public class CacheConfig {

    // The SemanticCache bean.
    @Bean
    public SemanticCache semanticCache(AppProperties props, ObjectProvider<StringRedisTemplate> redis) {
        if (props.redis().enabled()) {
            return new RedisSemanticCache(redis.getObject(), props.cache());
        }
        return new InMemorySemanticCache(props.cache());
    }
}
