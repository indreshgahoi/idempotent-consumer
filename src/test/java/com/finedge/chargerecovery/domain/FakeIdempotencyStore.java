package com.finedge.chargerecovery.domain;

import com.finedge.chargerecovery.domain.port.ClaimOutcome;
import com.finedge.chargerecovery.domain.port.IdempotencyStore;

import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory {@link IdempotencyStore} honouring the same atomic-claim
 * contract as the DynamoDB adapter, built on {@code ConcurrentHashMap.compute}
 * for atomicity. Used by domain unit tests only — it is not a substitute for
 * the DynamoDB integration test, just a fast, dependency-free fake.
 */
final class FakeIdempotencyStore implements IdempotencyStore {

    private enum State { IN_PROGRESS, DONE, FAILED }

    private record Record(State state, long leaseUntil) {
    }

    private final ConcurrentHashMap<String, Record> map = new ConcurrentHashMap<>();
    private final Clock clock;

    FakeIdempotencyStore(Clock clock) {
        this.clock = clock;
    }

    @Override
    public ClaimOutcome tryClaim(String key, Duration lease) {
        long now = clock.instant().getEpochSecond();
        long until = now + lease.getSeconds();
        var outcome = new Object() {
            ClaimOutcome value;
        };
        map.compute(key, (k, existing) -> {
            if (existing == null || (existing.state == State.IN_PROGRESS && existing.leaseUntil < now)) {
                outcome.value = ClaimOutcome.ACQUIRED;
                return new Record(State.IN_PROGRESS, until);
            }
            outcome.value = switch (existing.state) {
                case DONE -> ClaimOutcome.DUPLICATE_DONE;
                case FAILED -> ClaimOutcome.DUPLICATE_FAILED;
                case IN_PROGRESS -> ClaimOutcome.DUPLICATE_IN_PROGRESS;
            };
            return existing;
        });
        return outcome.value;
    }

    @Override
    public void markDone(String key, String effectResult) {
        map.computeIfPresent(key, (k, r) -> new Record(State.DONE, r.leaseUntil));
    }

    @Override
    public void markFailed(String key, String reason) {
        map.computeIfPresent(key, (k, r) -> new Record(State.FAILED, r.leaseUntil));
    }
}
