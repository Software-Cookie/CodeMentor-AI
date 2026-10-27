package dev.codementor;

import dev.codementor.config.AppProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableScheduling;

// Entry point of CodeMentor AI: an agentic RAG platform that answers questions about code repositories
// and documents with grounded, cited answers. Boots the Spring context (web API, MCP server, ingestion workers).
@SpringBootApplication
@EnableScheduling
@EnableConfigurationProperties(AppProperties.class)
public class CodeMentorApplication {

    // Starts the Spring Boot application.
    public static void main(String[] args) {
        SpringApplication.run(CodeMentorApplication.class, args);
    }
}
