package io.pixledger.domain;

import java.util.List;
import java.util.Optional;

/**
 * Persistence port. Implementations must make {@link #transfer} atomic:
 * the idempotency record, both balance changes, the transfer and both
 * statement entries are written together or not at all.
 */
public interface LedgerRepository {

    void createAccount(Account account);

    Optional<Account> findAccount(String accountId);

    /**
     * @throws LedgerException ACCOUNT_NOT_FOUND, INSUFFICIENT_FUNDS,
     *         IDEMPOTENCY_CONFLICT or CONCURRENT_UPDATE
     */
    TransferResult transfer(Transfer transfer, IdempotencyKey key, String requestHash);

    void deposit(Entry depositEntry);

    /** Newest first. */
    List<Entry> statement(String accountId, int limit);
}
