package com.finedge.chargerecovery.application;

import java.math.BigDecimal;

/**
 * Wire shape of a {@code ChargeDueEvent} message published by the upstream
 * billing system. Lives in the application layer (not the SQS adapter) so
 * that adapter code depends inward on application/domain, never the reverse.
 */
public record ChargeDueEventDto(
        String chargeId,
        String accountId,
        String chargeType,
        BigDecimal amount,
        String currency) {
}
