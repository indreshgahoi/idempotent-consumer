package com.finedge.chargerecovery.domain.port;

import java.time.Duration;

/**
 * Outbound port: atomically claims idempotency keys so that at-least-once
 * delivery produces at-most-once side effects.
 *
 * <p>The contract every implementation must honour:
 * <ul>
 *   <li>{@link #tryClaim} is ATOMIC — for a given key, at most one caller
 *       receives {@link ClaimOutcome#ACQUIRED} while the key is unclaimed or
 *       its lease has expired. No read-then-write race is acceptable.</li>
 *   <li>A claim carries a lease. If the claimant crashes before calling
 *       {@link #markDone} or {@link #markFailed}, the key becomes claimable
 *       again once the lease expires — this is how a dead worker's claim is
 *       reclaimed without a locking service or a human.</li>
 *   <li>{@link #markDone} and {@link #markFailed} must only succeed if the
 *       caller still holds the claim (state is still IN_PROGRESS). If the
 *       lease expired and another worker re-claimed the key, this call must
 *       be rejected — otherwise a "zombie" worker that wakes up late could
 *       stomp on the second worker's result.</li>
 * </ul>
 */
public interface IdempotencyStore {

    /**
     * Attempt to claim {@code key} for processing.
     *
     * @param key   business idempotency key (e.g. chargeId) — never the queue messageId
     * @param lease how long the claim is held before a crashed worker's claim expires;
     *              must comfortably exceed the worst-case effect duration
     */
    ClaimOutcome tryClaim(String key, Duration lease);

    /** Mark the effect complete. Later deliveries of {@code key} will be dropped as duplicates. */
    void markDone(String key, String effectResult);

    /** Mark the effect permanently failed. Later deliveries should route to the DLQ / an operator. */
    void markFailed(String key, String reason);
}
