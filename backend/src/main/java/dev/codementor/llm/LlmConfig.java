package dev.codementor.llm;

import dev.codementor.config.AppProperties;
import dev.codementor.observability.AppMetrics;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

// Wires the LLM layer: the ModelRouter (our only ChatModel bean) and a ChatClient built on top of it.
@Configuration
public class LlmConfig {

    // The resilient multi-provider chat model.
    @Bean
    @Primary
    public ModelRouter modelRouter(AppProperties props, AppMetrics metrics) {
        return new ModelRouter(LlmProviderFactory.create(props.llm()), props.llm(), metrics);
    }

    // Fluent Spring AI client; advisors (memory, RAG) are attached per request in ChatService.
    @Bean
    public ChatClient chatClient(ModelRouter router) {
        return ChatClient.builder(router).build();
    }
}
