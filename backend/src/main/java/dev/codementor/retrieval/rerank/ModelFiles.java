package dev.codementor.retrieval.rerank;

import dev.codementor.common.Hashing;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

// Resolves model files from a URI: local path / file: URI are used directly; http(s) URLs are downloaded once
// into a cache directory (atomic rename so a crashed download never leaves a half-written model behind).
// The production Docker image pre-downloads models at build time, so cold starts never hit the network.
public final class ModelFiles {

    private static final Logger log = LoggerFactory.getLogger(ModelFiles.class);

    private ModelFiles() {
    }

    // Cache file name derived from the URI ("cross-encoder-3f2a9c1b7d4e.onnx"), so switching models (e.g. fp32 to
    // int8) never silently reuses a previously downloaded, different file.
    public static String cacheName(String prefix, String uri) {
        String ext = uri.endsWith(".json") ? ".json" : ".onnx";
        return prefix + "-" + Hashing.sha256(uri).substring(0, 12) + ext;
    }

    // Returns a local path for the given model URI, downloading it into cacheDir/fileName if needed.
    public static Path ensure(String uri, String cacheDir, String fileName) {
        try {
            if (uri.startsWith("file:")) {
                return Path.of(URI.create(uri));
            }
            if (!uri.startsWith("http://") && !uri.startsWith("https://")) {
                return Path.of(uri);
            }
            Path dir = Path.of(cacheDir);
            Files.createDirectories(dir);
            Path target = dir.resolve(fileName);
            if (Files.exists(target) && Files.size(target) > 0) {
                return target;
            }
            log.info("Downloading model file {} -> {}", uri, target);
            HttpClient client = HttpClient.newBuilder()
                    .followRedirects(HttpClient.Redirect.NORMAL)
                    .connectTimeout(Duration.ofSeconds(20))
                    .build();
            HttpRequest request = HttpRequest.newBuilder(URI.create(uri)).timeout(Duration.ofMinutes(10)).GET().build();
            HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
            if (response.statusCode() != 200) {
                throw new IOException("HTTP " + response.statusCode() + " downloading " + uri);
            }
            Path tmp = Files.createTempFile(dir, fileName, ".part");
            try (InputStream in = response.body()) {
                Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
            }
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            return target;
        } catch (IOException e) {
            throw new UncheckedIOException("Could not obtain model file " + uri, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while downloading " + uri, e);
        }
    }
}
