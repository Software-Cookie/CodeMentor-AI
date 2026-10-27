package dev.codementor.guardrails;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

// Output guardrail against hallucinated sources: every [path:Lx-Ly] in the answer must overlap a line range that
// was actually shown to the model (retrieved chunks, or files/lines returned by agent tools).
// Invalid citations are replaced in the answer with "[unverified citation]" so users never see a fake source.
public final class CitationValidator {

    // Matches [path:L10-L42], [path:L10-42] and [path:L10].
    private static final Pattern CITATION = Pattern.compile("\\[([A-Za-z0-9_./@+\\- ]+?):L(\\d+)(?:\\s*-\\s*L?(\\d+))?\\]");

    // A line range of evidence that the model saw.
    public record Evidence(String path, int startLine, int endLine) {
    }

    // Validation result: all citations found and the sanitised answer.
    public record Result(List<Citation> citations, String sanitizedAnswer, int invalidCount) {
    }

    private CitationValidator() {
    }

    // Extracts citations, checks each against the evidence, and rewrites invalid ones.
    public static Result validate(String answer, List<Evidence> evidence) {
        if (answer == null) {
            return new Result(List.of(), "", 0);
        }
        Map<String, Citation> unique = new LinkedHashMap<>();
        Matcher m = CITATION.matcher(answer);
        StringBuilder out = new StringBuilder();
        int invalid = 0;
        while (m.find()) {
            String path = m.group(1).strip();
            int start = Integer.parseInt(m.group(2));
            int end = m.group(3) == null ? start : Integer.parseInt(m.group(3));
            if (end < start) {
                int t = start;
                start = end;
                end = t;
            }
            boolean ok = isSupported(path, start, end, evidence);
            if (!ok) {
                invalid++;
            }
            unique.putIfAbsent(m.group(), new Citation(m.group(), path, start, end, ok));
            m.appendReplacement(out, Matcher.quoteReplacement(ok ? m.group() : "[unverified citation]"));
        }
        m.appendTail(out);
        return new Result(new ArrayList<>(unique.values()), out.toString(), invalid);
    }

    // True if some evidence range of the same file overlaps the cited range.
    static boolean isSupported(String path, int start, int end, List<Evidence> evidence) {
        for (Evidence e : evidence) {
            if (samePath(path, e.path()) && start <= e.endLine() && end >= e.startLine()) {
                return true;
            }
        }
        return false;
    }

    // Exact match, or the model shortened the path to a unique suffix (e.g. "owner/OwnerController.java").
    private static boolean samePath(String cited, String actual) {
        String c = cited.startsWith("/") ? cited.substring(1) : cited;
        return actual.equals(c) || actual.endsWith("/" + c);
    }
}
