package dev.codementor.common;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

// Hashing helpers. SHA-256 of file content drives idempotent re-ingestion (unchanged file = same hash = skip).
public final class Hashing {

    private Hashing() {
    }

    // Returns the lowercase hex SHA-256 of a UTF-8 string.
    public static String sha256(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }
}
