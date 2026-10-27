package dev.codementor.agent;

import dev.codementor.guardrails.CitationValidator;
import dev.codementor.ingestion.Repo;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

// The agent's toolbox for ONE run, bound to one repository (the model never chooses which repo to read).
// Spring AI turns each @Tool method into a JSON-schema tool definition the model can call by name.
// Every call records the evidence it revealed, used afterwards to validate the answer's citations.
public class AgentTools {

    private final Repo repo;
    private final CodeToolService tools;
    private final int readFileMaxLines;
    private final List<CitationValidator.Evidence> evidence = new CopyOnWriteArrayList<>();

    // Creates a toolbox for one repository.
    public AgentTools(Repo repo, CodeToolService tools, int readFileMaxLines) {
        this.repo = repo;
        this.tools = tools;
        this.readFileMaxLines = readFileMaxLines;
    }

    // Everything the tools showed the model during this run.
    public List<CitationValidator.Evidence> evidence() {
        return List.copyOf(evidence);
    }

    // Tool: hybrid semantic + keyword code search.
    @Tool(resultConverter = PlainTextResultConverter.class, description = "Search the repository with hybrid semantic and keyword search. Returns the most relevant "
            + "code/doc chunks with file paths, line ranges and numbered snippets.")
    public String searchCode(
            @ToolParam(description = "Natural-language or identifier query, e.g. 'JWT signature validation'") String query,
            @ToolParam(description = "Optional language filter, e.g. 'java'", required = false) String language,
            @ToolParam(description = "Optional path prefix filter, e.g. 'src/main/'", required = false) String pathPrefix) {
        return record(tools.searchCode(repo, query, language, pathPrefix));
    }

    // Tool: read exact lines of a file.
    @Tool(resultConverter = PlainTextResultConverter.class, description = "Read lines of a file in the repository (1-based, inclusive). Use after searchCode to see full context.")
    public String readFile(
            @ToolParam(description = "Repository-relative file path") String path,
            @ToolParam(description = "First line to read (default 1)", required = false) Integer startLine,
            @ToolParam(description = "Last line to read (default startLine+150)", required = false) Integer endLine) {
        return record(tools.readFile(repo, path, startLine, endLine, readFileMaxLines));
    }

    // Tool: find usages of an identifier.
    @Tool(resultConverter = PlainTextResultConverter.class, description = "Find whole-word occurrences of a class, method, field or config key across the repository.")
    public String grepSymbol(@ToolParam(description = "Identifier, e.g. 'validateToken' or 'JwtDecoder'") String name) {
        return record(tools.grepSymbol(repo, name));
    }

    // Tool: list a directory.
    @Tool(resultConverter = PlainTextResultConverter.class, description = "List the immediate sub-directories and files of a directory ('' for the repository root).")
    public String listDirectory(@ToolParam(description = "Directory path, '' for root", required = false) String path) {
        return record(tools.listDirectory(repo, path));
    }

    // Tool: commit history of a path.
    @Tool(resultConverter = PlainTextResultConverter.class, description = "Show recent git commits that touched a path (GitHub repositories only).")
    public String gitLog(@ToolParam(description = "File or directory path; '' for the whole repository", required = false) String path) {
        return record(tools.gitLog(repo, path));
    }

    // Tool: map a stack trace to source code.
    @Tool(resultConverter = PlainTextResultConverter.class, description = "Parse a Java/JVM stack trace and show the repository code at each frame that belongs to this repository.")
    public String explainStackTrace(@ToolParam(description = "The full stack trace text") String stackTrace) {
        return record(tools.explainStackTrace(repo, stackTrace));
    }

    // Stores evidence and returns the text for the model.
    private String record(CodeToolService.ToolResult result) {
        evidence.addAll(result.evidence());
        return result.text();
    }
}
