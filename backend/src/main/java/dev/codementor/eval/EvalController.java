package dev.codementor.eval;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.codementor.common.ApiException;
import dev.codementor.config.AppProperties;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

// Serves the latest evaluation results (docs/eval/results.json) to the UI's eval dashboard.
@RestController
@RequestMapping("/api/eval")
public class EvalController {

    private final Path resultsPath;
    private final ObjectMapper mapper;

    // The results file location comes from app.eval.results-path.
    public EvalController(AppProperties props, ObjectMapper mapper) {
        this.resultsPath = Path.of(props.eval().resultsPath());
        this.mapper = mapper;
    }

    // GET /api/eval/report -> results JSON, or 404 if no evaluation has been run yet.
    @GetMapping("/report")
    public JsonNode report() throws IOException {
        if (!Files.exists(resultsPath)) {
            throw ApiException.notFound("Evaluation report");
        }
        return mapper.readTree(resultsPath.toFile());
    }
}
