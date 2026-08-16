package com.finedge.chargerecovery.adapter.out.corebanking;

import com.finedge.chargerecovery.domain.model.ChargeId;
import com.finedge.chargerecovery.domain.model.ChargeType;
import com.finedge.chargerecovery.domain.model.Money;
import com.finedge.chargerecovery.domain.port.NotificationPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** Stand-in for FinEdge's SMS/push notification gateway. Logs only. */
@Component
public class NotificationAdapter implements NotificationPort {

    private static final Logger log = LoggerFactory.getLogger(NotificationAdapter.class);

    @Override
    public void sendPreDebitNotification(ChargeId chargeId, String accountId, Money amount, ChargeType chargeType) {
        log.info("NOTIFY account={} chargeType={} amount={} chargeId={}", accountId, chargeType, amount, chargeId);
    }
}
