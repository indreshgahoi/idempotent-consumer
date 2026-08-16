package com.finedge.chargerecovery.domain.model;

import java.util.Objects;

/**
 * The business idempotency key: FinEdge's own charge identifier, assigned by
 * the upstream billing system when the charge was raised.
 *
 * <p>This is deliberately NOT the SQS {@code messageId}. The messageId is a
 * transport-layer artifact — it changes on producer retries and is a fresh
 * random value on every redrive, so keying on it would defeat deduplication
 * entirely. {@code chargeId} identifies the business fact ("charge #X is
 * owed"), which is exactly the granularity at which "don't do this twice"
 * needs to be enforced.
 */
public record ChargeId(String value) {

    public ChargeId {
        Objects.requireNonNull(value, "value");
        if (value.isBlank()) {
            throw new IllegalArgumentException("chargeId must not be blank");
        }
    }

    @Override
    public String toString() {
        return value;
    }
}
