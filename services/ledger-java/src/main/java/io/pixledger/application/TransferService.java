package io.pixledger.application;

import io.pixledger.domain.Account;
import io.pixledger.domain.IdempotencyKey;
import io.pixledger.domain.LedgerException;
import io.pixledger.domain.LedgerRepository;
import io.pixledger.domain.Money;
import io.pixledger.domain.Transfer;
import io.pixledger.domain.TransferResult;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.HexFormat;
import java.util.function.Supplier;

public final class TransferService {

    static final int MAX_DESCRIPTION_LENGTH = 140;

    private final LedgerRepository repository;
    private final Clock clock;
    private final Supplier<String> ids;

    public TransferService(LedgerRepository repository, Clock clock, Supplier<String> ids) {
        this.repository = repository;
        this.clock = clock;
        this.ids = ids;
    }

    public TransferResult transfer(String callerId, String idempotencyKey, TransferCommand command) {
        IdempotencyKey key = IdempotencyKey.of(callerId, idempotencyKey);
        String from = requireId(command.fromAccountId(), "fromAccountId");
        String to = requireId(command.toAccountId(), "toAccountId");
        Money amount = Money.parse(command.amount());
        String description = normalizeDescription(command.description());

        if (from.equals(to)) {
            throw LedgerException.invalid("source and destination accounts must be different");
        }

        Account source = repository.findAccount(from)
                .filter(account -> account.ownerId().equals(callerId))
                .orElseThrow(() -> LedgerException.accountNotFound(from));

        Transfer transfer = new Transfer(ids.get(), source.id(), to, amount.cents(), description, clock.instant());
        return repository.transfer(transfer, key, requestHash(from, to, amount, description));
    }

    /**
     * Fingerprint of what the client asked for. Reusing a key with a different
     * fingerprint is rejected instead of silently returning the old transfer.
     */
    static String requestHash(String from, String to, Money amount, String description) {
        String canonical = String.join("|", from, to, Long.toString(amount.cents()), description);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    private static String requireId(String value, String field) {
        if (value == null || value.isBlank()) {
            throw LedgerException.invalid(field + " is required");
        }
        return value.trim();
    }

    private static String normalizeDescription(String description) {
        if (description == null) {
            return "";
        }
        String trimmed = description.strip();
        if (trimmed.length() > MAX_DESCRIPTION_LENGTH) {
            throw LedgerException.invalid("description must be at most " + MAX_DESCRIPTION_LENGTH + " characters");
        }
        return trimmed;
    }
}
