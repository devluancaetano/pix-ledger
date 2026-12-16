package io.pixledger.domain;

public enum EntryType {
    DEBIT, CREDIT, DEPOSIT;

    /** Signed effect of an entry of this type on the account balance. */
    public long signed(long amountCents) {
        return this == DEBIT ? -amountCents : amountCents;
    }
}
