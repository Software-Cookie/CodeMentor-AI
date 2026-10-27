package dev.codementor.llm;

import java.io.IOException;
import java.net.http.HttpTimeoutException;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.ai.retry.TransientAiException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.web.reactive.function.client.WebClientResponseException;

// Decides what the ModelRouter should do after a provider error:
//   RETRYABLE -> 429 rate limit, 5xx, timeouts, connection errors: retry with backoff, then fall back.
//   FALLBACK  -> other 4xx (bad key, unknown model, unsupported feature): skip retries, go to next provider.
public final class LlmErrorClassifier {

    // Spring AI's default error handler formats errors as "<status> <REASON> - <body>".
    private static final Pattern STATUS = Pattern.compile("^\\s*(?:HTTP\\s*)?(\\d{3})\\b");

    // The two possible decisions.
    public enum Kind { RETRYABLE, FALLBACK }

    private LlmErrorClassifier() {
    }

    // Walks the cause chain and classifies the first recognisable error.
    public static Kind classify(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            Integer status = statusOf(t);
            if (status != null) {
                return status == 429 || status >= 500 ? Kind.RETRYABLE : Kind.FALLBACK;
            }
            if (t instanceof TransientAiException
                    || t instanceof ResourceAccessException
                    || t instanceof WebClientRequestException
                    || t instanceof HttpTimeoutException
                    || t instanceof TimeoutException
                    || t instanceof IOException) {
                return Kind.RETRYABLE;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return Kind.FALLBACK;
    }

    // Extracts an HTTP status code from known exception types or from the message format.
    static Integer statusOf(Throwable t) {
        if (t instanceof WebClientResponseException w) {
            return w.getStatusCode().value();
        }
        if (t instanceof RestClientResponseException r) {
            return r.getStatusCode().value();
        }
        String message = t.getMessage();
        if (message != null) {
            Matcher m = STATUS.matcher(message);
            if (m.find()) {
                int code = Integer.parseInt(m.group(1));
                if (code >= 400 && code <= 599) {
                    return code;
                }
            }
        }
        return null;
    }
}
