package io.pixledger.application;

import io.pixledger.domain.Account;
import io.pixledger.domain.EntryType;
import io.pixledger.domain.ErrorCode;
import io.pixledger.domain.LedgerException;
import io.pixledger.domain.TransferResult;
import io.pixledger.support.InMemoryLedgerRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TransferServiceTest {

    private static final String ALICE = "user-alice";
    private static final String BOB = "user-bob";
    private static final String KEY = "key-0000-0001";

    private InMemoryLedgerRepository repo;
    private AccountService accounts;
    private TransferService transfers;
    private Account alice;
    private Account bob;

    @BeforeEach
    void setUp() {
        repo = new InMemoryLedgerRepository();
        Clock clock = Clock.fixed(Instant.parse("2026-12-10T12:00:00Z"), ZoneOffset.UTC);
        AtomicInteger seq = new AtomicInteger();
        accounts = new AccountService(repo, clock, () -> "id-" + seq.incrementAndGet());
        transfers = new TransferService(repo, clock, () -> "tx-" + seq.incrementAndGet());
        alice = accounts.open(ALICE);
        bob = accounts.open(BOB);
        accounts.deposit(ALICE, alice.id(), "100.00");
    }

    @Test
    void movesMoneyAndWritesOneEntryPerSide() {
        TransferResult result = transfers.transfer(ALICE, KEY,
                new TransferCommand(alice.id(), bob.id(), "30.50", "pizza"));

        assertFalse(result.replayed());
        assertEquals(6950, balance(ALICE, alice));
        assertEquals(3050, balance(BOB, bob));
        assertEquals(EntryType.DEBIT, accounts.statement(ALICE, alice.id(), 1).get(0).type());
        assertEquals(EntryType.CREDIT, accounts.statement(BOB, bob.id(), 1).get(0).type());
    }

    @Test
    void retryWithSameKeyAndBodyDoesNotChargeTwice() {
        var command = new TransferCommand(alice.id(), bob.id(), "30.00", "rent");
        TransferResult first = transfers.transfer(ALICE, KEY, command);
        TransferResult retry = transfers.transfer(ALICE, KEY, command);

        assertTrue(retry.replayed());
        assertEquals(first.transfer().id(), retry.transfer().id());
        assertEquals(7000, balance(ALICE, alice));
        assertEquals(1, repo.transferCount());
    }

    @Test
    void sameKeyWithDifferentBodyIsRejected() {
        transfers.transfer(ALICE, KEY, new TransferCommand(alice.id(), bob.id(), "30.00", "rent"));
        var e = assertThrows(LedgerException.class,
                () -> transfers.transfer(ALICE, KEY, new TransferCommand(alice.id(), bob.id(), "31.00", "rent")));
        assertEquals(ErrorCode.IDEMPOTENCY_CONFLICT, e.code());
    }

    @Test
    void keysAreScopedPerCaller() {
        accounts.deposit(BOB, bob.id(), "50.00");
        transfers.transfer(ALICE, KEY, new TransferCommand(alice.id(), bob.id(), "10.00", ""));
        TransferResult bobs = transfers.transfer(BOB, KEY, new TransferCommand(bob.id(), alice.id(), "5.00", ""));
        assertFalse(bobs.replayed());
    }

    @Test
    void rejectsInsufficientFundsWithoutSideEffects() {
        var e = assertThrows(LedgerException.class,
                () -> transfers.transfer(ALICE, KEY, new TransferCommand(alice.id(), bob.id(), "100.01", "")));
        assertEquals(ErrorCode.INSUFFICIENT_FUNDS, e.code());
        assertEquals(10000, balance(ALICE, alice));
        assertEquals(0, repo.transferCount());
    }

    @Test
    void cannotSpendFromSomeoneElsesAccount() {
        var e = assertThrows(LedgerException.class,
                () -> transfers.transfer(BOB, KEY, new TransferCommand(alice.id(), bob.id(), "1.00", "")));
        assertEquals(ErrorCode.ACCOUNT_NOT_FOUND, e.code());
    }

    @Test
    void rejectsUnknownDestinationAndSelfTransfer() {
        var missing = assertThrows(LedgerException.class,
                () -> transfers.transfer(ALICE, KEY, new TransferCommand(alice.id(), "nope", "1.00", "")));
        assertEquals(ErrorCode.ACCOUNT_NOT_FOUND, missing.code());

        var self = assertThrows(LedgerException.class,
                () -> transfers.transfer(ALICE, "key-0000-0002", new TransferCommand(alice.id(), alice.id(), "1.00", "")));
        assertEquals(ErrorCode.INVALID_REQUEST, self.code());
    }

    @Test
    void requiresAWellFormedIdempotencyKey() {
        for (String bad : new String[]{null, "", "short", "has spaces in it", "x".repeat(65)}) {
            var e = assertThrows(LedgerException.class,
                    () -> transfers.transfer(ALICE, bad, new TransferCommand(alice.id(), bob.id(), "1.00", "")));
            assertEquals(ErrorCode.INVALID_REQUEST, e.code());
        }
    }

    private long balance(String owner, Account account) {
        return accounts.get(owner, account.id()).balanceCents();
    }
}
