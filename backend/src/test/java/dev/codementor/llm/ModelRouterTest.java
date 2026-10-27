package dev.codementor.llm;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.codementor.config.AppProperties;
import dev.codementor.observability.AppMetrics;
import dev.codementor.support.OpenAiStubs;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.retry.NonTransientAiException;
import org.springframework.ai.retry.TransientAiException;
import org.springframework.web.client.ResourceAccessException;

// ModelRouter against two WireMock "providers" speaking the OpenAI protocol: retry with backoff on 429/5xx,
// fallback to the next provider, no retry on 4xx config errors, streaming fallback, cooldown and metrics.
class ModelRouterTest {

    @RegisterExtension
    static WireMockExtension primary = WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).build();

    @RegisterExtension
    static WireMockExtension secondary = WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).build();

    private static final String PATH = "/v1/chat/completions";

    private SimpleMeterRegistry registry;
    private List<Duration> sleeps;
    private ModelRouter router;

    // Builds a router with primary -> secondary, 2 retries, and a recording (non-sleeping) sleeper.
    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        sleeps = new ArrayList<>();
        Map<String, AppProperties.Provider> providers = new LinkedHashMap<>();
        providers.put("primary", provider(primary.baseUrl()));
        providers.put("secondary", provider(secondary.baseUrl()));
        providers.put("nokey", new AppProperties.Provider("http://unused", PATH, "", "m", true, 0, 100, 0, 0));
        AppProperties.Llm cfg = new AppProperties.Llm(List.of("primary", "secondary", "nokey", "missing"), 2,
                Duration.ofMillis(100), Duration.ofSeconds(1), Duration.ofSeconds(10), Duration.ofSeconds(30), providers);
        router = new ModelRouter(LlmProviderFactory.create(cfg), cfg, new AppMetrics(registry), sleeps::add, Clock.systemUTC());
    }

    // OpenAI-compatible provider config pointing at a WireMock server.
    private static AppProperties.Provider provider(String baseUrl) {
        return new AppProperties.Provider(baseUrl, PATH, "test-key", "test-model", true, 0.1, 200, 1.0, 2.0);
    }

    // Providers without keys or config are skipped at construction.
    @Test
    void skipsUnconfiguredProviders() {
        assertThat(router.providerNames()).containsExactly("primary", "secondary");
    }

    // Happy path: first provider answers; usage becomes token and cost metrics; response is tagged.
    @Test
    void returnsFirstProviderAnswerAndRecordsUsage() {
        primary.stubFor(post(urlEqualTo(PATH)).willReturn(okJson(OpenAiStubs.completion("hello"))));
        ChatResponse r = router.call(new Prompt("hi"));
        assertThat(r.getResult().getOutput().getText()).isEqualTo("hello");
        assertThat((String) r.getMetadata().get(ModelRouter.PROVIDER_KEY)).isEqualTo("primary");
        assertThat(registry.get("codementor.llm.tokens").tag("direction", "in").counter().count()).isEqualTo(100);
        assertThat(registry.get("codementor.llm.cost.usd").counter().count()).isEqualTo((100 * 1.0 + 20 * 2.0) / 1e6);
        primary.verify(postRequestedFor(urlEqualTo(PATH)).withHeader("Authorization", equalTo("Bearer test-key")));
    }

    // 429 is retried twice with growing backoff, then the router falls back to the secondary provider.
    @Test
    void retriesRateLimitThenFallsBack() {
        primary.stubFor(post(urlEqualTo(PATH)).willReturn(aResponse().withStatus(429).withBody("{\"error\":\"rate\"}")));
        secondary.stubFor(post(urlEqualTo(PATH)).willReturn(okJson(OpenAiStubs.completion("from secondary"))));
        ChatResponse r = router.call(new Prompt("hi"));
        assertThat(r.getResult().getOutput().getText()).isEqualTo("from secondary");
        primary.verify(3, postRequestedFor(urlEqualTo(PATH)));
        assertThat(sleeps).hasSize(2);
        assertThat(sleeps.get(0)).isBetween(Duration.ofMillis(50), Duration.ofMillis(100));
        assertThat(sleeps.get(1)).isBetween(Duration.ofMillis(100), Duration.ofMillis(200));
        assertThat(registry.get("codementor.llm.fallbacks").tag("from", "primary").counter().count()).isEqualTo(1);
        // The rate-limited provider is now cooling down, so the next call goes straight to secondary.
        assertThat(router.orderedChain()).extracting(LlmProvider::name).containsExactly("secondary", "primary");
    }

    // A 401 (bad key) is not retried: immediate fallback.
    @Test
    void doesNotRetryClientErrors() {
        primary.stubFor(post(urlEqualTo(PATH)).willReturn(aResponse().withStatus(401).withBody("{}")));
        secondary.stubFor(post(urlEqualTo(PATH)).willReturn(okJson(OpenAiStubs.completion("ok"))));
        assertThat(router.call(new Prompt("hi")).getResult().getOutput().getText()).isEqualTo("ok");
        primary.verify(1, postRequestedFor(urlEqualTo(PATH)));
        assertThat(sleeps).isEmpty();
    }

    // When every provider fails the caller gets LlmUnavailableException (mapped to HTTP 503).
    @Test
    void throwsWhenAllProvidersFail() {
        primary.stubFor(post(urlEqualTo(PATH)).willReturn(aResponse().withStatus(503)));
        secondary.stubFor(post(urlEqualTo(PATH)).willReturn(aResponse().withStatus(500)));
        assertThatThrownBy(() -> router.call(new Prompt("hi"))).isInstanceOf(LlmUnavailableException.class);
        primary.verify(3, postRequestedFor(urlEqualTo(PATH)));
        secondary.verify(3, postRequestedFor(urlEqualTo(PATH)));
    }

    // Streaming: an error before the first token falls back to the next provider transparently.
    @Test
    void streamFallsBackBeforeFirstToken() {
        primary.stubFor(post(urlEqualTo(PATH)).willReturn(aResponse().withStatus(500)));
        secondary.stubFor(post(urlEqualTo(PATH)).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "text/event-stream").withBody(OpenAiStubs.stream(List.of("Hel", "lo")))));
        String text = router.stream(new Prompt("hi"))
                .filter(r -> r.getResult() != null && r.getResult().getOutput().getText() != null)
                .map(r -> r.getResult().getOutput().getText())
                .reduce("", String::concat)
                .block(Duration.ofSeconds(20));
        assertThat(text).isEqualTo("Hello");
        assertThat(registry.get("codementor.llm.fallbacks").counter().count()).isEqualTo(1);
    }

    // An empty provider list fails fast with a helpful message.
    @Test
    void failsFastWithoutProviders() {
        AppProperties.Llm cfg = new AppProperties.Llm(List.of(), 0, Duration.ZERO, Duration.ZERO, Duration.ofSeconds(1),
                Duration.ZERO, Map.of());
        ModelRouter empty = new ModelRouter(List.of(), cfg, new AppMetrics(registry));
        assertThatThrownBy(() -> empty.call(new Prompt("x"))).isInstanceOf(LlmUnavailableException.class)
                .hasMessageContaining("No LLM provider");
        assertThatThrownBy(() -> empty.stream(new Prompt("x")).blockLast()).isInstanceOf(LlmUnavailableException.class);
    }

    // The classifier maps statuses and exception types to retry/fallback decisions.
    @Test
    void classifiesErrors() {
        assertThat(LlmErrorClassifier.classify(new NonTransientAiException("429 TOO_MANY_REQUESTS - slow down")))
                .isEqualTo(LlmErrorClassifier.Kind.RETRYABLE);
        assertThat(LlmErrorClassifier.classify(new NonTransientAiException("401 UNAUTHORIZED - bad key")))
                .isEqualTo(LlmErrorClassifier.Kind.FALLBACK);
        assertThat(LlmErrorClassifier.classify(new TransientAiException("boom"))).isEqualTo(LlmErrorClassifier.Kind.RETRYABLE);
        assertThat(LlmErrorClassifier.classify(new ResourceAccessException("timeout"))).isEqualTo(LlmErrorClassifier.Kind.RETRYABLE);
        assertThat(LlmErrorClassifier.classify(new RuntimeException("wrapped", new java.io.IOException("reset"))))
                .isEqualTo(LlmErrorClassifier.Kind.RETRYABLE);
        assertThat(LlmErrorClassifier.classify(new IllegalStateException("?"))).isEqualTo(LlmErrorClassifier.Kind.FALLBACK);
        assertThat(new LlmProvider("p", "m", null, 1, 2).estimateCost(1_000_000, 1_000_000)).isEqualTo(3.0);
    }

    // JSON response helper.
    private static com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder okJson(String body) {
        return aResponse().withStatus(200).withHeader("Content-Type", "application/json").withBody(body);
    }
}
