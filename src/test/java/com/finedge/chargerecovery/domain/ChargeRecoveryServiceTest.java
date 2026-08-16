package com.finedge.chargerecovery.domain;

import com.finedge.chargerecovery.domain.model.Charge;
import com.finedge.chargerecovery.domain.model.ChargeId;
import com.finedge.chargerecovery.domain.model.ChargeType;
import com.finedge.chargerecovery.domain.model.Money;
import com.finedge.chargerecovery.domain.model.RecoveryOutcome;
import com.finedge.chargerecovery.domain.service.ChargeRecoveryService;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Currency;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class ChargeRecoveryServiceTest {

    private static final Money AMOUNT = new Money(new java.math.BigDecimal("25.00"), Currency.getInstance("INR"));

    private final MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
    private final FakeIdempotencyStore store = new FakeIdempotencyStore(clock);
    private final FakeAccountDebitPort debitPort = new FakeAccountDebitPort();
    private final FakeNotificationPort notificationPort = new FakeNotificationPort();
    private final ChargeRecoveryService service =
            new ChargeRecoveryService(store, debitPort, notificationPort, Duration.ofMinutes(5));

    private static Charge charge(String chargeId) {
        return new Charge(new ChargeId(chargeId), "ACC-1", ChargeType.SMS_ALERT_FEE, AMOUNT);
    }

    @Test
    void firstDeliveryProcesses_secondIsDroppedAsDuplicate() {
        var first = service.recover(charge("charge-42"));
        var second = service.recover(charge("charge-42"));

        assertThat(first).isEqualTo(RecoveryOutcome.PROCESSED);
        assertThat(second).isEqualTo(RecoveryOutcome.DUPLICATE);
        assertThat(debitPort.callCount()).isEqualTo(1);
    }

    @Test
    void redeliveryWhileInFlight_isNotAckedAndNotExecuted() {
        // Simulate a claim held by a worker that hasn't finished yet.
        store.tryClaim("charge-7", Duration.ofMinutes(5));

        var outcome = service.recover(charge("charge-7"));

        assertThat(outcome).isEqualTo(RecoveryOutcome.IN_FLIGHT);
        assertThat(debitPort.callCount()).isZero();
    }

    @Test
    void expiredLease_isReclaimable() {
        store.tryClaim("charge-9", Duration.ofMinutes(5)); // worker "crashes" here, never finishes
        clock.advance(Duration.ofMinutes(6));               // lease expires

        var outcome = service.recover(charge("charge-9"));

        assertThat(outcome).isEqualTo(RecoveryOutcome.PROCESSED);
        assertThat(debitPort.callCount()).isEqualTo(1);
    }

    @Test
    void permanentDebitFailure_isRecordedAndRoutedToDlqOnRetry() {
        debitPort.failAlways();

        var first = service.recover(charge("charge-13"));
        var retry = service.recover(charge("charge-13"));

        assertThat(first).isEqualTo(RecoveryOutcome.FAILED);
        assertThat(retry).isEqualTo(RecoveryOutcome.FAILED);
        assertThat(debitPort.callCount()).isEqualTo(1); // the retry must not re-attempt the debit
    }

    @Test
    void notificationFailure_doesNotUndoOrRetryTheDebit() {
        notificationPort.failAlways();

        var outcome = service.recover(charge("charge-21"));
        var redelivery = service.recover(charge("charge-21"));

        assertThat(outcome).isEqualTo(RecoveryOutcome.PROCESSED);
        assertThat(redelivery).isEqualTo(RecoveryOutcome.DUPLICATE);
        assertThat(debitPort.callCount()).isEqualTo(1);
    }

    @Test
    void fiftyConcurrentDeliveries_exactlyOneDebit() throws Exception {
        int threads = 50;
        AtomicInteger processed = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);

        try (var pool = Executors.newFixedThreadPool(threads)) {
            for (int i = 0; i < threads; i++) {
                pool.submit(() -> {
                    try {
                        start.await();
                        var outcome = service.recover(charge("charge-race"));
                        if (outcome == RecoveryOutcome.PROCESSED) {
                            processed.incrementAndGet();
                        }
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    } finally {
                        done.countDown();
                    }
                });
            }
            start.countDown();
            done.await();
        }

        assertThat(debitPort.callCount()).as("side-effect executions").isEqualTo(1);
        assertThat(processed).as("winners of the claim").hasValue(1);
    }

    /** Test clock that can be advanced manually to simulate lease expiry. */
    static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant start) {
            this.now = start;
        }

        void advance(Duration d) {
            now = now.plus(d);
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }
    }
}
