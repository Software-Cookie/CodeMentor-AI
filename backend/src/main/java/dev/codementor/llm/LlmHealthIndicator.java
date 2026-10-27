package dev.codementor.llm;

import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;

// Adds an "llm" section to /actuator/health showing which providers are active and in what fallback order.
// It does not call the providers (that would burn free-tier quota on every health probe).
@Component("llm")
public class LlmHealthIndicator implements HealthIndicator {

    private final ModelRouter router;

    // Receives the router whose provider list is reported.
    public LlmHealthIndicator(ModelRouter router) {
        this.router = router;
    }

    // UP when at least one provider is configured, otherwise OUT_OF_SERVICE with a hint.
    @Override
    public Health health() {
        var names = router.providerNames();
        if (names.isEmpty()) {
            return Health.outOfService().withDetail("hint", "Set GEMINI_API_KEY or GROQ_API_KEY, or run Ollama").build();
        }
        return Health.up().withDetail("fallbackOrder", names).build();
    }
}
