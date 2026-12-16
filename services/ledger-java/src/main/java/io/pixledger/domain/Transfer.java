package io.pixledger.domain;

import java.time.Instant;

public record Transfer(
        String id,
        String fromAccountId,
        String toAccountId,
        long amountCents,
        String description,
        Instant createdAt) {
}
