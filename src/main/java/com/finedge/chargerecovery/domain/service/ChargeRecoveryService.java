package com.finedge.chargerecovery.domain.service;

import com.finedge.chargerecovery.domain.model.Charge;
import com.finedge.chargerecovery.domain.model.ChargeStatus;
import com.finedge.chargerecovery.domain.model.RecoveryOutcome;
import com.finedge.chargerecovery.domain.port.AccountDebitPort;
import com.finedge.chargerecovery.domain.port.ChargeRecoveryUseCase;
import com.finedge.chargerecovery.domain.port.ClaimOutcome;
import com.finedge.chargerecovery.domain.port.IdempotencyStore;
import com.finedge.chargerecovery.domain.port.NotificationPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;

/**
 * The claim &rarr; debit &rarr; notify &rarr; done orchestration. This class
 * has no Spring or AWS imports — it is wired entirely through ports, so it
 * can be unit tested with fakes and is honest about what it guarantees.
 */
public final class ChargeRecoveryService implements ChargeRecoveryUseCase {

    private static final Logger log = LoggerFactory.getLogger(ChargeRecoveryService.class);

    private final IdempotencyStore idempotencyStore;
    private final AccountDebitPort accountDebitPort;
    private final NotificationPort notificationPort;
    private final Duration lease;

    public ChargeRecoveryService(IdempotencyStore idempotencyStore,
                                  AccountDebitPort accountDebitPort,
                                  NotificationPort notificationPort,
                                  Duration lease) {
        this.idempotencyStore = idempotencyStore;
        this.accountDebitPort = accountDebitPort;
        this.notificationPort = notificationPort;
        this.lease = lease;
    }

    @Override
    public RecoveryOutcome recover(Charge charge) {
        String key = charge.chargeId().value();
        ClaimOutcome claim = idempotencyStore.tryClaim(key, lease);
        switch (claim) {
            case DUPLICATE_DONE -> {
                log.info("dedup chargeId={} already DONE; dropping (audited, no debit performed)", key);
                return RecoveryOutcome.DUPLICATE;
            }
            case DUPLICATE_IN_PROGRESS -> {
                log.info("dedup chargeId={} claimed by a live worker; not acking, awaiting redelivery", key);
                return RecoveryOutcome.IN_FLIGHT;
            }
            case DUPLICATE_FAILED -> {
                log.warn("dedup chargeId={} previously FAILED; routing to DLQ", key);
                return RecoveryOutcome.FAILED;
            }
            case ACQUIRED -> { /* fall through: we hold the claim, run the effect */ }
        }

        try {
            accountDebitPort.debit(charge.chargeId(), charge.accountId(), charge.amount());
        } catch (RuntimeException e) {
            log.error("debit failed permanently chargeId={}", key, e);
            idempotencyStore.markFailed(key, e.getMessage());
            return RecoveryOutcome.FAILED;
        }

        // The debit succeeded — this is the financial fact that matters, and it is
        // already recorded downstream keyed by chargeId (see AccountDebitPort). A
        // notification failure must NOT roll back or retry the debit; it's best-effort.
        ChargeStatus status;
        try {
            notificationPort.sendPreDebitNotification(charge.chargeId(), charge.accountId(),
                    charge.amount(), charge.chargeType());
            status = ChargeStatus.DEBITED_AND_NOTIFIED;
        } catch (RuntimeException e) {
            log.error("notification failed after debit succeeded chargeId={}; not retrying the debit", key, e);
            status = ChargeStatus.DEBITED_NOTIFICATION_FAILED;
        }

        idempotencyStore.markDone(key, status.name());
        return RecoveryOutcome.PROCESSED;
    }
}
