package dev.codementor.embedding;

import dev.codementor.config.AppProperties;
import java.util.Map;
import org.springframework.ai.document.MetadataMode;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.transformers.TransformersEmbeddingModel;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

// Creates the local embedding model: all-MiniLM-L6-v2 exported to ONNX, executed inside the JVM by ONNX Runtime.
// Zero cost, no network at query time, 384-dim vectors. Tests replace it with a deterministic fake (provider=test).
@Configuration
public class EmbeddingConfig {

    // Spring calls afterPropertiesSet() on this bean, which downloads (once, then cached) and loads the ONNX model.
    @Bean
    @ConditionalOnProperty(name = "app.embedding.provider", havingValue = "onnx", matchIfMissing = true)
    public EmbeddingModel onnxEmbeddingModel(AppProperties props) {
        AppProperties.Embedding cfg = props.embedding();
        TransformersEmbeddingModel model = new TransformersEmbeddingModel(MetadataMode.NONE);
        if (cfg.modelUri() != null && !cfg.modelUri().isBlank()) {
            model.setModelResource(cfg.modelUri());
        }
        if (cfg.tokenizerUri() != null && !cfg.tokenizerUri().isBlank()) {
            model.setTokenizerResource(cfg.tokenizerUri());
        }
        model.setResourceCacheDirectory(cfg.cacheDir());
        // MiniLM was trained on 256 word pieces; longer inputs are truncated. Padding makes batches rectangular.
        model.setTokenizerOptions(Map.of(
                "padding", "true",
                "truncation", "true",
                "maxLength", String.valueOf(cfg.maxTokens())));
        return model;
    }
}
