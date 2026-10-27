package dev.codementor.common;

import org.springframework.http.HttpStatus;

// A business error that maps directly to an HTTP status and a safe, user-facing message.
// Thrown by services; translated to JSON by GlobalExceptionHandler.
public class ApiException extends RuntimeException {

    private final HttpStatus status;

    // Creates an error with an HTTP status and a message that is safe to show to the client.
    public ApiException(HttpStatus status, String message) {
        super(message);
        this.status = status;
    }

    // HTTP status to return.
    public HttpStatus status() {
        return status;
    }

    // 404 helper.
    public static ApiException notFound(String what) {
        return new ApiException(HttpStatus.NOT_FOUND, what + " not found");
    }

    // 403 helper.
    public static ApiException forbidden(String message) {
        return new ApiException(HttpStatus.FORBIDDEN, message);
    }

    // 400 helper.
    public static ApiException badRequest(String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, message);
    }

    // 409 helper.
    public static ApiException conflict(String message) {
        return new ApiException(HttpStatus.CONFLICT, message);
    }
}
