package dev.codementor.support;

import dev.codementor.retrieval.IdentifierTokenizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;

// Deterministic test embedding model ("feature hashing"): each word and identifier part is hashed to one of
// 384 dimensions with a +/- sign, then the vector is L2-normalised. Texts sharing words get similar vectors,
// which is enough to exercise pgvector search in integration tests without downloading an ONNX model.
public class HashingEmbeddingModel implements EmbeddingModel {

    private static final Pattern WORD = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final int DIMS = 384;

    // Embeds every input text.
    @Override
    public EmbeddingResponse call(EmbeddingRequest request) {
        List<Embedding> out = new ArrayList<>();
        List<String> inputs = request.getInstructions();
        for (int i = 0; i < inputs.size(); i++) {
            out.add(new Embedding(vector(inputs.get(i)), i));
        }
        return new EmbeddingResponse(out);
    }

    // Embeds a document's text.
    @Override
    public float[] embed(Document document) {
        return vector(document.getText());
    }

    // Vector size.
    @Override
    public int dimensions() {
        return DIMS;
    }

    // Hashes words (and split identifier parts) into a signed bag-of-words vector.
    static float[] vector(String text) {
        float[] v = new float[DIMS];
        Matcher m = WORD.matcher(text == null ? "" : text);
        while (m.find()) {
            add(v, m.group().toLowerCase(Locale.ROOT));
            for (String part : IdentifierTokenizer.splitIdentifier(m.group())) {
                add(v, part);
            }
        }
        double norm = 0;
        for (float f : v) {
            norm += f * f;
        }
        if (norm == 0) {
            v[0] = 1;
            return v;
        }
        float inv = (float) (1 / Math.sqrt(norm));
        for (int i = 0; i < DIMS; i++) {
            v[i] *= inv;
        }
        return v;
    }

    // Adds one token's signed contribution.
    private static void add(float[] v, String token) {
        int h = token.hashCode();
        v[Math.floorMod(h, DIMS)] += (h & 1) == 0 ? 1f : -1f;
    }
}
