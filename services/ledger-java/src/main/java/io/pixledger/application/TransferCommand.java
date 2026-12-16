package io.pixledger.application;

/** Raw transfer input as received from the API, before validation. */
public record TransferCommand(String fromAccountId, String toAccountId, String amount, String description) {
}
