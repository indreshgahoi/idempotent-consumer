package com.finedge.chargerecovery.domain.port;

import com.finedge.chargerecovery.domain.model.ChargeId;
import com.finedge.chargerecovery.domain.model.ChargeType;
import com.finedge.chargerecovery.domain.model.Money;

/** Outbound port for the customer-facing debit notification (SMS/push/email). */
public interface NotificationPort {

    void sendPreDebitNotification(ChargeId chargeId, String accountId, Money amount, ChargeType chargeType);
}
