package dev.codementor.llm;

import dev.codementor.config.AppProperties;
import dev.codementor.observability.AppMetrics;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

// A ChatModel that fronts several providers and adds resilience:
//   1. Try providers in configured order (e.g. gemini -> groq -> ollama).
//   2. On a RETRYABLE error (429/5xx/timeout) retry the same provider with exponential backoff + jitter.
//   3. When retries are exhausted (or the error is not retryable) fall back to the next provider.
//   4. A provider that just hit its rate limit is put in "cooldown" and skipped for a while (a tiny circuit breaker).
// Because it implements Spring AI's ChatModel, ChatClient, advisors and tool calling work on top of it unchanged.
// Every response is tagged with metadata "provider" so callers can show which backend answered.
public class ModelRouter implements ChatModel {

    private static final Logger log = LoggerFactory.getLogger(ModelRouter.class);
    public static final String PROVIDER_KEY = "provider";

    private final List<LlmProvider> providers;
    private final AppProperties.Llm config;
    private final AppMetrics metrics;
    private final Sleeper sleeper;
    private final Clock clock;
    private final Map<String, Instant> cooldownUntil = new ConcurrentHashMap<>();

    // Pluggable sleep so unit tests do not actually wait during backoff.
    @FunctionalInterface
    public interface Sleeper {
        void sleep(Duration d) throws InterruptedException;
    }

    // Production constructor.
    public ModelRouter(List<LlmProvider> providers, AppProperties.Llm config, AppMetrics metrics) {
        this(providers, config, metrics, d -> Thread.sleep(d.toMillis()), Clock.systemUTC());
    }

    // Full constructor (used by tests to inject a fake sleeper/clock).
    public ModelRouter(List<LlmProvider> providers, AppProperties.Llm config, AppMetrics metrics,
                       Sleeper sleeper, Clock clock) {
        this.providers = List.copyOf(providers);
        this.config = config;
        this.metrics = metrics;
        this.sleeper = sleeper;
        this.clock = clock;
    }

    // Names of the active providers in fallback order (used by the health endpoint).
    public List<String> providerNames() {
        return providers.stream().map(LlmProvider::name).toList();
    }

    // Blocking call with retry + fallback.
    @Override
    public ChatResponse call(Prompt prompt) {
        List<LlmProvider> chain = orderedChain();
        if (chain.isEmpty()) {
            throw new LlmUnavailableException("No LLM provider configured (set GEMINI_API_KEY, GROQ_API_KEY or run Ollama)", null);
        }
        RuntimeException last = null;
        for (int i = 0; i < chain.size(); i++) {
            LlmProvider provider = chain.get(i);
            for (int attempt = 0; ; attempt++) {
                try {
                    ChatResponse response = provider.chatModel().call(prompt);
                    metrics.recordLlmCall(provider.name(), "success");
                    recordUsage(provider, usageOf(response));
                    cooldownUntil.remove(provider.name());
                    return tag(response, provider.name());
                } catch (RuntimeException e) {
                    last = e;
                    LlmErrorClassifier.Kind kind = LlmErrorClassifier.classify(e);
                    metrics.recordLlmCall(provider.name(), kind == LlmErrorClassifier.Kind.RETRYABLE ? "retryable_error" : "fatal_error");
                    log.warn("LLM provider '{}' attempt {} failed ({}): {}", provider.name(), attempt + 1, kind, shortMessage(e));
                    if (kind == LlmErrorClassifier.Kind.RETRYABLE && attempt < config.maxRetries()) {
                        sleepQuietly(backoff(attempt));
                        continue;
                    }
                    if (kind == LlmErrorClassifier.Kind.RETRYABLE) {
                        cooldownUntil.put(provider.name(), clock.instant().plus(config.cooldown()));
                    }
                    break;
                }
            }
            if (i + 1 < chain.size()) {
                metrics.recordFallback(provider.name(), chain.get(i + 1).name());
                log.info("Falling back from '{}' to '{}'", provider.name(), chain.get(i + 1).name());
            }
        }
        throw new LlmUnavailableException("All LLM providers failed", last);
    }

    // Streaming call. Fallback is only possible before the first token: once text has reached the user
    // we cannot silently switch models mid-answer, so later errors are propagated.
    @Override
    public Flux<ChatResponse> stream(Prompt prompt) {
        List<LlmProvider> chain = orderedChain();
        if (chain.isEmpty()) {
            return Flux.error(new LlmUnavailableException("No LLM provider configured", null));
        }
        return streamAttempt(chain, 0, 0, prompt, null);
    }

    // One streaming attempt against chain[index]; recursion implements retry and fallback.
    private Flux<ChatResponse> streamAttempt(List<LlmProvider> chain, int index, int attempt, Prompt prompt, Throwable previous) {
        if (index >= chain.size()) {
            return Flux.error(new LlmUnavailableException("All LLM providers failed", previous));
        }
        LlmProvider provider = chain.get(index);
        AtomicBoolean emitted = new AtomicBoolean(false);
        AtomicReference<Usage> lastUsage = new AtomicReference<>();
        return Flux.defer(() -> provider.chatModel().stream(prompt))
                .doOnNext(r -> {
                    emitted.set(true);
                    Usage u = usageOf(r);
                    if (u != null && u.getPromptTokens() != null && u.getPromptTokens() > 0) {
                        lastUsage.set(u);
                    }
                })
                .map(r -> tag(r, provider.name()))
                .doOnComplete(() -> {
                    metrics.recordLlmCall(provider.name(), "success");
                    recordUsage(provider, lastUsage.get());
                })
                .onErrorResume(e -> {
                    LlmErrorClassifier.Kind kind = LlmErrorClassifier.classify(e);
                    metrics.recordLlmCall(provider.name(), kind == LlmErrorClassifier.Kind.RETRYABLE ? "retryable_error" : "fatal_error");
                    if (emitted.get()) {
                        return Flux.error(e);
                    }
                    log.warn("LLM stream '{}' attempt {} failed ({}): {}", provider.name(), attempt + 1, kind, shortMessage(e));
                    if (kind == LlmErrorClassifier.Kind.RETRYABLE && attempt < config.maxRetries()) {
                        return Mono.delay(backoff(attempt)).thenMany(streamAttempt(chain, index, attempt + 1, prompt, e));
                    }
                    if (kind == LlmErrorClassifier.Kind.RETRYABLE) {
                        cooldownUntil.put(provider.name(), clock.instant().plus(config.cooldown()));
                    }
                    if (index + 1 < chain.size()) {
                        metrics.recordFallback(provider.name(), chain.get(index + 1).name());
                    }
                    return streamAttempt(chain, index + 1, 0, prompt, e);
                });
    }

    // Exponential backoff with "equal jitter": random(exp/2, exp) where exp = min(max, initial * 2^attempt).
    // Jitter avoids synchronized retry storms when many clients are throttled at the same moment,
    // while the exp/2 floor guarantees we really do wait longer after each failure.
    Duration backoff(int attempt) {
        long cap = config.maxBackoff().toMillis();
        long exp = Math.min(cap, config.initialBackoff().toMillis() * (1L << Math.min(attempt, 20)));
        long jittered = exp <= 0 ? 0 : ThreadLocalRandom.current().nextLong(exp / 2, exp + 1);
        return Duration.ofMillis(jittered);
    }

    // Healthy providers first (config order), cooled-down ones last; never returns an empty chain if providers exist.
    List<LlmProvider> orderedChain() {
        Instant now = clock.instant();
        List<LlmProvider> healthy = new ArrayList<>();
        List<LlmProvider> cooling = new ArrayList<>();
        for (LlmProvider p : providers) {
            Instant until = cooldownUntil.get(p.name());
            if (until != null && until.isAfter(now)) {
                cooling.add(p);
            } else {
                healthy.add(p);
            }
        }
        healthy.addAll(cooling);
        return healthy;
    }

    // Adds token and cost metrics for one completed call.
    private void recordUsage(LlmProvider provider, Usage usage) {
        if (usage == null) {
            return;
        }
        long in = usage.getPromptTokens() == null ? 0 : usage.getPromptTokens();
        long out = usage.getCompletionTokens() == null ? 0 : usage.getCompletionTokens();
        metrics.recordTokens(provider.name(), in, out, provider.estimateCost(in, out));
    }

    // Safely reads usage from a response.
    private static Usage usageOf(ChatResponse response) {
        return response == null || response.getMetadata() == null ? null : response.getMetadata().getUsage();
    }

    // Returns a copy of the response whose metadata also records which provider produced it.
    private static ChatResponse tag(ChatResponse response, String providerName) {
        ChatResponseMetadata original = response.getMetadata();
        ChatResponseMetadata.Builder builder = ChatResponseMetadata.builder();
        if (original != null) {
            for (Map.Entry<String, Object> entry : original.entrySet()) {
                builder.keyValue(entry.getKey(), entry.getValue());
            }
            if (original.getId() != null) {
                builder.id(original.getId());
            }
            if (original.getModel() != null) {
                builder.model(original.getModel());
            }
            if (original.getUsage() != null) {
                builder.usage(original.getUsage());
            }
        }
        builder.keyValue(PROVIDER_KEY, providerName);
        return new ChatResponse(response.getResults(), builder.build());
    }

    // Sleeps for the backoff period, restoring the interrupt flag if interrupted.
    private void sleepQuietly(Duration d) {
        try {
            sleeper.sleep(d);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LlmUnavailableException("Interrupted during backoff", e);
        }
    }

    // First line of an error message, truncated, so logs stay readable and never dump large bodies.
    private static String shortMessage(Throwable e) {
        String m = String.valueOf(e.getMessage());
        int nl = m.indexOf('\n');
        if (nl > 0) {
            m = m.substring(0, nl);
        }
        return m.length() > 200 ? m.substring(0, 200) + "..." : m;
    }
}
