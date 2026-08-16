package com.finedge.chargerecovery.domain.port;

import com.finedge.chargerecovery.domain.model.Charge;
import com.finedge.chargerecovery.domain.model.RecoveryOutcome;

/** Inbound port: recover one pre-debit charge, exactly once, no matter how many times it's delivered. */
public interface ChargeRecoveryUseCase {

    RecoveryOutcome recover(Charge charge);
}
