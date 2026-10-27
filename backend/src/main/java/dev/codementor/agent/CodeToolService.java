package dev.codementor.agent;

import dev.codementor.guardrails.CitationValidator;
import dev.codementor.ingestion.Repo;
import dev.codementor.ingestion.SourceFileRepository;
import dev.codementor.ingestion.chunk.SourceLines;
import dev.codementor.ingestion.github.GitHubClient;
import dev.codementor.retrieval.RetrievalPipeline;
import dev.codementor.retrieval.RetrievalResult;
import dev.codementor.retrieval.RetrievedChunk;
import dev.codementor.retrieval.SearchFilters;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

// The implementation behind every agent and MCP tool. Each method returns LLM-friendly text plus the evidence
// (file + line ranges) it revealed, which later validates the citations in the agent's final answer.
// Security: tools are READ-ONLY and only read rows of source_file for the given repository (sandboxed).
@Service
public class CodeToolService {

    private static final Pattern SAFE_PATH = Pattern.compile("[A-Za-z0-9_./@+ -]{0,300}");
    private static final Pattern SYMBOL = Pattern.compile("[A-Za-z_$][A-Za-z0-9_$.]{1,100}");
    private static final Pattern FRAME = Pattern.compile("at\\s+([\\w$.]+)\\.([\\w$<>]+)\\(([\\w$]+\\.(?:java|kt|scala|groovy)):(\\d+)\\)");
    private static final int SEARCH_RESULTS = 6;
    private static final int SNIPPET_LINES = 25;
    private static final int MAX_GREP_MATCHES = 30;

    private final RetrievalPipeline retrieval;
    private final SourceFileRepository files;
    private final GitHubClient github;

    // Tool output plus the line ranges it exposed.
    public record ToolResult(String text, List<CitationValidator.Evidence> evidence) {
    }

    // Collaborators are injected.
    public CodeToolService(RetrievalPipeline retrieval, SourceFileRepository files, GitHubClient github) {
        this.retrieval = retrieval;
        this.files = files;
        this.github = github;
    }

    // Hybrid search (vector + keyword + RRF + rerank) returning the top chunks with numbered snippets.
    public ToolResult searchCode(Repo repo, String query, String language, String pathPrefix) {
        if (query == null || query.isBlank()) {
            return new ToolResult("ERROR: query must not be empty", List.of());
        }
        RetrievalResult result = retrieval.retrieve(repo.id(), query, new SearchFilters(language, pathPrefix),
                retrieval.defaultStrategy(), SEARCH_RESULTS, false);
        if (result.isEmpty()) {
            return new ToolResult("No results for: " + query, List.of());
        }
        StringBuilder sb = new StringBuilder();
        List<CitationValidator.Evidence> evidence = new ArrayList<>();
        int i = 1;
        for (RetrievedChunk c : result.chunks()) {
            sb.append(i++).append(". ").append(c.path()).append(":L").append(c.startLine()).append("-L").append(c.endLine());
            if (c.symbol() != null) {
                sb.append("  (").append(c.symbol()).append(')');
            }
            sb.append('\n');
            String[] lines = c.content().split("\n", -1);
            int shown = Math.min(lines.length, SNIPPET_LINES);
            boolean numbered = "TYPE".equals(c.kind());
            for (int l = 0; l < shown; l++) {
                sb.append(numbered ? "" : (c.startLine() + l) + "| ").append(lines[l]).append('\n');
            }
            if (lines.length > shown) {
                sb.append("   ... (").append(lines.length - shown).append(" more lines; use readFile)\n");
            }
            int shownEnd = numbered ? c.endLine() : c.startLine() + shown - 1;
            evidence.add(new CitationValidator.Evidence(c.path(), c.startLine(), shownEnd));
        }
        return new ToolResult(sb.toString(), evidence);
    }

    // Exact lines of an ingested file (1-based, inclusive), capped at maxLines.
    public ToolResult readFile(Repo repo, String path, Integer startLine, Integer endLine, int maxLines) {
        String clean = cleanPath(path);
        if (clean == null) {
            return new ToolResult("ERROR: invalid path", List.of());
        }
        var file = files.find(repo.id(), clean).orElse(null);
        if (file == null) {
            List<String> candidates = files.findPathsBySuffix(repo.id(), clean, 5);
            if (candidates.size() == 1) {
                file = files.find(repo.id(), candidates.get(0)).orElse(null);
            } else if (!candidates.isEmpty()) {
                return new ToolResult("Ambiguous path; candidates:\n" + String.join("\n", candidates), List.of());
            }
        }
        if (file == null) {
            return new ToolResult("File not found in repository: " + clean, List.of());
        }
        String[] lines = SourceLines.split(file.content());
        int from = startLine == null || startLine < 1 ? 1 : startLine;
        int to = endLine == null || endLine < from ? Math.min(lines.length, from + maxLines - 1) : Math.min(endLine, lines.length);
        to = Math.min(to, from + maxLines - 1);
        if (from > lines.length) {
            return new ToolResult("File has only " + lines.length + " lines", List.of());
        }
        StringBuilder sb = new StringBuilder(file.path()).append(" (lines ").append(from).append('-').append(to)
                .append(" of ").append(lines.length).append(")\n");
        for (int ln = from; ln <= to; ln++) {
            sb.append(ln).append("| ").append(lines[ln - 1]).append('\n');
        }
        return new ToolResult(sb.toString(), List.of(new CitationValidator.Evidence(file.path(), from, to)));
    }

    // Finds whole-word occurrences of an identifier across the repository.
    public ToolResult grepSymbol(Repo repo, String name) {
        if (name == null || !SYMBOL.matcher(name).matches()) {
            return new ToolResult("ERROR: symbol must be an identifier (letters, digits, _, $, .)", List.of());
        }
        Pattern word = Pattern.compile("(?<![A-Za-z0-9_$])" + Pattern.quote(name) + "(?![A-Za-z0-9_$])");
        StringBuilder sb = new StringBuilder();
        List<CitationValidator.Evidence> evidence = new ArrayList<>();
        int matches = 0;
        for (var file : files.containing(repo.id(), name, 50)) {
            String[] lines = SourceLines.split(file.content());
            for (int i = 0; i < lines.length && matches < MAX_GREP_MATCHES; i++) {
                if (word.matcher(lines[i]).find()) {
                    sb.append(file.path()).append(":L").append(i + 1).append(": ").append(lines[i].strip()).append('\n');
                    evidence.add(new CitationValidator.Evidence(file.path(), i + 1, i + 1));
                    matches++;
                }
            }
            if (matches >= MAX_GREP_MATCHES) {
                sb.append("... (truncated at ").append(MAX_GREP_MATCHES).append(" matches)\n");
                break;
            }
        }
        return new ToolResult(matches == 0 ? "No occurrences of " + name : sb.toString(), evidence);
    }

    // Immediate children (directories with file counts, then files) of a directory.
    public ToolResult listDirectory(Repo repo, String path) {
        String clean = path == null ? "" : cleanPath(path);
        if (clean == null) {
            return new ToolResult("ERROR: invalid path", List.of());
        }
        String prefix = clean.isEmpty() || clean.endsWith("/") ? clean : clean + "/";
        if (prefix.equals("/")) {
            prefix = "";
        }
        Map<String, Integer> dirs = new TreeMap<>();
        Set<String> filesHere = new LinkedHashSet<>();
        for (String p : files.listPaths(repo.id(), prefix)) {
            String rest = p.substring(prefix.length());
            int slash = rest.indexOf('/');
            if (slash >= 0) {
                dirs.merge(rest.substring(0, slash) + "/", 1, Integer::sum);
            } else {
                filesHere.add(rest);
            }
        }
        if (dirs.isEmpty() && filesHere.isEmpty()) {
            return new ToolResult("No files under '" + prefix + "'", List.of());
        }
        StringBuilder sb = new StringBuilder("Contents of '").append(prefix.isEmpty() ? "/" : prefix).append("':\n");
        dirs.forEach((d, n) -> sb.append("  [dir]  ").append(d).append(" (").append(n).append(" files)\n"));
        filesHere.forEach(f -> sb.append("  [file] ").append(f).append('\n'));
        return new ToolResult(sb.toString(), List.of());
    }

    // Recent commits for a path (GitHub repositories only).
    public ToolResult gitLog(Repo repo, String path) {
        if (repo.source() != Repo.RepoSource.GITHUB) {
            return new ToolResult("gitLog is only available for GitHub repositories", List.of());
        }
        String clean = path == null ? "" : cleanPath(path);
        if (clean == null) {
            return new ToolResult("ERROR: invalid path", List.of());
        }
        try {
            List<GitHubClient.Commit> commits = github.commits(repo.githubOwner(), repo.githubName(), repo.commitSha(), clean, 10);
            if (commits.isEmpty()) {
                return new ToolResult("No commits found for " + (clean.isEmpty() ? "repository" : clean), List.of());
            }
            StringBuilder sb = new StringBuilder("Recent commits").append(clean.isEmpty() ? "" : " touching " + clean).append(":\n");
            for (GitHubClient.Commit c : commits) {
                sb.append(c.sha()).append("  ").append(c.date(), 0, Math.min(10, c.date().length())).append("  ")
                        .append(c.author()).append("  ").append(c.message()).append('\n');
            }
            return new ToolResult(sb.toString(), List.of());
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return new ToolResult("gitLog failed: " + e.getMessage(), List.of());
        }
    }

    // Parses a JVM stack trace and shows the repository code at each frame that belongs to this repo.
    public ToolResult explainStackTrace(Repo repo, String trace) {
        if (trace == null || trace.isBlank()) {
            return new ToolResult("ERROR: empty stack trace", List.of());
        }
        String text = trace.length() > 20_000 ? trace.substring(0, 20_000) : trace;
        String firstLine = text.strip().split("\n", 2)[0];
        StringBuilder sb = new StringBuilder("Exception: ").append(firstLine).append("\n\nFrames:\n");
        List<CitationValidator.Evidence> evidence = new ArrayList<>();
        Matcher m = FRAME.matcher(text);
        Set<String> seen = new LinkedHashSet<>();
        int shown = 0;
        while (m.find() && shown < 8) {
            String className = m.group(1);
            String method = m.group(2);
            String fileName = m.group(3);
            int line = Integer.parseInt(m.group(4));
            if (!seen.add(className + "#" + line)) {
                continue;
            }
            String outer = className.contains("$") ? className.substring(0, className.indexOf('$')) : className;
            String pkgPath = outer.contains(".") ? outer.substring(0, outer.lastIndexOf('.')).replace('.', '/') + "/" : "";
            List<String> paths = files.findPathsBySuffix(repo.id(), pkgPath + fileName, 1);
            sb.append("- ").append(className).append('.').append(method).append(" (").append(fileName).append(':').append(line).append(")");
            if (paths.isEmpty()) {
                sb.append("  -> not in this repository (library/framework frame)\n");
                continue;
            }
            shown++;
            var file = files.find(repo.id(), paths.get(0)).orElseThrow();
            String[] lines = SourceLines.split(file.content());
            int from = Math.max(1, line - 4);
            int to = Math.min(lines.length, line + 4);
            sb.append("  -> ").append(file.path()).append('\n');
            for (int ln = from; ln <= to; ln++) {
                sb.append(ln == line ? ">> " : "   ").append(ln).append("| ").append(lines[ln - 1]).append('\n');
            }
            evidence.add(new CitationValidator.Evidence(file.path(), from, to));
        }
        if (seen.isEmpty()) {
            sb.append("(no 'at package.Class.method(File.java:N)' frames found)\n");
        }
        return new ToolResult(sb.toString(), evidence);
    }

    // Normalises a user/LLM supplied path; returns null for traversal attempts or illegal characters.
    static String cleanPath(String path) {
        if (path == null) {
            return null;
        }
        String p = path.strip().replace('\\', '/');
        while (p.startsWith("./")) {
            p = p.substring(2);
        }
        if (p.startsWith("/")) {
            p = p.substring(1);
        }
        if (!SAFE_PATH.matcher(p).matches() || p.contains("..")) {
            return null;
        }
        return p;
    }
}
