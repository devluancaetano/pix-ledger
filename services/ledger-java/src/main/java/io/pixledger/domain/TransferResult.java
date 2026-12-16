package io.pixledger.domain;

/** replayed = true when the same Idempotency-Key and body were seen before and nothing new was written. */
public record TransferResult(Transfer transfer, boolean replayed) {
}
