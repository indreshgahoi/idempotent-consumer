package com.finedge.chargerecovery.application;

import com.finedge.chargerecovery.domain.model.Charge;
import com.finedge.chargerecovery.domain.model.ChargeId;
import com.finedge.chargerecovery.domain.model.ChargeType;
import com.finedge.chargerecovery.domain.model.Money;

import java.util.Currency;

final class ChargeDueEventMapper {

    private ChargeDueEventMapper() {
    }

    static Charge toDomain(ChargeDueEventDto dto) {
        return new Charge(
                new ChargeId(dto.chargeId()),
                dto.accountId(),
                ChargeType.valueOf(dto.chargeType()),
                new Money(dto.amount(), Currency.getInstance(dto.currency())));
    }
}
