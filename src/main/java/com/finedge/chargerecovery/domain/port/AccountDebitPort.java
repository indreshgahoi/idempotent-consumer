package com.finedge.chargerecovery.domain.port;

import com.finedge.chargerecovery.domain.model.ChargeId;
import com.finedge.chargerecovery.domain.model.Money;

/**
 * Outbound port to the core-banking debit API.
 *
 * <p>Implementations MUST pass {@code chargeId} through as the core-banking
 * API's own idempotency key (most core-banking debit APIs accept one). That
 * closes the crash window described in the README: if this process dies
 * after the debit succeeds but before {@code markDone} runs, the redelivered
 * message will call this method again with the same {@code chargeId} — and
 * the core-banking system, not this service, is the one that ultimately
 * guarantees the second call is a no-op.
 */
public interface AccountDebitPort {

    /**
     * @throws RuntimeException if the debit fails in a way that must not be retried
     *                          (e.g. account closed). This marks the charge permanently
     *                          FAILED and routes it to the DLQ.
     */
    void debit(ChargeId chargeId, String accountId, Money amount);
}
