package com.finedge.chargerecovery.adapter.out.corebanking;

import com.finedge.chargerecovery.domain.model.ChargeId;
import com.finedge.chargerecovery.domain.model.Money;
import com.finedge.chargerecovery.domain.port.AccountDebitPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Stand-in for FinEdge's real core-banking debit API. There is no real core
 * banking system in this repo — that's out of scope for a reference
 * implementation of the idempotency pattern. This fake logs every call and
 * records it in an in-memory ledger keyed by {@code chargeId}, which is what
 * {@code scripts/verify.sh} and the integration test inspect to prove
 * "duplicate delivery, single debit".
 *
 * <p>The {@code chargeId}-keyed ledger also stands in for the idempotency
 * key a real core-banking API would require on the debit call — see
 * {@link AccountDebitPort}'s javadoc for why that matters even with the
 * claim already in place upstream.
 */
@Component
public class AccountDebitAdapter implements AccountDebitPort {

    private static final Logger log = LoggerFactory.getLogger(AccountDebitAdapter.class);

    private final Map<String, Money> ledger = new ConcurrentHashMap<>();
    private final List<String> debitCalls = new CopyOnWriteArrayList<>();

    @Override
    public void debit(ChargeId chargeId, String accountId, Money amount) {
        debitCalls.add(chargeId.value());
        log.info("CORE-BANKING DEBIT account={} amount={} idempotencyKey={}", accountId, amount, chargeId);
        ledger.put(chargeId.value(), amount);
    }

    /** Number of times {@link #debit} was actually invoked — used by tests to assert exactly-once. */
    public int debitCallCount() {
        return debitCalls.size();
    }

    public int distinctChargesDebited() {
        return ledger.size();
    }
}
