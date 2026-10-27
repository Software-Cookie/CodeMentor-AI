package dev.codementor.agent;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.github.tomakehurst.wiremock.client.WireMock;
import dev.codementor.support.FakeGithub;
import dev.codementor.support.IntegrationTestBase;
import dev.codementor.support.OpenAiStubs;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

// The agent loop and the MCP server against a scripted WireMock LLM: tool calls are executed, traced and
// persisted; citations are validated against tool evidence; the step limit is enforced; MCP tools work over HTTP.
class AgentIT extends IntegrationTestBase {

    private static final String PATH = "/v1/chat/completions";
    private static final String VALIDATOR = "src/main/java/com/acme/auth/JwtValidator.java";

    private String token;
    private long repoId;

    // Indexes the fake repository for a fresh user.
    @BeforeEach
    void indexRepo() throws Exception {
        token = register("agent-" + UUID.randomUUID() + "@test.dev");
        FakeGithub.stub(github, "acme", "agentdemo", "5555555eeeeeee", FakeGithub.defaultFiles());
        Resp accepted = post("/api/repos/github", Map.of("url", "https://github.com/acme/agentdemo"), token);
        repoId = accepted.json().get("repoId").asLong();
        awaitJob(repoId, accepted.json().get("jobId").asLong(), token);
    }

    // searchCode -> readFile -> answer; every step is in the trace and the answer's citation is backed by readFile.
    @Test
    void runsToolLoopAndPersistsTrace() {
        script(
                OpenAiStubs.toolCall("call_1", "searchCode", "{\"query\":\"jwt validation alg none\"}"),
                OpenAiStubs.toolCall("call_2", "readFile", "{\"path\":\"" + VALIDATOR + "\",\"startLine\":1,\"endLine\":14}"),
                OpenAiStubs.toolCall("call_3", "gitLog", "{\"path\":\"" + VALIDATOR + "\"}"),
                OpenAiStubs.completion("Not vulnerable: alg=none returns false [" + VALIDATOR + ":L9-L11]. Fake [x/Y.java:L1]."));

        Resp r = post("/api/agent/run", Map.of("repoId", repoId,
                "question", "Where is the JWT validated and is it vulnerable to alg=none?"), token);
        assertThat(r.status()).isEqualTo(200);
        JsonNode result = r.json();
        assertThat(result.get("status").asText()).isEqualTo("COMPLETED");
        List<String> tools = new ArrayList<>();
        result.get("steps").forEach(s -> tools.add(s.get("kind").asText() + ":" + s.path("toolName").asText("")));
        assertThat(tools).containsExactly("TOOL:searchCode", "TOOL:readFile", "TOOL:gitLog", "ANSWER:");
        assertThat(result.get("citations").get(0).get("valid").asBoolean()).isTrue();
        assertThat(result.get("citations").get(1).get("valid").asBoolean()).isFalse();
        assertThat(result.get("promptTokens").asInt()).isEqualTo(400);

        // Tool results were sent back to the model as plain text (not JSON-escaped), including the gitLog commit.
        String lastRequest = llm.findAll(postRequestedFor(urlEqualTo(PATH))).get(3).getBodyAsString();
        assertThat(lastRequest).contains("validateToken").contains("Harden JWT validation").contains("\"role\":\"tool\"");

        long runId = result.get("runId").asLong();
        JsonNode stored = get("/api/agent/runs/" + runId, token).json();
        assertThat(stored.get("steps").size()).isEqualTo(4);
        assertThat(stored.get("run").get("status").asText()).isEqualTo("COMPLETED");
        assertThat(get("/api/agent/runs", token).json().size()).isEqualTo(1);
        String other = register("spy-" + UUID.randomUUID() + "@test.dev");
        assertThat(get("/api/agent/runs/" + runId, other).status()).isEqualTo(404);
    }

    // A model that never stops calling tools is cut off at max steps and asked for a final answer.
    @Test
    void enforcesStepLimit() {
        llm.stubFor(WireMock.post(urlEqualTo(PATH)).willReturn(json(OpenAiStubs.toolCall("loop", "listDirectory", "{\"path\":\"\"}"))));
        JsonNode result = post("/api/agent/run", Map.of("repoId", repoId, "question", "Explore forever"), token).json();
        assertThat(result.get("status").asText()).isEqualTo("STEP_LIMIT");
        assertThat(result.get("steps").size()).isEqualTo(9); // 8 tool steps + forced final answer
        llm.verify(9, postRequestedFor(urlEqualTo(PATH)));
    }

    // Tool errors (unknown tool, bad path, traversal) are returned to the model instead of failing the run.
    @Test
    void reportsToolErrorsToTheModel() {
        script(
                OpenAiStubs.toolCall("c1", "deleteEverything", "{}"),
                OpenAiStubs.toolCall("c2", "readFile", "{\"path\":\"../../etc/passwd\"}"),
                OpenAiStubs.toolCall("c3", "explainStackTrace", "{\"stackTrace\":\"java.lang.IllegalStateException: boom\\n\\tat com.acme.auth.JwtValidator.validateToken(JwtValidator.java:12)\\n\\tat org.lib.X.y(X.java:1)\"}"),
                OpenAiStubs.toolCall("c4", "grepSymbol", "{\"name\":\"findByLastName\"}"),
                OpenAiStubs.completion("Done."));
        JsonNode result = post("/api/agent/run", Map.of("repoId", repoId, "question", "Explain this stack trace"), token).json();
        assertThat(result.get("status").asText()).isEqualTo("COMPLETED");
        JsonNode steps = result.get("steps");
        assertThat(steps.get(0).get("resultPreview").asText()).contains("unknown tool");
        assertThat(steps.get(1).get("resultPreview").asText()).contains("invalid path");
        assertThat(steps.get(2).get("resultPreview").asText()).contains(">> 12|").contains("library/framework frame");
        assertThat(steps.get(3).get("resultPreview").asText()).contains("OwnerService.java:L5");
    }

    // The MCP endpoint lists and runs tools for an MCP-scoped token.
    @Test
    void servesToolsOverMcp() throws Exception {
        String mcp = post("/api/auth/mcp-token", null, token).json().get("token").asText();
        var init = mcpCall(mcp, null, Map.of("jsonrpc", "2.0", "id", 1, "method", "initialize", "params",
                Map.of("protocolVersion", "2025-03-26", "capabilities", Map.of(), "clientInfo", Map.of("name", "it", "version", "1"))));
        String session = init.getHeaders().getFirst("Mcp-Session-Id");
        assertThat(init.getBody()).contains("codementor-ai");
        mcpCall(mcp, session, Map.of("jsonrpc", "2.0", "method", "notifications/initialized"));
        assertThat(mcpCall(mcp, session, Map.of("jsonrpc", "2.0", "id", 2, "method", "tools/list")).getBody())
                .contains("searchCode", "readFile", "grepSymbol", "listDirectory", "gitLog", "explainStackTrace", "listRepositories");
        String read = mcpCall(mcp, session, Map.of("jsonrpc", "2.0", "id", 3, "method", "tools/call", "params",
                Map.of("name", "readFile", "arguments", Map.of("repo", "acme/agentdemo", "path", VALIDATOR, "startLine", 8, "endLine", 9)))).getBody();
        assertThat(read).contains("validateToken");
        String dir = mcpCall(mcp, session, Map.of("jsonrpc", "2.0", "id", 4, "method", "tools/call", "params",
                Map.of("name", "listDirectory", "arguments", Map.of("repo", "acme/agentdemo", "path", "src/main/java/com/acme")))).getBody();
        assertThat(dir).contains("auth/").contains("owner/");
        assertThat(mcpCall(token, null, Map.of("jsonrpc", "2.0", "id", 1, "method", "initialize")).getStatusCode().value()).isEqualTo(403);
    }

    // Queues responses so the n-th LLM call returns the n-th body (WireMock scenario state machine).
    private void script(String... bodies) {
        for (int i = 0; i < bodies.length; i++) {
            String state = i == 0 ? STARTED : "step" + i;
            var stub = WireMock.post(urlEqualTo(PATH)).inScenario("agent").whenScenarioStateIs(state).willReturn(json(bodies[i]));
            if (i + 1 < bodies.length) {
                stub = stub.willSetStateTo("step" + (i + 1));
            }
            llm.stubFor(stub);
        }
    }

    // POSTs one JSON-RPC message to /mcp.
    private org.springframework.http.ResponseEntity<String> mcpCall(String bearer, String session, Map<String, Object> body) {
        return client().post().uri("/mcp").contentType(MediaType.APPLICATION_JSON)
                .header("Accept", "application/json, text/event-stream")
                .headers(h -> {
                    h.setBearerAuth(bearer);
                    if (session != null) {
                        h.set("Mcp-Session-Id", session);
                    }
                })
                .body(body).retrieve().toEntity(String.class);
    }

    // JSON response helper.
    private static com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder json(String body) {
        return aResponse().withStatus(200).withHeader("Content-Type", "application/json").withBody(body);
    }
}
