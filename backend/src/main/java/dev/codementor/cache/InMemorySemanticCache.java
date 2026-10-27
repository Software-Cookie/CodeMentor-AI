package dev.codementor.cache;

import dev.codementor.config.AppProperties;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

// Single-instance semantic cache used when Redis is disabled (dev/tests). Same semantics as RedisSemanticCache:
// bucket per (repo, index version), TTL, and a size cap with oldest-first eviction.
public class InMemorySemanticCache implements SemanticCache {

    private final AppProperties.Cache cfg;
    private final Map<String, List<Entry>> buckets = new ConcurrentHashMap<>();

    // Reads threshold, TTL and capacity from config.
    public InMemorySemanticCache(AppProperties.Cache cfg) {
        this.cfg = cfg;
    }

    // Finds the best non-expired entry.
    @Override
    public Optional<Hit> lookup(long repoId, int indexVersion, float[] questionEmbedding) {
        List<Entry> entries = buckets.get(key(repoId, indexVersion));
        if (entries == null) {
            return Optional.empty();
        }
        long minCreated = System.currentTimeMillis() - cfg.ttl().toMillis();
        List<Entry> fresh;
        synchronized (entries) {
            entries.removeIf(e -> e.createdAtMs() < minCreated);
            fresh = new ArrayList<>(entries);
        }
        return SemanticCache.best(fresh, questionEmbedding, cfg.similarityThreshold());
    }

    // Adds an entry, evicting the oldest when the bucket is full.
    @Override
    public void put(long repoId, int indexVersion, String question, float[] questionEmbedding, String payloadJson) {
        List<Entry> entries = buckets.computeIfAbsent(key(repoId, indexVersion), k -> new ArrayList<>());
        synchronized (entries) {
            entries.removeIf(e -> e.question().equals(question));
            if (entries.size() >= cfg.maxEntriesPerRepo()) {
                entries.stream().min(Comparator.comparingLong(Entry::createdAtMs)).ifPresent(entries::remove);
            }
            entries.add(new Entry(question, questionEmbedding, payloadJson, System.currentTimeMillis()));
        }
    }

    // Bucket key.
    private static String key(long repoId, int indexVersion) {
        return repoId + ":v" + indexVersion;
    }
}
