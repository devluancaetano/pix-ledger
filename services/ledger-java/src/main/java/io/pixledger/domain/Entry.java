package io.pixledger.domain;

import java.time.Instant;

/** One line of an account statement. Every balance change writes exactly one entry. */
public record Entry(
        String accountId,
        String referenceId,
        EntryType type,
        long amountCents,
        String counterpartyAccountId,
        Instant createdAt) {
}
