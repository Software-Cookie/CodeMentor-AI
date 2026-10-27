package dev.codementor.observability;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;

// Single place that defines every custom metric, so names/tags stay consistent and Grafana queries stay stable.
// Exposed at /actuator/prometheus. Metric families:
//   codementor_stage_latency_seconds{stage}        retrieve / rerank / generate / rewrite / embed latency
//   codementor_answer_latency_seconds{cached}      end-to-end answer latency, cached vs uncached
//   codementor_llm_tokens_total{provider,direction} prompt (in) and completion (out) tokens
//   codementor_llm_cost_usd_total{provider}        list-price cost estimate
//   codementor_llm_fallbacks_total{from,to}        provider fallbacks performed by the ModelRouter
//   codementor_llm_calls_total{provider,outcome}   success / retryable_error / fatal_error
//   codementor_cache_lookups_total{result}         semantic cache hit / miss
//   codementor_guardrail_events_total{type}        injection_blocked, context_quarantined, pii_redacted, citation_invalid
//   codementor_ingestion_chunks_total              chunks embedded and stored
@Component
public class AppMetrics {

    private final MeterRegistry registry;

    // Receives the Micrometer registry configured by Spring Boot Actuator.
    public AppMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    // Times a pipeline stage (e.g. "retrieve") and returns the supplier's result.
    public <T> T timeStage(String stage, Supplier<T> work) {
        Timer.Sample sample = Timer.start(registry);
        try {
            return work.get();
        } finally {
            sample.stop(stageTimer(stage));
        }
    }

    // Records an already-measured stage duration.
    public void recordStage(String stage, Duration duration) {
        stageTimer(stage).record(duration);
    }

    // Records end-to-end answer latency, tagged by whether it came from the semantic cache.
    public void recordAnswerLatency(boolean cached, Duration duration) {
        Timer.builder("codementor.answer.latency")
                .description("End-to-end answer latency")
                .tag("cached", Boolean.toString(cached))
                .publishPercentiles(0.5, 0.95)
                .publishPercentileHistogram()
                .register(registry)
                .record(duration);
    }

    // Adds prompt/completion token counts and the estimated cost for one LLM call.
    public void recordTokens(String provider, long promptTokens, long completionTokens, double costUsd) {
        counter("codementor.llm.tokens", "provider", provider, "direction", "in").increment(promptTokens);
        counter("codementor.llm.tokens", "provider", provider, "direction", "out").increment(completionTokens);
        counter("codementor.llm.cost.usd", "provider", provider).increment(costUsd);
    }

    // Counts one LLM call outcome per provider.
    public void recordLlmCall(String provider, String outcome) {
        counter("codementor.llm.calls", "provider", provider, "outcome", outcome).increment();
    }

    // Counts a provider fallback (A failed, switching to B).
    public void recordFallback(String from, String to) {
        counter("codementor.llm.fallbacks", "from", from, "to", to).increment();
    }

    // Counts a semantic-cache lookup result ("hit" or "miss").
    public void recordCacheLookup(boolean hit) {
        counter("codementor.cache.lookups", "result", hit ? "hit" : "miss").increment();
    }

    // Counts a guardrail event such as a blocked prompt injection.
    public void recordGuardrail(String type) {
        counter("codementor.guardrail.events", "type", type).increment();
    }

    // Counts chunks written by the ingestion pipeline.
    public void recordChunks(long count) {
        registry.counter("codementor.ingestion.chunks").increment(count);
    }

    // Returns (and lazily registers) the timer for a pipeline stage with p50/p95 published.
    private Timer stageTimer(String stage) {
        return Timer.builder("codementor.stage.latency")
                .description("Latency per RAG pipeline stage")
                .tag("stage", stage)
                .publishPercentiles(0.5, 0.95)
                .publishPercentileHistogram()
                .register(registry);
    }

    // Returns (and lazily registers) a tagged counter.
    private Counter counter(String name, String... tags) {
        return registry.counter(name, tags);
    }
}
