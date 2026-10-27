package dev.codementor.common;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Optional;
import java.util.regex.Pattern;

// Robust JSON extraction from LLM output.
// Small models often wrap JSON in ```json fences, add prose, or emit <think> blocks; this finds the JSON payload.
public final class LlmJson {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern THINK = Pattern.compile("(?s)<think>.*?</think>");
    private static final Pattern FENCE = Pattern.compile("(?s)```(?:json)?\\s*(.*?)```");

    private LlmJson() {
    }

    // Removes reasoning blocks (<think>...</think>) that some models (e.g. Qwen3) emit before the answer.
    public static String stripThinking(String text) {
        if (text == null) {
            return "";
        }
        return THINK.matcher(text).replaceAll("").strip();
    }

    // Parses the first JSON object/array found in the text; empty if none parses.
    public static Optional<JsonNode> extract(String text) {
        String cleaned = stripThinking(text);
        var fence = FENCE.matcher(cleaned);
        if (fence.find()) {
            Optional<JsonNode> fenced = tryParse(fence.group(1).strip());
            if (fenced.isPresent()) {
                return fenced;
            }
        }
        Optional<JsonNode> whole = tryParse(cleaned);
        if (whole.isPresent()) {
            return whole;
        }
        for (char open : new char[] {'{', '['}) {
            char close = open == '{' ? '}' : ']';
            int start = cleaned.indexOf(open);
            int end = cleaned.lastIndexOf(close);
            if (start >= 0 && end > start) {
                Optional<JsonNode> sub = tryParse(cleaned.substring(start, end + 1));
                if (sub.isPresent()) {
                    return sub;
                }
            }
        }
        return Optional.empty();
    }

    // Attempts to parse a candidate string as JSON.
    private static Optional<JsonNode> tryParse(String candidate) {
        if (candidate.isEmpty()) {
            return Optional.empty();
        }
        try {
            JsonNode node = MAPPER.readTree(candidate);
            return node != null && (node.isObject() || node.isArray()) ? Optional.of(node) : Optional.empty();
        } catch (Exception e) {
            return Optional.empty();
        }
    }
}
