package io.github.lanrewadge.ledger.domain;

import java.util.Map;
import org.springframework.http.HttpStatus;

/** Business rule violation that maps to an RFC 9457 problem response. */
public class LedgerException extends RuntimeException {

    private final HttpStatus status;
    private final String title;
    private final Map<String, Object> properties;

    private LedgerException(HttpStatus status, String title, String detail, Map<String, Object> properties) {
        super(detail);
        this.status = status;
        this.title = title;
        this.properties = properties;
    }

    public static LedgerException notFound(String detail) {
        return new LedgerException(HttpStatus.NOT_FOUND, "Not found", detail, Map.of());
    }

    public static LedgerException badRequest(String detail) {
        return new LedgerException(HttpStatus.BAD_REQUEST, "Invalid request", detail, Map.of());
    }

    public static LedgerException idempotencyConflict() {
        return new LedgerException(HttpStatus.CONFLICT, "Idempotency key reused",
                "This Idempotency-Key was already used with a different request body", Map.of());
    }

    public static LedgerException rejected(String title, String detail, Map<String, Object> properties) {
        return new LedgerException(HttpStatus.UNPROCESSABLE_CONTENT, title, detail, properties);
    }

    public HttpStatus status() {
        return status;
    }

    public String title() {
        return title;
    }

    public Map<String, Object> properties() {
        return properties;
    }
}
