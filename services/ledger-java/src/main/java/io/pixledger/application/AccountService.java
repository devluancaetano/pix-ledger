package io.pixledger.application;

import io.pixledger.domain.Account;
import io.pixledger.domain.Entry;
import io.pixledger.domain.EntryType;
import io.pixledger.domain.LedgerException;
import io.pixledger.domain.LedgerRepository;
import io.pixledger.domain.Money;

import java.time.Clock;
import java.util.List;
import java.util.function.Supplier;

public final class AccountService {

    /** Sandbox deposits are capped at R$ 10.000,00 each; real money would arrive through payment rails. */
    static final long MAX_SANDBOX_DEPOSIT_CENTS = 1_000_000L;
    static final int MAX_STATEMENT_LIMIT = 100;

    private final LedgerRepository repository;
    private final Clock clock;
    private final Supplier<String> ids;

    public AccountService(LedgerRepository repository, Clock clock, Supplier<String> ids) {
        this.repository = repository;
        this.clock = clock;
        this.ids = ids;
    }

    public Account open(String callerId) {
        Account account = new Account(ids.get(), callerId, 0L, clock.instant());
        repository.createAccount(account);
        return account;
    }

    public Account get(String callerId, String accountId) {
        return ownedAccount(callerId, accountId);
    }

    public Account deposit(String callerId, String accountId, String amount) {
        Account account = ownedAccount(callerId, accountId);
        Money money = Money.parse(amount);
        if (money.cents() > MAX_SANDBOX_DEPOSIT_CENTS) {
            throw LedgerException.invalid("sandbox deposits are limited to 10000.00 per operation");
        }
        repository.deposit(new Entry(account.id(), ids.get(), EntryType.DEPOSIT, money.cents(), null, clock.instant()));
        return ownedAccount(callerId, accountId);
    }

    public List<Entry> statement(String callerId, String accountId, int limit) {
        ownedAccount(callerId, accountId);
        if (limit < 1 || limit > MAX_STATEMENT_LIMIT) {
            throw LedgerException.invalid("limit must be between 1 and " + MAX_STATEMENT_LIMIT);
        }
        return repository.statement(accountId, limit);
    }

    private Account ownedAccount(String callerId, String accountId) {
        return repository.findAccount(accountId)
                .filter(account -> account.ownerId().equals(callerId))
                .orElseThrow(() -> LedgerException.accountNotFound(accountId));
    }
}
