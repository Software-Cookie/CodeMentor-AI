package dev.codementor.mcp;

import dev.codementor.agent.CodeToolService;
import dev.codementor.agent.PlainTextResultConverter;
import dev.codementor.config.AppProperties;
import dev.codementor.ingestion.Repo;
import dev.codementor.ingestion.RepoRepository;
import java.util.stream.Collectors;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

// The same code tools as the agent, exposed to external AI clients (Claude Code / Claude Desktop / Gemini CLI)
// through the Model Context Protocol. Because an MCP client may target any repository, each tool takes a
// `repo` argument ("owner/name"). Only GitHub repositories (public code) are reachable over MCP; private uploaded
// documents are never exposed. The endpoint itself requires a JWT with scope "mcp".
@Component
public class McpCodeTools {

    private final CodeToolService tools;
    private final RepoRepository repos;
    private final AppProperties.Agent agentCfg;

    // Collaborators are injected.
    public McpCodeTools(CodeToolService tools, RepoRepository repos, AppProperties props) {
        this.tools = tools;
        this.repos = repos;
        this.agentCfg = props.agent();
    }

    // Tool: which repositories can be queried.
    @Tool(resultConverter = PlainTextResultConverter.class, description = "List the GitHub repositories indexed in CodeMentor AI (use the 'owner/name' value as the repo argument).")
    public String listRepositories() {
        var list = repos.listReadyGithub();
        if (list.isEmpty()) {
            return "No repositories indexed yet.";
        }
        return list.stream().map(r -> r.githubSlug() + "  (" + r.fileCount() + " files, " + r.chunkCount() + " chunks, commit "
                + (r.commitSha() == null ? "?" : r.commitSha().substring(0, Math.min(7, r.commitSha().length()))) + ")")
                .distinct().collect(Collectors.joining("\n"));
    }

    // Tool: hybrid search.
    @Tool(resultConverter = PlainTextResultConverter.class, description = "Hybrid semantic + keyword search over an indexed repository. Returns chunks with path:line ranges.")
    public String searchCode(@ToolParam(description = "Repository as owner/name, e.g. spring-projects/spring-petclinic") String repo,
                             @ToolParam(description = "Search query") String query,
                             @ToolParam(description = "Optional language filter, e.g. java", required = false) String language,
                             @ToolParam(description = "Optional path prefix, e.g. src/main/", required = false) String pathPrefix) {
        return tools.searchCode(resolve(repo), query, language, pathPrefix).text();
    }

    // Tool: read lines of a file.
    @Tool(resultConverter = PlainTextResultConverter.class, description = "Read lines (1-based, inclusive) of a file in an indexed repository.")
    public String readFile(@ToolParam(description = "Repository as owner/name") String repo,
                           @ToolParam(description = "Repository-relative path") String path,
                           @ToolParam(description = "First line", required = false) Integer startLine,
                           @ToolParam(description = "Last line", required = false) Integer endLine) {
        return tools.readFile(resolve(repo), path, startLine, endLine, agentCfg.readFileMaxLines()).text();
    }

    // Tool: find identifier usages.
    @Tool(resultConverter = PlainTextResultConverter.class, description = "Find whole-word occurrences of an identifier in an indexed repository.")
    public String grepSymbol(@ToolParam(description = "Repository as owner/name") String repo,
                             @ToolParam(description = "Identifier to find") String name) {
        return tools.grepSymbol(resolve(repo), name).text();
    }

    // Tool: list a directory.
    @Tool(resultConverter = PlainTextResultConverter.class, description = "List sub-directories and files of a directory in an indexed repository.")
    public String listDirectory(@ToolParam(description = "Repository as owner/name") String repo,
                                @ToolParam(description = "Directory path, '' for root", required = false) String path) {
        return tools.listDirectory(resolve(repo), path).text();
    }

    // Tool: commit history.
    @Tool(resultConverter = PlainTextResultConverter.class, description = "Recent commits touching a path in an indexed GitHub repository.")
    public String gitLog(@ToolParam(description = "Repository as owner/name") String repo,
                         @ToolParam(description = "Path, '' for the whole repository", required = false) String path) {
        return tools.gitLog(resolve(repo), path).text();
    }

    // Tool: stack trace mapping.
    @Tool(resultConverter = PlainTextResultConverter.class, description = "Map a JVM stack trace to the code of an indexed repository.")
    public String explainStackTrace(@ToolParam(description = "Repository as owner/name") String repo,
                                    @ToolParam(description = "Stack trace text") String stackTrace) {
        return tools.explainStackTrace(resolve(repo), stackTrace).text();
    }

    // Resolves "owner/name" to the most recently indexed READY GitHub repository.
    private Repo resolve(String slug) {
        if (slug == null || !slug.matches("[A-Za-z0-9._-]{1,100}/[A-Za-z0-9._-]{1,100}")) {
            throw new IllegalArgumentException("repo must look like owner/name");
        }
        String[] parts = slug.split("/");
        return repos.findReadyGithub(parts[0], parts[1])
                .orElseThrow(() -> new IllegalArgumentException("Repository " + slug + " is not indexed; call listRepositories"));
    }
}
