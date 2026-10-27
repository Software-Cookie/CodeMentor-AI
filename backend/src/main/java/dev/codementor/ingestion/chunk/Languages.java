package dev.codementor.ingestion.chunk;

import java.util.Locale;
import java.util.Map;
import java.util.Set;

// Maps file names/extensions to a language tag and decides which files are worth indexing.
public final class Languages {

    private static final Map<String, String> BY_EXTENSION = Map.ofEntries(
            Map.entry("java", "java"), Map.entry("kt", "kotlin"), Map.entry("kts", "kotlin"),
            Map.entry("groovy", "groovy"), Map.entry("gradle", "groovy"), Map.entry("scala", "scala"),
            Map.entry("py", "python"), Map.entry("js", "javascript"), Map.entry("mjs", "javascript"),
            Map.entry("cjs", "javascript"), Map.entry("jsx", "javascript"), Map.entry("ts", "typescript"),
            Map.entry("tsx", "typescript"), Map.entry("vue", "vue"), Map.entry("svelte", "svelte"),
            Map.entry("go", "go"), Map.entry("rs", "rust"), Map.entry("c", "c"), Map.entry("h", "c"),
            Map.entry("cpp", "cpp"), Map.entry("cc", "cpp"), Map.entry("cxx", "cpp"), Map.entry("hpp", "cpp"),
            Map.entry("cs", "csharp"), Map.entry("rb", "ruby"), Map.entry("php", "php"), Map.entry("swift", "swift"),
            Map.entry("sql", "sql"), Map.entry("sh", "shell"), Map.entry("bash", "shell"), Map.entry("ps1", "powershell"),
            Map.entry("yaml", "yaml"), Map.entry("yml", "yaml"), Map.entry("json", "json"), Map.entry("xml", "xml"),
            Map.entry("html", "html"), Map.entry("htm", "html"), Map.entry("css", "css"), Map.entry("scss", "css"),
            Map.entry("properties", "properties"), Map.entry("toml", "toml"), Map.entry("proto", "proto"),
            Map.entry("graphql", "graphql"), Map.entry("md", "markdown"), Map.entry("markdown", "markdown"),
            Map.entry("mdx", "markdown"), Map.entry("txt", "text"), Map.entry("rst", "text"), Map.entry("adoc", "text"));

    private static final Map<String, String> BY_FILENAME = Map.of(
            "dockerfile", "dockerfile", "makefile", "makefile", "jenkinsfile", "groovy");

    private static final Set<String> SKIP_FILENAMES = Set.of(
            "package-lock.json", "yarn.lock", "pnpm-lock.yaml", "gradle-wrapper.properties", "composer.lock", "cargo.lock");

    private Languages() {
    }

    // Language tag for a repository path, or null when the file should not be indexed.
    public static String detect(String path) {
        String name = path.substring(path.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
        if (SKIP_FILENAMES.contains(name) || name.endsWith(".min.js") || name.endsWith(".min.css")) {
            return null;
        }
        String byName = BY_FILENAME.get(name);
        if (byName != null) {
            return byName;
        }
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) {
            return null;
        }
        return BY_EXTENSION.get(name.substring(dot + 1));
    }

    // Documents use the heading-aware chunker; everything else is treated as code.
    public static boolean isDocument(String language) {
        return "markdown".equals(language) || "text".equals(language) || "pdf".equals(language) || "docx".equals(language);
    }
}
