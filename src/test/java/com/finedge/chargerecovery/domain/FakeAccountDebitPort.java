package com.finedge.chargerecovery.domain;

import com.finedge.chargerecovery.domain.model.ChargeId;
import com.finedge.chargerecovery.domain.model.Money;
import com.finedge.chargerecovery.domain.port.AccountDebitPort;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

final class FakeAccountDebitPort implements AccountDebitPort {

    private final List<ChargeId> calls = new CopyOnWriteArrayList<>();
    private volatile Consumer<ChargeId> onDebit = id -> { };

    @Override
    public void debit(ChargeId chargeId, String accountId, Money amount) {
        calls.add(chargeId);
        onDebit.accept(chargeId);
    }

    void failAlways() {
        onDebit = id -> {
            throw new IllegalStateException("account closed");
        };
    }

    int callCount() {
        return calls.size();
    }
}
