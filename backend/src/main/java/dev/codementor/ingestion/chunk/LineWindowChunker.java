package dev.codementor.ingestion.chunk;

import java.util.ArrayList;
import java.util.List;

// Splits any text into overlapping line windows bounded by a token budget.
// Used for non-Java code, config files, and as the fallback when Java fails to parse.
// Overlap (e.g. 15%) means a function that straddles a window boundary is still fully visible in one window.
public class LineWindowChunker {

    private final int maxTokens;
    private final double overlap;

    // maxTokens = budget per window; overlap = fraction of each window repeated at the start of the next.
    public LineWindowChunker(int maxTokens, double overlap) {
        if (maxTokens <= 0 || overlap < 0 || overlap >= 1) {
            throw new IllegalArgumentException("maxTokens must be > 0 and 0 <= overlap < 1");
        }
        this.maxTokens = maxTokens;
        this.overlap = overlap;
    }

    // Chunks a whole file into WINDOW chunks.
    public List<Chunk> chunk(String path, String language, String text) {
        String[] lines = SourceLines.split(text);
        List<Chunk> chunks = new ArrayList<>();
        String header = "// File: " + path;
        for (int[] w : windows(lines, 0, lines.length, maxTokens, overlap)) {
            int start = w[0];
            int end = w[1];
            if (SourceLines.isBlank(lines, start, end)) {
                continue;
            }
            chunks.add(new Chunk(path, language, ChunkKind.WINDOW, path + ":L" + start + "-L" + end,
                    start, end, header, SourceLines.slice(lines, start, end)));
        }
        return chunks;
    }

    // Computes window boundaries over lines[from..to) (0-based, exclusive) and returns 1-based inclusive [start,end] pairs.
    // Each window takes lines until the token budget is reached (always at least one line, so a huge single
    // line still progresses), then the next window starts `overlap` of the way back.
    public static List<int[]> windows(String[] lines, int from, int to, int maxTokens, double overlap) {
        List<int[]> result = new ArrayList<>();
        int i = from;
        while (i < to) {
            int tokens = 0;
            int j = i;
            while (j < to && (j == i || tokens + TokenEstimator.estimateLine(lines[j]) <= maxTokens)) {
                tokens += TokenEstimator.estimateLine(lines[j]);
                j++;
            }
            result.add(new int[] {i + 1, j});
            if (j >= to) {
                break;
            }
            int overlapLines = (int) Math.floor((j - i) * overlap);
            i = Math.max(j - overlapLines, i + 1);
        }
        return result;
    }
}
