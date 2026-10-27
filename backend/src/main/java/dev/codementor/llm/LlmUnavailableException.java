package dev.codementor.llm;

// Thrown when every provider in the fallback chain failed (or none is configured). Mapped to HTTP 503.
public class LlmUnavailableException extends RuntimeException {

    // Creates the exception, keeping the last provider error as the cause for logs.
    public LlmUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
