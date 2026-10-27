package dev.codementor.retrieval;

import java.util.regex.Pattern;

// Optional metadata filters applied inside the SQL of both vector and keyword search.
public record SearchFilters(String language, String pathPrefix) {

    private static final Pattern LANGUAGE = Pattern.compile("[a-z0-9+#-]{1,32}");
    private static final Pattern PATH_PREFIX = Pattern.compile("[A-Za-z0-9_./@+-]{1,300}");

    public static final SearchFilters NONE = new SearchFilters(null, null);

    // Validates filter values so they can never be used for injection or path tricks.
    public SearchFilters {
        if (language != null && language.isBlank()) {
            language = null;
        }
        if (pathPrefix != null && pathPrefix.isBlank()) {
            pathPrefix = null;
        }
        if (language != null && !LANGUAGE.matcher(language).matches()) {
            throw new IllegalArgumentException("Invalid language filter");
        }
        if (pathPrefix != null && (!PATH_PREFIX.matcher(pathPrefix).matches() || pathPrefix.contains(".."))) {
            throw new IllegalArgumentException("Invalid path prefix filter");
        }
    }

    // LIKE pattern for the path prefix with %, _ and \ escaped.
    public String likePattern() {
        if (pathPrefix == null) {
            return null;
        }
        String prefix = pathPrefix.startsWith("/") ? pathPrefix.substring(1) : pathPrefix;
        return prefix.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
    }
}
