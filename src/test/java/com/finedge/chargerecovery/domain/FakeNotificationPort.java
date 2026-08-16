package com.finedge.chargerecovery.domain;

import com.finedge.chargerecovery.domain.model.ChargeId;
import com.finedge.chargerecovery.domain.model.ChargeType;
import com.finedge.chargerecovery.domain.model.Money;
import com.finedge.chargerecovery.domain.port.NotificationPort;

import java.util.concurrent.atomic.AtomicInteger;

final class FakeNotificationPort implements NotificationPort {

    private final AtomicInteger calls = new AtomicInteger();
    private volatile boolean failAlways = false;

    @Override
    public void sendPreDebitNotification(ChargeId chargeId, String accountId, Money amount, ChargeType chargeType) {
        calls.incrementAndGet();
        if (failAlways) {
            throw new IllegalStateException("notification gateway unavailable");
        }
    }

    void failAlways() {
        this.failAlways = true;
    }

    int callCount() {
        return calls.get();
    }
}
