package io.pixledger.domain;

/** Business errors and the HTTP status each one maps to at the API edge. */
public enum ErrorCode {
    INVALID_REQUEST(400),
    ACCOUNT_NOT_FOUND(404),
    IDEMPOTENCY_CONFLICT(409),
    CONCURRENT_UPDATE(409),
    INSUFFICIENT_FUNDS(422);

    private final int httpStatus;

    ErrorCode(int httpStatus) {
        this.httpStatus = httpStatus;
    }

    public int httpStatus() {
        return httpStatus;
    }
}
