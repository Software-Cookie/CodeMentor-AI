package dev.codementor.ingestion.chunk;

import java.util.Arrays;

// Utilities for working with source text as 1-based lines (the unit used by every citation [path:L10-L42]).
public final class SourceLines {

    private SourceLines() {
    }

    // Normalises line endings to \n so line numbers match regardless of the file's OS origin.
    public static String normalize(String text) {
        return text.replace("\r\n", "\n").replace('\r', '\n');
    }

    // Splits normalised text into lines; a trailing newline does not create an extra empty line.
    public static String[] split(String text) {
        String normalized = normalize(text);
        String[] lines = normalized.split("\n", -1);
        if (lines.length > 1 && lines[lines.length - 1].isEmpty()) {
            return Arrays.copyOf(lines, lines.length - 1);
        }
        return lines;
    }

    // Joins lines[startLine-1 .. endLine-1] (1-based, inclusive) with \n.
    public static String slice(String[] lines, int startLine, int endLine) {
        int from = Math.max(1, startLine);
        int to = Math.min(lines.length, endLine);
        if (from > to) {
            return "";
        }
        return String.join("\n", Arrays.copyOfRange(lines, from - 1, to));
    }

    // Estimated tokens of lines[from..to] (0-based, end exclusive).
    public static int tokens(String[] lines, int from, int to) {
        int total = 0;
        for (int i = from; i < to; i++) {
            total += TokenEstimator.estimateLine(lines[i]);
        }
        return total;
    }

    // True when every line in the 1-based inclusive range is blank.
    public static boolean isBlank(String[] lines, int startLine, int endLine) {
        for (int i = Math.max(1, startLine); i <= Math.min(lines.length, endLine); i++) {
            if (!lines[i - 1].isBlank()) {
                return false;
            }
        }
        return true;
    }
}
