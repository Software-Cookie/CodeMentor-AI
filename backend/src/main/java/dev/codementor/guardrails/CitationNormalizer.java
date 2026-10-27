package dev.codementor.guardrails;

import dev.codementor.retrieval.RetrievedChunk;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

// Repairs citation formats that small models commonly produce instead of [path:Lx-Ly]:
//   [source id="3":L10-L20]   [source n="3"]   [source 3]   [Source 3, L10-L20]
// "3" refers to the 1-based position of the source in the prompt, so we can map it back to the real path.
// Runs BEFORE validation; anything it cannot map is left alone (and then fails validation if it is fake).
public final class CitationNormalizer {

    private static final Pattern SOURCE_REF = Pattern.compile(
            "\\[\\s*source\\s*(?:(?:id|n)\\s*=\\s*)?\"?(\\d{1,3})\"?\\s*(?:[:,]\\s*L?(\\d+)(?:\\s*-\\s*L?(\\d+))?)?\\s*\\]",
            Pattern.CASE_INSENSITIVE);

    private CitationNormalizer() {
    }

    // Rewrites [source N(:Lx-Ly)] references using the ordered list of sources that was shown to the model.
    public static String normalize(String answer, List<RetrievedChunk> sourcesInPromptOrder) {
        if (answer == null || sourcesInPromptOrder.isEmpty()) {
            return answer;
        }
        Matcher m = SOURCE_REF.matcher(answer);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            int index = Integer.parseInt(m.group(1)) - 1;
            if (index < 0 || index >= sourcesInPromptOrder.size()) {
                m.appendReplacement(out, Matcher.quoteReplacement(m.group()));
                continue;
            }
            RetrievedChunk c = sourcesInPromptOrder.get(index);
            int start = c.startLine();
            int end = c.endLine();
            if (m.group(2) != null) {
                start = Integer.parseInt(m.group(2));
                end = m.group(3) == null ? start : Integer.parseInt(m.group(3));
            }
            m.appendReplacement(out, Matcher.quoteReplacement("[" + c.path() + ":L" + start + "-L" + end + "]"));
        }
        m.appendTail(out);
        return out.toString();
    }
}
