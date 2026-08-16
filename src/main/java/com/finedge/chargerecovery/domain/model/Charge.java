package com.finedge.chargerecovery.domain.model;

import java.util.Objects;

/** A single pre-debit charge due against a customer account, as raised by the upstream billing system. */
public record Charge(ChargeId chargeId, String accountId, ChargeType chargeType, Money amount) {

    public Charge {
        Objects.requireNonNull(chargeId, "chargeId");
        Objects.requireNonNull(chargeType, "chargeType");
        Objects.requireNonNull(amount, "amount");
        if (accountId == null || accountId.isBlank()) {
            throw new IllegalArgumentException("accountId must not be blank");
        }
    }
}
