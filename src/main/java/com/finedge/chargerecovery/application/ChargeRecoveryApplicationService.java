package com.finedge.chargerecovery.application;

import com.finedge.chargerecovery.domain.model.RecoveryOutcome;
import com.finedge.chargerecovery.domain.port.ChargeRecoveryUseCase;
import org.springframework.stereotype.Service;

/**
 * Application boundary between the inbound SQS adapter and the domain use
 * case: maps the wire DTO to a domain {@code Charge} and delegates. This is
 * the seam a transaction (were one needed — DynamoDB's conditional PutItem
 * is already atomic per item, so there's no cross-aggregate transaction to
 * open here) or additional cross-cutting concerns would attach to.
 */
@Service
public class ChargeRecoveryApplicationService {

    private final ChargeRecoveryUseCase chargeRecoveryUseCase;

    public ChargeRecoveryApplicationService(ChargeRecoveryUseCase chargeRecoveryUseCase) {
        this.chargeRecoveryUseCase = chargeRecoveryUseCase;
    }

    public RecoveryOutcome handle(ChargeDueEventDto event) {
        return chargeRecoveryUseCase.recover(ChargeDueEventMapper.toDomain(event));
    }
}
