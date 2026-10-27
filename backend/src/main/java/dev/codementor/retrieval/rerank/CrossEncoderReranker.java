package dev.codementor.retrieval.rerank;

import ai.djl.huggingface.tokenizers.Encoding;
import ai.djl.huggingface.tokenizers.HuggingFaceTokenizer;
import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import dev.codementor.config.AppProperties;
import dev.codementor.ingestion.chunk.Chunk;
import dev.codementor.retrieval.RetrievedChunk;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.stereotype.Component;

// Local cross-encoder re-ranker: cross-encoder/ms-marco-MiniLM-L6-v2 (ONNX) run with ONNX Runtime in the JVM.
//
// Bi-encoder (embeddings) vs cross-encoder: the embedding model encodes query and chunk SEPARATELY, so it can
// pre-compute chunk vectors (fast, scalable, but coarse). A cross-encoder reads "[CLS] query [SEP] chunk [SEP]"
// TOGETHER, so attention can compare every query token with every chunk token -> much better precision, but it
// must run once per (query, candidate) pair. Hence: retrieve 30 cheaply, cross-encode 30, keep 8.
// The model is loaded lazily on first use so the app starts fast and tests that never re-rank never load it.
@Component
public class CrossEncoderReranker implements Reranker, DisposableBean {

    private static final int MAX_PASSAGE_CHARS = 2000;

    private final AppProperties.CrossEncoder config;
    private volatile OrtSession session;
    private volatile HuggingFaceTokenizer tokenizer;
    private OrtEnvironment environment;

    // Reads model location and batch settings from app.retrieval.cross-encoder.
    public CrossEncoderReranker(AppProperties props) {
        this.config = props.retrieval().crossEncoder();
    }

    // Config name.
    @Override
    public String name() {
        return "cross-encoder";
    }

    // Scores every (query, candidate) pair and returns the topN highest.
    @Override
    public List<RetrievedChunk> rerank(String query, List<RetrievedChunk> candidates, int topN) {
        if (candidates.isEmpty()) {
            return candidates;
        }
        ensureLoaded();
        float[] scores = new float[candidates.size()];
        int batch = Math.max(1, config.batchSize());
        try {
            for (int from = 0; from < candidates.size(); from += batch) {
                int to = Math.min(candidates.size(), from + batch);
                float[] batchScores = score(query, candidates.subList(from, to));
                System.arraycopy(batchScores, 0, scores, from, batchScores.length);
            }
        } catch (OrtException e) {
            throw new IllegalStateException("Cross-encoder inference failed", e);
        }
        List<RetrievedChunk> rescored = new ArrayList<>(candidates.size());
        for (int i = 0; i < candidates.size(); i++) {
            rescored.add(candidates.get(i).withScore(scores[i]));
        }
        rescored.sort(Comparator.comparingDouble(RetrievedChunk::score).reversed());
        return rescored.subList(0, Math.min(topN, rescored.size()));
    }

    // Runs one padded batch through the model and returns the relevance logit of each pair.
    private float[] score(String query, List<RetrievedChunk> batch) throws OrtException {
        List<Encoding> encodings = new ArrayList<>(batch.size());
        int maxLen = 0;
        for (RetrievedChunk c : batch) {
            Encoding e = tokenizer.encode(query, passage(c));
            encodings.add(e);
            maxLen = Math.max(maxLen, e.getIds().length);
        }
        long[][] ids = new long[batch.size()][maxLen];
        long[][] mask = new long[batch.size()][maxLen];
        long[][] types = new long[batch.size()][maxLen];
        for (int i = 0; i < encodings.size(); i++) {
            Encoding e = encodings.get(i);
            System.arraycopy(e.getIds(), 0, ids[i], 0, e.getIds().length);
            System.arraycopy(e.getAttentionMask(), 0, mask[i], 0, e.getAttentionMask().length);
            System.arraycopy(e.getTypeIds(), 0, types[i], 0, e.getTypeIds().length);
        }
        Set<String> inputNames = session.getInputNames();
        Map<String, OnnxTensor> inputs = new HashMap<>();
        try {
            inputs.put("input_ids", OnnxTensor.createTensor(environment, ids));
            inputs.put("attention_mask", OnnxTensor.createTensor(environment, mask));
            if (inputNames.contains("token_type_ids")) {
                inputs.put("token_type_ids", OnnxTensor.createTensor(environment, types));
            }
            try (OrtSession.Result result = session.run(inputs)) {
                float[][] logits = (float[][]) result.get(0).getValue();
                float[] out = new float[logits.length];
                for (int i = 0; i < logits.length; i++) {
                    out[i] = logits[i][0];
                }
                return out;
            }
        } finally {
            inputs.values().forEach(OnnxTensor::close);
        }
    }

    // Text shown to the cross-encoder: the same compact label used for embeddings plus (truncated) content.
    private static String passage(RetrievedChunk c) {
        String text = Chunk.compactLabel(c.symbol(), c.path()) + "\n" + c.content();
        return text.length() > MAX_PASSAGE_CHARS ? text.substring(0, MAX_PASSAGE_CHARS) : text;
    }

    // Loads tokenizer + ONNX session once (double-checked locking on a volatile field).
    private void ensureLoaded() {
        if (session != null) {
            return;
        }
        synchronized (this) {
            if (session != null) {
                return;
            }
            try {
                Path model = ModelFiles.ensure(config.modelUri(), config.cacheDir(), ModelFiles.cacheName("cross-encoder", config.modelUri()));
                Path tokenizerFile = ModelFiles.ensure(config.tokenizerUri(), config.cacheDir(),
                        ModelFiles.cacheName("cross-encoder-tokenizer", config.tokenizerUri()));
                this.tokenizer = HuggingFaceTokenizer.newInstance(tokenizerFile, Map.of(
                        "truncation", "true",
                        "padding", "false",
                        "maxLength", String.valueOf(config.maxLength())));
                this.environment = OrtEnvironment.getEnvironment();
                this.session = environment.createSession(model.toString(), new OrtSession.SessionOptions());
            } catch (IOException | OrtException e) {
                throw new IllegalStateException("Could not load cross-encoder model", e);
            }
        }
    }

    // Releases native resources on shutdown.
    @Override
    public void destroy() throws OrtException {
        if (session != null) {
            session.close();
        }
        if (tokenizer != null) {
            tokenizer.close();
        }
    }
}
