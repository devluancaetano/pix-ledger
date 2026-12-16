package io.pixledger.domain;

public class LedgerException extends RuntimeException {
    private final ErrorCode code;

    public LedgerException(ErrorCode code, String message) {
        super(message);
        this.code = code;
    }

    public ErrorCode code() {
        return code;
    }

    public static LedgerException invalid(String message) {
        return new LedgerException(ErrorCode.INVALID_REQUEST, message);
    }

    /**
     * Also used when the account exists but belongs to someone else, so callers
     * cannot discover other people's account ids by probing.
     */
    public static LedgerException accountNotFound(String accountId) {
        return new LedgerException(ErrorCode.ACCOUNT_NOT_FOUND, "account " + accountId + " not found");
    }

    public static LedgerException insufficientFunds() {
        return new LedgerException(ErrorCode.INSUFFICIENT_FUNDS, "insufficient funds");
    }

    public static LedgerException idempotencyConflict() {
        return new LedgerException(ErrorCode.IDEMPOTENCY_CONFLICT,
                "Idempotency-Key was already used with a different request body");
    }

    public static LedgerException concurrentUpdate() {
        return new LedgerException(ErrorCode.CONCURRENT_UPDATE,
                "account was updated concurrently; retry with the same Idempotency-Key");
    }
}
