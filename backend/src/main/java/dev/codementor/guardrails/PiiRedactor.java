package dev.codementor.guardrails;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

// Redacts personal data and secrets before text leaves our process (sent to an LLM) and before it is logged.
// Works line by line so line numbering is preserved (citations still point at the right lines).
// Phone numbers require separators or a +country prefix on purpose: bare digit runs in code (ids, constants,
// test fixtures) must not be destroyed.
public final class PiiRedactor {

    // A named regex and its replacement.
    record Rule(String type, Pattern pattern, String replacement) {
    }

    private static final List<Rule> SECRET_RULES = List.of(
            new Rule("aws_key", Pattern.compile("\\b(?:AKIA|ASIA)[0-9A-Z]{16}\\b"), "[REDACTED_AWS_KEY]"),
            new Rule("github_token", Pattern.compile("\\b(?:gh[pousr]_[A-Za-z0-9]{36,}|github_pat_[A-Za-z0-9_]{22,})\\b"), "[REDACTED_GITHUB_TOKEN]"),
            new Rule("google_key", Pattern.compile("\\bAIza[0-9A-Za-z_-]{35}\\b"), "[REDACTED_GOOGLE_KEY]"),
            new Rule("slack_token", Pattern.compile("\\bxox[baprs]-[A-Za-z0-9-]{10,}\\b"), "[REDACTED_SLACK_TOKEN]"),
            new Rule("llm_key", Pattern.compile("\\b(?:sk-[A-Za-z0-9_-]{20,}|gsk_[A-Za-z0-9]{20,})\\b"), "[REDACTED_API_KEY]"),
            new Rule("jwt", Pattern.compile("\\beyJ[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}\\b"), "[REDACTED_JWT]"),
            new Rule("bearer", Pattern.compile("(?i)\\bBearer\\s+[A-Za-z0-9._~+/=-]{16,}"), "Bearer [REDACTED]"),
            // Quoted literal assigned to a secret-looking name: apiKey = "abc123...", DB_PASSWORD: 'hunter22'
            new Rule("assignment_quoted", Pattern.compile(
                    "(?i)\\b([\\w.-]*(?:password|passwd|secret|api[_-]?key|access[_-]?key|auth[_-]?token|client[_-]?secret)[\\w.-]*\\s*[:=]\\s*)([\"'])([^\"'\\s]{8,})\\2"),
                    "$1$2[REDACTED_SECRET]$2"),
            // Config-file style "key=value" / "key: value" where the value is the rest of the line (properties, YAML, .env).
            // Code like `password = encoder.encode(raw);` is NOT matched because ; ( ) , are not allowed in the value.
            new Rule("assignment_config", Pattern.compile(
                    "(?i)^(\\s*[\\w.-]*(?:password|passwd|secret|api[_-]?key|access[_-]?key|auth[_-]?token|client[_-]?secret)[\\w.-]*\\s*[:=]\\s*)([^\\s\"'${}#;(),]{8,})\\s*$"),
                    "$1[REDACTED_SECRET]"));

    private static final List<Rule> PII_RULES = List.of(
            new Rule("email", Pattern.compile("\\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}\\b"), "[REDACTED_EMAIL]"),
            new Rule("phone", Pattern.compile("(?<![\\w.])(?:\\+\\d{1,3}[\\s.-]?\\(?\\d{1,4}\\)?[\\s.-]?\\d{3,4}[\\s.-]?\\d{3,4}|\\(\\d{3}\\)\\s?\\d{3}[\\s.-]\\d{4}|\\d{3}[\\s.-]\\d{3}[\\s.-]\\d{4})(?![\\w.])"),
                    "[REDACTED_PHONE]"));

    private static final Pattern PRIVATE_KEY_BEGIN = Pattern.compile("-----BEGIN [A-Z ]*PRIVATE KEY-----");
    private static final Pattern PRIVATE_KEY_END = Pattern.compile("-----END [A-Z ]*PRIVATE KEY-----");

    // Outcome: the redacted text and how many replacements happened.
    public record Result(String text, int redactions) {
    }

    private PiiRedactor() {
    }

    // Redacts secrets and PII (used for prompts and retrieved context).
    public static Result redact(String text) {
        return apply(text, true);
    }

    // Redacts secrets only (used by the log converter, where emails of the operator may be legitimate).
    public static String redactSecrets(String text) {
        return apply(text, false).text();
    }

    // Line-wise application of the rules; private-key blocks are replaced line for line.
    private static Result apply(String text, boolean includePii) {
        if (text == null || text.isEmpty()) {
            return new Result(text == null ? "" : text, 0);
        }
        String[] lines = text.split("\n", -1);
        int count = 0;
        boolean inKey = false;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (!inKey && PRIVATE_KEY_BEGIN.matcher(line).find()) {
                inKey = true;
            }
            if (inKey) {
                boolean end = PRIVATE_KEY_END.matcher(line).find();
                lines[i] = "[REDACTED_PRIVATE_KEY]";
                count++;
                if (end) {
                    inKey = false;
                }
                continue;
            }
            for (Rule rule : SECRET_RULES) {
                Matcher m = rule.pattern().matcher(line);
                if (m.find()) {
                    count += countMatches(rule.pattern(), line);
                    line = m.replaceAll(rule.replacement());
                }
            }
            if (includePii) {
                for (Rule rule : PII_RULES) {
                    Matcher m = rule.pattern().matcher(line);
                    if (m.find()) {
                        count += countMatches(rule.pattern(), line);
                        line = m.replaceAll(rule.replacement());
                    }
                }
            }
            lines[i] = line;
        }
        return new Result(String.join("\n", lines), count);
    }

    // Number of matches of a pattern in a line.
    private static int countMatches(Pattern p, String line) {
        int n = 0;
        Matcher m = p.matcher(line);
        while (m.find()) {
            n++;
        }
        return n;
    }
}
