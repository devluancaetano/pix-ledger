package io.pixledger.domain;

import java.util.regex.Pattern;

/** Client-chosen key, scoped per caller so two users can never collide. */
public record IdempotencyKey(String ownerId, String value) {

    private static final Pattern FORMAT = Pattern.compile("[A-Za-z0-9_-]{8,64}");

    public static IdempotencyKey of(String ownerId, String value) {
        if (value == null || !FORMAT.matcher(value).matches()) {
            throw LedgerException.invalid(
                    "Idempotency-Key header is required: 8-64 characters of letters, digits, '-' or '_' (a UUID works)");
        }
        return new IdempotencyKey(ownerId, value);
    }
}
