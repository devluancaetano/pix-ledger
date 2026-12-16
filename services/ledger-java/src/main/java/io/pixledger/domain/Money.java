package io.pixledger.domain;

import java.math.BigDecimal;

/**
 * A positive amount in BRL, stored as whole cents.
 * Amounts travel as strings ("150.25") and are parsed with BigDecimal,
 * so no value ever passes through a binary floating-point type.
 */
public record Money(long cents) {

    /** Upper bound for a single operation: R$ 1.000.000,00. */
    public static final long MAX_CENTS = 100_000_000L;

    public Money {
        if (cents <= 0) {
            throw LedgerException.invalid("amount must be greater than zero");
        }
        if (cents > MAX_CENTS) {
            throw LedgerException.invalid("amount exceeds the per-operation limit");
        }
    }

    public static Money parse(String value) {
        if (value == null || value.isBlank()) {
            throw LedgerException.invalid("amount is required");
        }
        final BigDecimal decimal;
        try {
            decimal = new BigDecimal(value.trim());
        } catch (NumberFormatException e) {
            throw LedgerException.invalid("amount must be a decimal string such as \"150.25\"");
        }
        if (decimal.scale() > 2) {
            throw LedgerException.invalid("amount must have at most 2 decimal places");
        }
        try {
            return new Money(decimal.movePointRight(2).longValueExact());
        } catch (ArithmeticException e) {
            throw LedgerException.invalid("amount is out of range");
        }
    }

    public static String format(long cents) {
        return BigDecimal.valueOf(cents, 2).toPlainString();
    }

    @Override
    public String toString() {
        return format(cents);
    }
}
