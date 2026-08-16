package com.finedge.chargerecovery.adapter.in.sqs;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.finedge.chargerecovery.application.ChargeDueEventDto;
import com.finedge.chargerecovery.application.ChargeRecoveryApplicationService;
import com.finedge.chargerecovery.domain.model.RecoveryOutcome;
import io.awspring.cloud.sqs.annotation.SqsListener;
import io.awspring.cloud.sqs.listener.acknowledgement.Acknowledgement;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Inbound adapter. Deliberately thin: deserialize the message, delegate to
 * the application service, map the {@link RecoveryOutcome} to an ack
 * decision. No business logic lives here.
 *
 * <p>Runs in manual-ack mode so that {@link RecoveryOutcome#IN_FLIGHT} can
 * leave the message unacknowledged — it will become visible again and be
 * redelivered once the in-flight worker's visibility timeout expires, with
 * no special handling needed on our part.
 */
@Component
class ChargeDueEventListener {

    private static final Logger log = LoggerFactory.getLogger(ChargeDueEventListener.class);

    private final ChargeRecoveryApplicationService applicationService;
    private final DlqForwarder dlqForwarder;
    private final ObjectMapper objectMapper;

    ChargeDueEventListener(ChargeRecoveryApplicationService applicationService,
                            DlqForwarder dlqForwarder,
                            ObjectMapper objectMapper) {
        this.applicationService = applicationService;
        this.dlqForwarder = dlqForwarder;
        this.objectMapper = objectMapper;
    }

    @SqsListener(value = "${app.sqs.queue-name}", acknowledgementMode = "MANUAL")
    void listen(String rawBody, Acknowledgement acknowledgement) throws Exception {
        ChargeDueEventDto event = objectMapper.readValue(rawBody, ChargeDueEventDto.class);
        RecoveryOutcome outcome = applicationService.handle(event);

        switch (outcome) {
            case PROCESSED, DUPLICATE -> acknowledgement.acknowledge();
            case IN_FLIGHT -> log.debug("chargeId={} in flight; leaving unacked for redelivery", event.chargeId());
            // Forwarded explicitly rather than left to redrive: FAILED means the domain
            // already knows the failure is permanent (AccountDebitPort only throws for
            // non-retryable failures), and the idempotency store blocks any redelivery
            // from re-attempting the debit regardless. Leaving it unacked would just
            // delay DLQ visibility by maxReceiveCount more redelivery cycles for a
            // failure that was already certain on the first attempt.
            case FAILED -> {
                dlqForwarder.forward(rawBody);
                acknowledgement.acknowledge();
            }
        }
    }
}
