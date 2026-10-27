package dev.codementor.retrieval;

import dev.codementor.ingestion.RepoAccess;
import dev.codementor.security.AuthUser;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

// Raw retrieval endpoint (no LLM answer): useful to inspect what each strategy returns for a query.
@RestController
@RequestMapping("/api/search")
public class SearchController {

    private final RetrievalPipeline pipeline;
    private final RepoAccess access;

    // Collaborators are injected.
    public SearchController(RetrievalPipeline pipeline, RepoAccess access) {
        this.pipeline = pipeline;
        this.access = access;
    }

    // Body of POST /api/search.
    public record SearchRequest(@NotNull Long repoId, @NotBlank @Size(max = 1000) String query, RetrievalStrategy strategy,
                                @Min(1) @Max(30) Integer topK, @Size(max = 32) String language,
                                @Size(max = 300) String pathPrefix, Boolean multiQuery) {
    }

    // POST /api/search -> ranked chunks plus per-stage timings.
    @PostMapping
    public RetrievalResult search(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody SearchRequest body) {
        access.requireQueryable(AuthUser.from(jwt), body.repoId());
        RetrievalStrategy strategy = body.strategy() == null ? pipeline.defaultStrategy() : body.strategy();
        int topK = body.topK() == null ? 8 : body.topK();
        return pipeline.retrieve(body.repoId(), body.query(), new SearchFilters(body.language(), body.pathPrefix()),
                strategy, topK, Boolean.TRUE.equals(body.multiQuery()));
    }
}
