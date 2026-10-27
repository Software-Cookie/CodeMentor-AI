package dev.codementor.retrieval;

import com.fasterxml.jackson.databind.JsonNode;
import dev.codementor.common.LlmJson;
import dev.codementor.llm.ModelRouter;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.stereotype.Component;

// Multi-query rewriting: asks the LLM for 2-3 alternative search queries (synonyms, likely class/method names),
// because users rarely phrase questions with the identifiers that appear in the code.
// The original question is always kept first; if the LLM fails we just search with the original.
@Component
public class QueryRewriter {

    private static final Logger log = LoggerFactory.getLogger(QueryRewriter.class);

    private static final String SYSTEM = """
            You turn a developer's question about a code repository into search queries for a code search engine.
            Return ONLY a JSON array of strings, no prose. Each query should be short (3-12 words) and include
            likely identifiers (class names, method names, config keys, annotations) and synonyms.
            """;

    private final ModelRouter router;

    // Uses the router directly (no RAG advisor needed for this small call).
    public QueryRewriter(ModelRouter router) {
        this.router = router;
    }

    // Returns [original, rewrite1, ..., rewriteN] with duplicates removed.
    public List<String> rewrite(String question, int count) {
        Set<String> queries = new LinkedHashSet<>();
        queries.add(question);
        if (count <= 0) {
            return new ArrayList<>(queries);
        }
        try {
            String user = "Question: " + question + "\nReturn a JSON array with exactly " + count + " search queries.";
            String text = router.call(new Prompt(List.of(new SystemMessage(SYSTEM), new UserMessage(user))))
                    .getResult().getOutput().getText();
            parse(text, count).forEach(queries::add);
        } catch (RuntimeException e) {
            log.info("Query rewriting failed, using original question only: {}", e.getMessage());
        }
        return new ArrayList<>(queries);
    }

    // Extracts up to `count` non-empty query strings from the model output.
    public static List<String> parse(String text, int count) {
        List<String> result = new ArrayList<>();
        JsonNode node = LlmJson.extract(text).orElse(null);
        if (node == null) {
            return result;
        }
        if (node.isObject() && node.has("queries")) {
            node = node.get("queries");
        }
        if (!node.isArray()) {
            return result;
        }
        Set<String> seen = new LinkedHashSet<>();
        for (JsonNode item : node) {
            if (item.isTextual()) {
                String q = item.asText().strip();
                if (!q.isEmpty() && q.length() <= 200 && seen.add(q.toLowerCase(Locale.ROOT))) {
                    result.add(q);
                }
            }
            if (result.size() >= count) {
                break;
            }
        }
        return result;
    }
}
