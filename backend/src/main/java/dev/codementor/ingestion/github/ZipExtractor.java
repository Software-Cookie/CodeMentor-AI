package dev.codementor.ingestion.github;

import dev.codementor.ingestion.RepoFile;
import dev.codementor.ingestion.chunk.Languages;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

// Extracts indexable text files from a GitHub zipball entirely in memory (nothing is written to disk).
// Defences:
//   * zip-slip: entry names with "..", absolute paths, backslashes or control characters are rejected;
//   * zip bombs: per-file and total uncompressed byte limits, enforced while reading (not trusting headers);
//   * noise: vendored/build directories, lock files, binaries (NUL bytes / invalid UTF-8) and minified files are skipped.
public final class ZipExtractor {

    // Size and count limits applied during extraction.
    public record Limits(int maxFiles, long maxFileBytes, long maxTotalBytes, Set<String> skipDirectories) {
    }

    private ZipExtractor() {
    }

    // Returns the text files of the archive; GitHub zipballs have one top-level folder, which is stripped.
    public static List<RepoFile> extract(byte[] zip, Limits limits) throws IOException {
        List<RepoFile> files = new ArrayList<>();
        long total = 0;
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
            ZipEntry entry;
            while ((entry = in.getNextEntry()) != null) {
                if (entry.isDirectory()) {
                    continue;
                }
                String path = safePath(stripRoot(entry.getName()));
                if (path == null || inSkippedDirectory(path, limits.skipDirectories())) {
                    continue;
                }
                String language = Languages.detect(path);
                if (language == null) {
                    continue;
                }
                byte[] data = readLimited(in, limits.maxFileBytes());
                if (data == null) {
                    continue;
                }
                total += data.length;
                if (total > limits.maxTotalBytes()) {
                    throw new IOException("Repository exceeds the maximum uncompressed size of " + limits.maxTotalBytes() + " bytes");
                }
                String text = decodeText(data);
                if (text == null || looksMinified(text)) {
                    continue;
                }
                files.add(new RepoFile(path, language, text));
                if (files.size() >= limits.maxFiles()) {
                    break;
                }
            }
        }
        return files;
    }

    // Removes the "owner-repo-sha/" prefix that GitHub adds to every entry.
    static String stripRoot(String name) {
        String normalized = name.replace('\\', '/');
        int slash = normalized.indexOf('/');
        return slash >= 0 ? normalized.substring(slash + 1) : normalized;
    }

    // Returns a normalised relative path, or null if the name is unsafe.
    static String safePath(String name) {
        if (name == null || name.isEmpty() || name.startsWith("/") || name.contains("\\") || name.length() > 500) {
            return null;
        }
        for (String segment : name.split("/")) {
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
                return null;
            }
        }
        for (int i = 0; i < name.length(); i++) {
            if (Character.isISOControl(name.charAt(i))) {
                return null;
            }
        }
        return name;
    }

    // True when any directory segment is in the skip list (node_modules, build, .git, ...).
    static boolean inSkippedDirectory(String path, Set<String> skip) {
        String[] segments = path.split("/");
        for (int i = 0; i < segments.length - 1; i++) {
            if (skip.contains(segments[i].toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    // Reads the current entry up to `max` bytes; returns null (and drains nothing more) if it is larger.
    static byte[] readLimited(InputStream in, long max) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        long read = 0;
        int n;
        while ((n = in.read(buf)) > 0) {
            read += n;
            if (read > max) {
                return null;
            }
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    // Strict UTF-8 decode; NUL bytes or invalid sequences mean "binary", so the file is skipped.
    static String decodeText(byte[] data) {
        for (byte b : data) {
            if (b == 0) {
                return null;
            }
        }
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(data)).toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    // Minified/generated files have very long lines and add noise to retrieval.
    static boolean looksMinified(String text) {
        int lines = 1;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '\n') {
                lines++;
            }
        }
        return text.length() > 5_000 && text.length() / lines > 400;
    }
}
