package dev.codementor.llm;

import org.springframework.ai.chat.model.ChatModel;

// One configured LLM backend in the fallback chain: its name, the Spring AI ChatModel that talks to it,
// and list prices used for cost estimation (free tiers cost $0, but we still report a list-price equivalent).
public record LlmProvider(
        String name,
        String model,
        ChatModel chatModel,
        double inputPricePerMillion,
        double outputPricePerMillion) {

    // Estimated USD cost of one call from its token counts.
    public double estimateCost(long promptTokens, long completionTokens) {
        return (promptTokens * inputPricePerMillion + completionTokens * outputPricePerMillion) / 1_000_000.0;
    }
}
