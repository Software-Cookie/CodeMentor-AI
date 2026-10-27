package dev.codementor.mcp;

import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

// Registers the MCP tools. Spring AI's MCP server auto-configuration discovers ToolCallbackProvider beans and
// publishes them over the Streamable HTTP transport at /mcp (spring.ai.mcp.server.protocol=STREAMABLE).
@Configuration
public class McpConfig {

    // Converts the @Tool methods of McpCodeTools into MCP tool definitions.
    @Bean
    public ToolCallbackProvider codeMentorMcpTools(McpCodeTools tools) {
        return MethodToolCallbackProvider.builder().toolObjects(tools).build();
    }
}
