package dev.codementor.embedding;

import dev.codementor.config.AppProperties;
import dev.codementor.observability.AppMetrics;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.stereotype.Service;

// Facade over the embedding model: batches document embeddings during ingestion and keeps a small LRU cache
// for query embeddings (the same question is embedded by the semantic cache and by vector search).
@Service
public class EmbeddingService {

    private static final int QUERY_CACHE_SIZE = 512;

    private final EmbeddingModel model;
    private final int batchSize;
    private final AppMetrics metrics;
    private final Map<String, float[]> queryCache = Collections.synchronizedMap(
            new LinkedHashMap<>(QUERY_CACHE_SIZE, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, float[]> eldest) {
                    return size() > QUERY_CACHE_SIZE;
                }
            });

    // Receives the configured EmbeddingModel (ONNX in production, a fake in tests).
    public EmbeddingService(EmbeddingModel model, AppProperties props, AppMetrics metrics) {
        this.model = model;
        this.batchSize = Math.max(1, props.embedding().batchSize());
        this.metrics = metrics;
    }

    // Embeds a user query, using the LRU cache when possible.
    public float[] embedQuery(String text) {
        float[] cached = queryCache.get(text);
        if (cached != null) {
            return cached;
        }
        float[] vector = metrics.timeStage("embed", () -> model.embed(text));
        queryCache.put(text, vector);
        return vector;
    }

    // Embeds many texts in fixed-size batches (bounded memory, better ONNX throughput than one-by-one).
    public List<float[]> embedDocuments(List<String> texts) {
        List<float[]> out = new ArrayList<>(texts.size());
        for (int i = 0; i < texts.size(); i += batchSize) {
            List<String> batch = texts.subList(i, Math.min(texts.size(), i + batchSize));
            out.addAll(model.embed(batch));
        }
        return out;
    }
}
