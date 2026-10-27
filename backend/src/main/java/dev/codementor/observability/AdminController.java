package dev.codementor.observability;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.distribution.ValueAtPercentile;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

// ADMIN-only JSON summary of the key production metrics (a quick view without Grafana):
// tokens in/out and cost per provider, cache hit rate, fallback count, guardrail events, p50/p95 per stage.
@RestController
@RequestMapping("/api/admin")
public class AdminController {

    private final MeterRegistry registry;

    // Reads from the same registry Prometheus scrapes.
    public AdminController(MeterRegistry registry) {
        this.registry = registry;
    }

    // GET /api/admin/metrics.
    @GetMapping("/metrics")
    public Map<String, Object> metrics() {
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, Object> tokens = new LinkedHashMap<>();
        for (Counter c : registry.find("codementor.llm.tokens").counters()) {
            tokens.put(c.getId().getTag("provider") + "." + c.getId().getTag("direction"), (long) c.count());
        }
        out.put("tokens", tokens);
        Map<String, Object> cost = new LinkedHashMap<>();
        for (Counter c : registry.find("codementor.llm.cost.usd").counters()) {
            cost.put(c.getId().getTag("provider"), c.count());
        }
        out.put("costUsd", cost);
        double hits = sum("codementor.cache.lookups", "result", "hit");
        double misses = sum("codementor.cache.lookups", "result", "miss");
        out.put("cacheHitRate", hits + misses == 0 ? 0 : hits / (hits + misses));
        out.put("fallbacks", sum("codementor.llm.fallbacks", null, null));
        Map<String, Object> guardrails = new LinkedHashMap<>();
        for (Counter c : registry.find("codementor.guardrail.events").counters()) {
            guardrails.put(c.getId().getTag("type"), (long) c.count());
        }
        out.put("guardrails", guardrails);
        Map<String, Object> stages = new LinkedHashMap<>();
        for (Timer t : registry.find("codementor.stage.latency").timers()) {
            stages.put(t.getId().getTag("stage"), timerSummary(t));
        }
        out.put("stageLatencyMs", stages);
        Map<String, Object> answers = new LinkedHashMap<>();
        for (Timer t : registry.find("codementor.answer.latency").timers()) {
            answers.put("cached=" + t.getId().getTag("cached"), timerSummary(t));
        }
        out.put("answerLatencyMs", answers);
        return out;
    }

    // count, mean, p50, p95 of a timer in milliseconds.
    private static Map<String, Object> timerSummary(Timer t) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("count", t.count());
        m.put("meanMs", t.mean(TimeUnit.MILLISECONDS));
        for (ValueAtPercentile v : t.takeSnapshot().percentileValues()) {
            m.put("p" + Math.round(v.percentile() * 100), v.value(TimeUnit.MILLISECONDS));
        }
        return m;
    }

    // Sum of all counters of a name, optionally filtered by one tag.
    private double sum(String name, String tag, String value) {
        var search = registry.find(name);
        if (tag != null) {
            search = search.tag(tag, value);
        }
        return search.counters().stream().mapToDouble(Counter::count).sum();
    }
}
