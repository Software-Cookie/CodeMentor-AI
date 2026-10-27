package dev.codementor.ingestion.chunk;

import dev.codementor.config.AppProperties;
import java.util.List;
import org.springframework.stereotype.Service;

// Chooses the right chunking strategy for a file:
//   Java -> AST-aware (JavaParser), Markdown/text/PDF/DOCX -> heading-aware, everything else -> line windows.
@Service
public class ChunkingService {

    private final JavaAstChunker javaChunker;
    private final MarkdownChunker docChunker;
    private final LineWindowChunker lineChunker;

    // Builds the three chunkers from the configured token budgets.
    public ChunkingService(AppProperties props) {
        AppProperties.Ingestion cfg = props.ingestion();
        this.javaChunker = new JavaAstChunker(cfg.codeMaxTokens(), cfg.codeOverlap());
        this.docChunker = new MarkdownChunker(cfg.docTargetTokens(), cfg.docMinTokens(), cfg.docMaxTokens(), cfg.docOverlap());
        this.lineChunker = new LineWindowChunker(cfg.codeMaxTokens(), cfg.codeOverlap());
    }

    // Splits one file's content into chunks according to its language.
    public List<Chunk> chunk(String path, String language, String content) {
        if ("java".equals(language)) {
            return javaChunker.chunk(path, content);
        }
        if (Languages.isDocument(language)) {
            return docChunker.chunk(path, language, content);
        }
        return lineChunker.chunk(path, language, content);
    }
}
