package dev.codementor.retrieval;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

// Identifier-aware tokenisation for keyword search over code.
// Postgres' text search sees "validateJwtToken" as ONE word, so a question about "validate the jwt token"
// would never match it. We therefore index both the whole identifier and its parts:
//   validateJwtToken -> validatejwttoken + validate, jwt, token
//   MAX_RETRY_COUNT  -> max_retry_count + max, retry, count
//   HTTPServer       -> http, server
// The same splitting is applied to queries, so both sides speak the same vocabulary.
public final class IdentifierTokenizer {

    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]*");
    private static final Pattern CAMEL_OR_SNAKE = Pattern.compile("(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])|[_$]+");
    private static final int MAX_QUERY_TERMS = 32;

    // Common English and question words that carry no retrieval signal.
    private static final Set<String> STOPWORDS = Set.of(
            "a", "an", "and", "are", "as", "at", "be", "by", "can", "do", "does", "for", "from", "how", "i", "in",
            "is", "it", "its", "me", "of", "on", "or", "show", "that", "the", "this", "to", "was", "what", "when",
            "where", "which", "who", "why", "with", "you", "your", "there", "any", "all", "get", "tell", "explain",
            "find", "code", "file", "used", "use", "using", "about", "into", "we", "our", "my", "has", "have");

    private IdentifierTokenizer() {
    }

    // Splits one identifier into lowercase parts; returns an empty list when it has a single part.
    public static List<String> splitIdentifier(String identifier) {
        String[] parts = CAMEL_OR_SNAKE.split(identifier);
        List<String> out = new ArrayList<>();
        for (String p : parts) {
            if (p.length() >= 2) {
                out.add(p.toLowerCase(Locale.ROOT));
            }
        }
        return out.size() > 1 ? out : List.of();
    }

    // Text stored in chunk.search_text: original text plus the split parts of every compound identifier.
    public static String expandForIndex(String text) {
        Set<String> expansions = new LinkedHashSet<>();
        Matcher m = IDENTIFIER.matcher(text);
        while (m.find()) {
            expansions.addAll(splitIdentifier(m.group()));
        }
        return expansions.isEmpty() ? text : text + "\n" + String.join(" ", expansions);
    }

    // Distinct, lowercase query terms (whole identifiers + their parts) with stopwords removed.
    public static List<String> queryTerms(String query) {
        Set<String> terms = new LinkedHashSet<>();
        Matcher m = IDENTIFIER.matcher(query);
        while (m.find() && terms.size() < MAX_QUERY_TERMS) {
            String token = m.group();
            String lower = token.toLowerCase(Locale.ROOT).replace("$", "");
            if (lower.length() >= 2 && !STOPWORDS.contains(lower)) {
                terms.add(lower.replace("_", ""));
            }
            for (String part : splitIdentifier(token)) {
                if (!STOPWORDS.contains(part)) {
                    terms.add(part);
                }
            }
        }
        return new ArrayList<>(terms);
    }

    // Query terms reduced to [a-z0-9] so each one is safe to pass to to_tsquery() on its own.
    public static List<String> tsTerms(String query) {
        Set<String> safe = new LinkedHashSet<>();
        for (String term : queryTerms(query)) {
            String cleaned = term.replaceAll("[^a-z0-9]", "");
            if (cleaned.length() >= 2) {
                safe.add(cleaned);
            }
        }
        return new ArrayList<>(safe);
    }

    // Postgres to_tsquery() expression ORing all terms: "jwt | token | validate".
    // OR semantics make it behave like BM25 (partial matches still score) instead of requiring every word.
    public static String toTsQuery(String query) {
        return String.join(" | ", tsTerms(query));
    }
}
