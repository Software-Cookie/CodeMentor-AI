package dev.codementor.ingestion.chunk;

// Cheap token estimate: ~4 characters per token for English and code (BPE/WordPiece average).
// Chunk budgets only need to be approximately right, and this avoids loading a tokenizer per language (ADR-002).
public final class TokenEstimator {

    private TokenEstimator() {
    }

    // Estimated token count of a string (ceil(chars / 4)).
    public static int estimate(String text) {
        return text == null ? 0 : (text.length() + 3) / 4;
    }

    // Estimated tokens of a line plus its newline.
    public static int estimateLine(String line) {
        return estimate(line) + 1;
    }
}
