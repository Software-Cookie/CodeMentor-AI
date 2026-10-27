package dev.codementor.support;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;

// Builders for OpenAI Chat Completions wire-format responses, used by WireMock to impersonate
// Gemini/Groq/Ollama in tests (all three speak this protocol). No real LLM is ever called by the test suite.
public final class OpenAiStubs {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private OpenAiStubs() {
    }

    // A normal (non-streaming) completion with text content and token usage.
    public static String completion(String content) {
        ObjectNode root = base("chat.completion");
        ObjectNode choice = root.putArray("choices").addObject();
        choice.put("index", 0);
        ObjectNode message = choice.putObject("message");
        message.put("role", "assistant");
        message.put("content", content);
        choice.put("finish_reason", "stop");
        usage(root);
        return root.toString();
    }

    // A completion that asks to call one tool with JSON arguments.
    public static String toolCall(String callId, String toolName, String argumentsJson) {
        ObjectNode root = base("chat.completion");
        ObjectNode choice = root.putArray("choices").addObject();
        choice.put("index", 0);
        ObjectNode message = choice.putObject("message");
        message.put("role", "assistant");
        message.putNull("content");
        ArrayNode calls = message.putArray("tool_calls");
        ObjectNode call = calls.addObject();
        call.put("id", callId);
        call.put("type", "function");
        ObjectNode fn = call.putObject("function");
        fn.put("name", toolName);
        fn.put("arguments", argumentsJson);
        choice.put("finish_reason", "tool_calls");
        usage(root);
        return root.toString();
    }

    // A Server-Sent-Events body streaming the given text pieces, ending with a usage chunk and [DONE].
    public static String stream(List<String> pieces) {
        StringBuilder sb = new StringBuilder();
        for (String piece : pieces) {
            ObjectNode chunk = base("chat.completion.chunk");
            ObjectNode choice = chunk.putArray("choices").addObject();
            choice.put("index", 0);
            choice.putObject("delta").put("content", piece);
            choice.putNull("finish_reason");
            sb.append("data: ").append(chunk).append("\n\n");
        }
        ObjectNode last = base("chat.completion.chunk");
        ObjectNode choice = last.putArray("choices").addObject();
        choice.put("index", 0);
        choice.putObject("delta");
        choice.put("finish_reason", "stop");
        sb.append("data: ").append(last).append("\n\n");
        ObjectNode usage = base("chat.completion.chunk");
        usage.putArray("choices");
        usage(usage);
        sb.append("data: ").append(usage).append("\n\n");
        sb.append("data: [DONE]\n\n");
        return sb.toString();
    }

    // Common envelope fields.
    private static ObjectNode base(String object) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("id", "chatcmpl-test");
        root.put("object", object);
        root.put("created", 1_700_000_000L);
        root.put("model", "test-model");
        return root;
    }

    // Fixed usage block (lets tests assert token metrics).
    private static void usage(ObjectNode root) {
        ObjectNode usage = root.putObject("usage");
        usage.put("prompt_tokens", 100);
        usage.put("completion_tokens", 20);
        usage.put("total_tokens", 120);
    }
}
