package dev.codementor.llm;

import dev.codementor.config.AppProperties;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.http.client.reactive.JdkClientHttpConnector;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.web.client.RestClient;
import org.springframework.web.reactive.function.client.WebClient;

// Builds one Spring AI OpenAiChatModel per configured provider.
// Gemini (OpenAI-compatible endpoint), Groq and Ollama (/v1) all speak the OpenAI Chat Completions protocol,
// so a single client implementation covers all three and switching provider is pure configuration.
public final class LlmProviderFactory {

    private static final Logger log = LoggerFactory.getLogger(LlmProviderFactory.class);

    private LlmProviderFactory() {
    }

    // Creates providers in the configured fallback order, skipping ones without required API keys.
    public static List<LlmProvider> create(AppProperties.Llm config) {
        List<LlmProvider> providers = new ArrayList<>();
        for (String name : config.order()) {
            AppProperties.Provider p = config.providers().get(name);
            if (p == null) {
                log.warn("LLM provider '{}' is listed in app.llm.order but not configured", name);
                continue;
            }
            boolean hasKey = p.apiKey() != null && !p.apiKey().isBlank();
            if (p.requiresKey() && !hasKey) {
                log.info("LLM provider '{}' skipped: no API key in environment", name);
                continue;
            }
            providers.add(new LlmProvider(name, p.model(), buildChatModel(p, config.requestTimeout()),
                    p.inputPricePerMillion(), p.outputPricePerMillion()));
            log.info("LLM provider '{}' enabled (model={})", name, p.model());
        }
        return providers;
    }

    // Builds the OpenAI-compatible chat model with explicit timeouts and NO internal retries
    // (retries/fallback are owned by the ModelRouter so behaviour is uniform across providers).
    static OpenAiChatModel buildChatModel(AppProperties.Provider p, Duration timeout) {
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .version(HttpClient.Version.HTTP_1_1)
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(timeout);
        JdkClientHttpConnector connector = new JdkClientHttpConnector(httpClient);
        connector.setReadTimeout(timeout);

        String key = p.apiKey() == null || p.apiKey().isBlank() ? "not-required" : p.apiKey();
        OpenAiApi api = OpenAiApi.builder()
                .baseUrl(p.baseUrl())
                .completionsPath(p.completionsPath())
                .apiKey(key)
                .restClientBuilder(RestClient.builder().requestFactory(requestFactory))
                .webClientBuilder(WebClient.builder().clientConnector(connector))
                .build();

        OpenAiChatOptions options = OpenAiChatOptions.builder()
                .model(p.model())
                .temperature(p.temperature())
                .maxTokens(p.maxTokens())
                .streamUsage(true)
                .build();

        return OpenAiChatModel.builder()
                .openAiApi(api)
                .defaultOptions(options)
                .retryTemplate(RetryTemplate.builder().maxAttempts(1).build())
                .build();
    }
}
