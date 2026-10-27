package dev.codementor.cache;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.codementor.common.Hashing;
import dev.codementor.config.AppProperties;
import dev.codementor.embedding.VectorMath;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

// Redis-backed semantic cache, shared by all app replicas.
// Layout: one HASH per (repo, index version)   key   = semcache:{repoId}:v{version}
//                                              field = sha256(question)
//                                              value = {"q": question, "e": base64 float32 embedding, "p": payload, "t": millis}
// Lookup = HVALS + cosine scan (works on any Redis, including Upstash free tier which has no vector search module).
// Old versions expire by TTL; nothing has to be deleted explicitly when a repo is re-indexed.
// Any Redis failure degrades to a cache miss: the cache must never break answering.
public class RedisSemanticCache implements SemanticCache {

    private static final Logger log = LoggerFactory.getLogger(RedisSemanticCache.class);

    private final StringRedisTemplate redis;
    private final AppProperties.Cache cfg;
    private final ObjectMapper mapper = new ObjectMapper();

    // Uses the Spring Boot configured Redis connection.
    public RedisSemanticCache(StringRedisTemplate redis, AppProperties.Cache cfg) {
        this.redis = redis;
        this.cfg = cfg;
    }

    // Loads all entries of the bucket and returns the best match above the threshold.
    @Override
    public Optional<Hit> lookup(long repoId, int indexVersion, float[] questionEmbedding) {
        try {
            List<Object> values = redis.opsForHash().values(key(repoId, indexVersion));
            List<Entry> entries = new ArrayList<>(values.size());
            for (Object v : values) {
                JsonNode n = mapper.readTree(v.toString());
                entries.add(new Entry(n.path("q").asText(), VectorMath.fromBase64(n.path("e").asText()),
                        n.path("p").asText(), n.path("t").asLong()));
            }
            return SemanticCache.best(entries, questionEmbedding, cfg.similarityThreshold());
        } catch (Exception e) {
            log.warn("Semantic cache lookup failed (treated as miss): {}", e.getMessage());
            return Optional.empty();
        }
    }

    // HSET the entry, refresh the TTL, and evict a random entry when over capacity.
    @Override
    public void put(long repoId, int indexVersion, String question, float[] questionEmbedding, String payloadJson) {
        try {
            String key = key(repoId, indexVersion);
            ObjectNode node = mapper.createObjectNode();
            node.put("q", question);
            node.put("e", VectorMath.toBase64(questionEmbedding));
            node.put("p", payloadJson);
            node.put("t", System.currentTimeMillis());
            Long size = redis.opsForHash().size(key);
            if (size != null && size >= cfg.maxEntriesPerRepo()) {
                Object victim = redis.opsForHash().randomKey(key);
                if (victim != null) {
                    redis.opsForHash().delete(key, victim);
                }
            }
            redis.opsForHash().put(key, Hashing.sha256(question), mapper.writeValueAsString(node));
            redis.expire(key, cfg.ttl());
        } catch (Exception e) {
            log.warn("Semantic cache write failed (ignored): {}", e.getMessage());
        }
    }

    // Bucket key.
    private static String key(long repoId, int indexVersion) {
        return "semcache:" + repoId + ":v" + indexVersion;
    }
}
