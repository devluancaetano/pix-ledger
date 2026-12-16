package io.pixledger.api;

import io.pixledger.domain.Account;
import io.pixledger.domain.Entry;
import io.pixledger.domain.Money;
import io.pixledger.domain.Transfer;

import java.util.List;

/** JSON shapes. Money leaves the API as a decimal string, never as a float. */
public final class Views {

    private Views() {
    }

    public record AccountView(String accountId, String balance, String currency, String createdAt) {
        static AccountView of(Account a) {
            return new AccountView(a.id(), Money.format(a.balanceCents()), "BRL", a.createdAt().toString());
        }
    }

    public record TransferView(String transferId, String fromAccountId, String toAccountId, String amount,
                        String currency, String description, String createdAt) {
        static TransferView of(Transfer t) {
            return new TransferView(t.id(), t.fromAccountId(), t.toAccountId(), Money.format(t.amountCents()),
                    "BRL", t.description(), t.createdAt().toString());
        }
    }

    public record EntryView(String referenceId, String type, String amount, String counterpartyAccountId, String createdAt) {
        static EntryView of(Entry e) {
            return new EntryView(e.referenceId(), e.type().name(), Money.format(e.amountCents()),
                    e.counterpartyAccountId(), e.createdAt().toString());
        }
    }

    public record StatementView(String accountId, List<EntryView> entries) {
    }

    public record ErrorView(String error, String message) {
    }

    public record DepositBody(String amount) {
    }

    public record TransferBody(String fromAccountId, String toAccountId, String amount, String description) {
    }
}
