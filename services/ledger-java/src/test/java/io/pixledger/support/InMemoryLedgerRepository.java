package io.pixledger.support;

import io.pixledger.domain.Account;
import io.pixledger.domain.Entry;
import io.pixledger.domain.EntryType;
import io.pixledger.domain.IdempotencyKey;
import io.pixledger.domain.LedgerException;
import io.pixledger.domain.LedgerRepository;
import io.pixledger.domain.Transfer;
import io.pixledger.domain.TransferResult;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Test double with the same contract as the DynamoDB repository: all-or-nothing transfers. */
public final class InMemoryLedgerRepository implements LedgerRepository {

    private record IdempotencyRecord(String transferId, String requestHash) {
    }

    private final Map<String, Account> accounts = new HashMap<>();
    private final Map<String, Transfer> transfers = new HashMap<>();
    private final Map<IdempotencyKey, IdempotencyRecord> idempotency = new HashMap<>();
    private final List<Entry> entries = new ArrayList<>();

    @Override
    public synchronized void createAccount(Account account) {
        if (accounts.putIfAbsent(account.id(), account) != null) {
            throw new IllegalStateException("duplicate account " + account.id());
        }
    }

    @Override
    public synchronized Optional<Account> findAccount(String accountId) {
        return Optional.ofNullable(accounts.get(accountId));
    }

    @Override
    public synchronized TransferResult transfer(Transfer t, IdempotencyKey key, String requestHash) {
        IdempotencyRecord previous = idempotency.get(key);
        if (previous != null) {
            if (!previous.requestHash().equals(requestHash)) {
                throw LedgerException.idempotencyConflict();
            }
            return new TransferResult(transfers.get(previous.transferId()), true);
        }
        Account from = accounts.get(t.fromAccountId());
        if (from == null) {
            throw LedgerException.accountNotFound(t.fromAccountId());
        }
        if (from.balanceCents() < t.amountCents()) {
            throw LedgerException.insufficientFunds();
        }
        Account to = accounts.get(t.toAccountId());
        if (to == null) {
            throw LedgerException.accountNotFound(t.toAccountId());
        }
        accounts.put(from.id(), withBalance(from, from.balanceCents() - t.amountCents()));
        accounts.put(to.id(), withBalance(to, to.balanceCents() + t.amountCents()));
        transfers.put(t.id(), t);
        idempotency.put(key, new IdempotencyRecord(t.id(), requestHash));
        entries.add(new Entry(from.id(), t.id(), EntryType.DEBIT, t.amountCents(), to.id(), t.createdAt()));
        entries.add(new Entry(to.id(), t.id(), EntryType.CREDIT, t.amountCents(), from.id(), t.createdAt()));
        return new TransferResult(t, false);
    }

    @Override
    public synchronized void deposit(Entry deposit) {
        Account account = accounts.get(deposit.accountId());
        if (account == null) {
            throw LedgerException.accountNotFound(deposit.accountId());
        }
        accounts.put(account.id(), withBalance(account, account.balanceCents() + deposit.amountCents()));
        entries.add(deposit);
    }

    @Override
    public synchronized List<Entry> statement(String accountId, int limit) {
        // Newest first; entries written at the same instant keep reverse insertion order.
        List<Entry> reversed = new ArrayList<>(entries);
        java.util.Collections.reverse(reversed);
        return reversed.stream()
                .filter(e -> e.accountId().equals(accountId))
                .sorted(Comparator.comparing(Entry::createdAt).reversed())
                .limit(limit)
                .toList();
    }

    public synchronized int transferCount() {
        return transfers.size();
    }

    private static Account withBalance(Account a, long balance) {
        return new Account(a.id(), a.ownerId(), balance, a.createdAt());
    }
}
