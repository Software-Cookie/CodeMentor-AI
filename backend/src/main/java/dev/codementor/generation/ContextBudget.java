package dev.codementor.generation;

import dev.codementor.ingestion.chunk.TokenEstimator;
import dev.codementor.retrieval.RetrievedChunk;
import java.util.ArrayList;
import java.util.List;

// Keeps the retrieved context inside the model's context window.
// Chunks arrive best-first (after re-ranking), so we keep a prefix of the list until the token budget is spent.
// The first chunk is always kept (truncated by lines if it alone exceeds the budget) so a question never loses all
// of its evidence. Without this, small local models (4k-token windows) reject the request outright.
public final class ContextBudget {

    // Approximate per-chunk overhead of the <source ...> tag and line-number prefixes.
    private static final int TAG_OVERHEAD_TOKENS = 25;

    private ContextBudget() {
    }

    // Returns the longest best-first prefix of chunks whose estimated size fits maxTokens.
    public static List<RetrievedChunk> fit(List<RetrievedChunk> chunks, int maxTokens) {
        List<RetrievedChunk> kept = new ArrayList<>();
        int used = 0;
        for (RetrievedChunk c : chunks) {
            int cost = cost(c);
            if (used + cost <= maxTokens) {
                kept.add(c);
                used += cost;
            } else if (kept.isEmpty()) {
                kept.add(truncate(c, maxTokens));
                break;
            } else {
                break;
            }
        }
        return kept;
    }

    // Estimated prompt tokens of one rendered chunk (content + ~2 tokens of line number per line + tag).
    static int cost(RetrievedChunk c) {
        int lines = c.content().isEmpty() ? 0 : c.content().split("\n", -1).length;
        return TokenEstimator.estimate(c.content()) + lines * 2 + TAG_OVERHEAD_TOKENS;
    }

    // Cuts a chunk down to the lines that fit, adjusting its end line so citations stay exact.
    static RetrievedChunk truncate(RetrievedChunk c, int maxTokens) {
        String[] lines = c.content().split("\n", -1);
        StringBuilder sb = new StringBuilder();
        int used = TAG_OVERHEAD_TOKENS;
        int keptLines = 0;
        for (String line : lines) {
            int lineCost = TokenEstimator.estimateLine(line) + 2;
            if (keptLines > 0 && used + lineCost > maxTokens) {
                break;
            }
            if (keptLines > 0) {
                sb.append('\n');
            }
            sb.append(line);
            used += lineCost;
            keptLines++;
        }
        int newEnd = "TYPE".equals(c.kind()) ? c.endLine() : c.startLine() + keptLines - 1;
        return new RetrievedChunk(c.id(), c.repoId(), c.path(), c.language(), c.kind(), c.symbol(), c.startLine(),
                newEnd, c.header(), sb.toString(), c.score());
    }
}
