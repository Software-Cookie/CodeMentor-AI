package dev.codementor.agent;

import dev.codementor.common.ApiException;
import dev.codementor.security.AuthUser;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

// REST endpoints for the investigation agent and its trace viewer.
@RestController
@RequestMapping("/api/agent")
public class AgentController {

    private final AgentService agent;
    private final AgentRunRepository runs;

    // Collaborators are injected.
    public AgentController(AgentService agent, AgentRunRepository runs) {
        this.agent = agent;
        this.runs = runs;
    }

    // Body of POST /api/agent/run.
    public record AgentRequest(@NotNull Long repoId, @NotBlank @Size(max = 4000) String question) {
    }

    // POST /api/agent/run -> answer + full trace.
    @PostMapping("/run")
    public AgentService.AgentResult run(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody AgentRequest body) {
        return agent.run(AuthUser.from(jwt), body.repoId(), body.question().strip());
    }

    // GET /api/agent/runs -> the caller's recent runs.
    @GetMapping("/runs")
    public List<AgentRunRepository.Run> recent(@AuthenticationPrincipal Jwt jwt) {
        return runs.recent(AuthUser.from(jwt).id(), 20);
    }

    // GET /api/agent/runs/{id} -> one run with its steps (owner or admin).
    @GetMapping("/runs/{id}")
    public Map<String, Object> get(@AuthenticationPrincipal Jwt jwt, @PathVariable long id) {
        AuthUser user = AuthUser.from(jwt);
        AgentRunRepository.Run run = runs.find(id).orElseThrow(() -> ApiException.notFound("Agent run"));
        if (run.userId() != user.id() && !user.isAdmin()) {
            throw ApiException.notFound("Agent run");
        }
        return Map.of("run", run, "steps", runs.steps(id));
    }
}
