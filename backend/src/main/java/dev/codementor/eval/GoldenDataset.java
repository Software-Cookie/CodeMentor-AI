package dev.codementor.eval;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

// The golden evaluation set: repositories pinned to exact commits + question/answer pairs with expected files.
// Pinning commits makes numbers reproducible: the same commit always produces the same index.
public record GoldenDataset(int version, List<RepoRef> repos, List<Example> examples) {

    // A repository used by the dataset.
    public record RepoRef(String slug, String url, String ref) {
    }

    // One evaluation question.
    public record Example(String id, String repo, String question, List<String> expectedFiles, String referenceAnswer, String category) {
    }

    // Loads the dataset from JSON.
    public static GoldenDataset load(Path path) throws IOException {
        ObjectMapper mapper = new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        GoldenDataset ds = mapper.readValue(path.toFile(), GoldenDataset.class);
        for (Example e : ds.examples()) {
            if (e.expectedFiles() == null || e.expectedFiles().isEmpty()) {
                throw new IllegalArgumentException("Example " + e.id() + " has no expected files");
            }
            if (ds.repos().stream().noneMatch(r -> r.slug().equals(e.repo()))) {
                throw new IllegalArgumentException("Example " + e.id() + " references unknown repo " + e.repo());
            }
        }
        return ds;
    }
}
