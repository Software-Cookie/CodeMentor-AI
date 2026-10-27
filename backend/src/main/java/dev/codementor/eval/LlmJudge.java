package dev.codementor.eval;

import com.fasterxml.jackson.databind.JsonNode;
import dev.codementor.common.LlmJson;
import dev.codementor.llm.ModelRouter;
import java.util.List;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.stereotype.Component;

// LLM-as-judge with a FIXED rubric and JSON output, so scores are comparable across runs and models.
//   faithfulness: are the answer's claims supported by the retrieved context?  (hallucination check)
//   relevance   : does the answer address the question (compared with the reference answer)?
// Scores 1..5 are normalised to 0..1 as (s - 1) / 4. Known biases (verbosity, self-preference) are reduced by
// the rubric, temperature 0-ish provider settings, and by using a different model family as judge when possible.
@Component
public class LlmJudge {

    static final String RUBRIC = """
            You are a strict evaluator of answers from a code question-answering system.
            Score two criteria from 1 to 5:
            FAITHFULNESS - are ALL claims in the ANSWER supported by the CONTEXT?
              5 = every claim supported; 4 = one minor unsupported detail; 3 = several unsupported claims;
              2 = mostly unsupported; 1 = contradicts the context or invents facts.
              An answer that honestly says it does not know scores 5.
            RELEVANCE - does the ANSWER address the QUESTION? Use the REFERENCE as the expected content.
              5 = fully answers; 4 = mostly; 3 = partially; 2 = barely; 1 = not at all.
            Return ONLY JSON: {"faithfulness": <1-5>, "relevance": <1-5>, "reason": "<one short sentence>"}
            """;

    private final ModelRouter router;

    // Scores (0..1) for one answer, plus the judge's reason.
    public record Verdict(double faithfulness, double relevance, String reason) {
    }

    // Uses the router (any configured provider).
    public LlmJudge(ModelRouter router) {
        this.router = router;
    }

    // Judges one answer; unparseable judge output yields null so it is excluded rather than miscounted.
    public Verdict judge(String question, String context, String answer, String reference) {
        String user = "QUESTION:\n" + question + "\n\nREFERENCE:\n" + reference + "\n\nCONTEXT:\n" + truncate(context, 6_000)
                + "\n\nANSWER:\n" + answer;
        String text = router.call(new Prompt(List.of(new SystemMessage(RUBRIC), new UserMessage(user))))
                .getResult().getOutput().getText();
        return parse(text);
    }

    // Parses and normalises the judge's JSON.
    static Verdict parse(String text) {
        JsonNode node = LlmJson.extract(text).orElse(null);
        if (node == null || !node.has("faithfulness") || !node.has("relevance")) {
            return null;
        }
        double f = clamp(node.get("faithfulness").asDouble());
        double r = clamp(node.get("relevance").asDouble());
        return new Verdict((f - 1) / 4.0, (r - 1) / 4.0, node.path("reason").asText(""));
    }

    // Keeps a 1..5 score in range.
    private static double clamp(double v) {
        return Math.max(1, Math.min(5, v));
    }

    // Limits the context size sent to the judge (6,000 chars ~ 1,500 tokens keeps a 4k-token local judge in budget).
    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }
}
