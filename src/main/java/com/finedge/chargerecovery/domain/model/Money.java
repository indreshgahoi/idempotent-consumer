package com.finedge.chargerecovery.domain.model;

import java.math.BigDecimal;
import java.util.Currency;
import java.util.Objects;

/** An amount of money in a specific currency. Never negative — a charge recovers money, it doesn't refund it. */
public record Money(BigDecimal amount, Currency currency) {

    public Money {
        Objects.requireNonNull(amount, "amount");
        Objects.requireNonNull(currency, "currency");
        if (amount.signum() < 0) {
            throw new IllegalArgumentException("amount must not be negative: " + amount);
        }
    }

    public static Money of(String amount, String currencyCode) {
        return new Money(new BigDecimal(amount), Currency.getInstance(currencyCode));
    }

    // BigDecimal's generated equals()/hashCode() would be scale-sensitive
    // (25.00 != 25.0), which is the wrong notion of equality for an amount
    // of money — compare numeric value via compareTo instead.
    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof Money other)) return false;
        return amount.compareTo(other.amount) == 0 && currency.equals(other.currency);
    }

    @Override
    public int hashCode() {
        return Objects.hash(amount.stripTrailingZeros(), currency);
    }

    @Override
    public String toString() {
        return currency.getCurrencyCode() + " " + amount.toPlainString();
    }
}
