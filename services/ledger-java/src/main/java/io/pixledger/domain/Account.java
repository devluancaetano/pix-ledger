package io.pixledger.domain;

import java.time.Instant;

public record Account(String id, String ownerId, long balanceCents, Instant createdAt) {
}
