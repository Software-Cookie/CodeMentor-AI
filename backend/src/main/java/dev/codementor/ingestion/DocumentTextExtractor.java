package dev.codementor.ingestion;

import dev.codementor.common.ApiException;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import org.apache.tika.Tika;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.parser.AutoDetectParser;
import org.apache.tika.parser.ParseContext;
import org.apache.tika.sax.BodyContentHandler;
import org.springframework.stereotype.Component;

// Turns uploaded documents into plain text with Apache Tika (PDF via PDFBox, DOCX via POI); MD/TXT are read as UTF-8.
// The declared extension must match the content type Tika detects from the bytes, so a renamed executable is rejected.
@Component
public class DocumentTextExtractor {

    private static final int MAX_CHARS = 5_000_000;

    private static final Map<String, String> EXPECTED_MIME = Map.of(
            "pdf", "application/pdf",
            "docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document");

    private final Tika tika = new Tika();

    // Extracts text from one uploaded file and returns it as a RepoFile under docs/<filename>.
    public RepoFile extract(String originalName, byte[] bytes) {
        String fileName = sanitizeFileName(originalName);
        String ext = extension(fileName);
        String text;
        String language;
        switch (ext) {
            case "md", "markdown" -> {
                text = new String(bytes, StandardCharsets.UTF_8);
                language = "markdown";
            }
            case "txt" -> {
                text = new String(bytes, StandardCharsets.UTF_8);
                language = "text";
            }
            case "pdf", "docx" -> {
                String detected = tika.detect(bytes, fileName);
                if (!EXPECTED_MIME.get(ext).equals(detected)) {
                    throw ApiException.badRequest("File content does not match its extension: " + fileName);
                }
                text = parseWithTika(bytes);
                language = ext;
            }
            default -> throw ApiException.badRequest("Unsupported file type (allowed: pdf, docx, md, txt): " + fileName);
        }
        if (text.isBlank()) {
            throw ApiException.badRequest("No extractable text in " + fileName);
        }
        return new RepoFile("docs/" + fileName, language, text);
    }

    // Runs Tika's auto-detecting parser with a character limit.
    private static String parseWithTika(byte[] bytes) {
        try (InputStream in = new ByteArrayInputStream(bytes)) {
            BodyContentHandler handler = new BodyContentHandler(MAX_CHARS);
            new AutoDetectParser().parse(in, handler, new Metadata(), new ParseContext());
            return handler.toString();
        } catch (Exception e) {
            throw ApiException.badRequest("Could not parse document: " + e.getClass().getSimpleName());
        }
    }

    // Keeps only safe characters in a file name (no paths, no traversal).
    static String sanitizeFileName(String name) {
        if (name == null || name.isBlank()) {
            throw ApiException.badRequest("Missing file name");
        }
        String base = name.replace('\\', '/');
        base = base.substring(base.lastIndexOf('/') + 1);
        String cleaned = base.replaceAll("[^A-Za-z0-9._ -]", "_").strip();
        if (cleaned.isEmpty() || cleaned.startsWith(".") || cleaned.length() > 150) {
            throw ApiException.badRequest("Invalid file name");
        }
        return cleaned.replace(' ', '_');
    }

    // Lowercase extension without the dot.
    private static String extension(String fileName) {
        int dot = fileName.lastIndexOf('.');
        return dot < 0 ? "" : fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
    }
}
