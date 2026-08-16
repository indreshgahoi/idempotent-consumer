package com.finedge.chargerecovery.domain.port;

/** Outcome of attempting to claim an idempotency key via {@link IdempotencyStore#tryClaim}. */
public enum ClaimOutcome {
    /** We won the claim: perform the side effect, then markDone/markFailed. */
    ACQUIRED,
    /** Effect already completed by a prior delivery. */
    DUPLICATE_DONE,
    /** Another live worker holds the claim; its lease has not expired. */
    DUPLICATE_IN_PROGRESS,
    /** Key was marked permanently failed by a prior delivery. */
    DUPLICATE_FAILED
}
