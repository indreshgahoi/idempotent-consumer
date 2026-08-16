package com.finedge.chargerecovery.domain.model;

/**
 * The recorded outcome of a successfully claimed charge, persisted as the
 * idempotency store's {@code effectResult}. Note there is no "debited but
 * not notified" ambiguity to worry about at the debit step: a debit failure
 * is a permanent failure of the whole charge (see {@link RecoveryOutcome#FAILED}).
 * Notification failure, by contrast, does not roll back or retry the debit —
 * see {@code ChargeRecoveryService} for why.
 */
public enum ChargeStatus {
    DEBITED_AND_NOTIFIED,
    DEBITED_NOTIFICATION_FAILED
}
