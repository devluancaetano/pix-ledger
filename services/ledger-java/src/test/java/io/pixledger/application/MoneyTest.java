package io.pixledger.application;

import io.pixledger.domain.LedgerException;
import io.pixledger.domain.Money;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class MoneyTest {

    @Test
    void parsesDecimalStringsIntoCents() {
        assertEquals(15025, Money.parse("150.25").cents());
        assertEquals(1000, Money.parse("10").cents());
        assertEquals(10, Money.parse("0.1").cents());
        assertEquals("150.25", Money.parse(" 150.25 ").toString());
    }

    @Test
    void rejectsInvalidAmounts() {
        for (String bad : new String[]{"0", "-1.00", "1.001", "abc", "", "1e3x", "10000000.01"}) {
            assertThrows(LedgerException.class, () -> Money.parse(bad), bad);
        }
    }

    @Test
    void formatsCents() {
        assertEquals("0.05", Money.format(5));
        assertEquals("1234.50", Money.format(123450));
    }
}
