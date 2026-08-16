package com.finedge.chargerecovery.domain.model;

/**
 * What happened when a {@link Charge} was run through the recovery use case —
 * and, by direct implication, what the inbound adapter must do with the
 * queue message. The mapping is intentionally exhaustive and lives at the
 * edge (the SQS listener), never in the domain:
 *
 * <ul>
 *   <li>{@link #PROCESSED} — effect ran and is recorded DONE. Ack (delete from queue).</li>
 *   <li>{@link #DUPLICATE} — already DONE from a prior delivery. Ack and drop; log for audit.</li>
 *   <li>{@link #IN_FLIGHT} — another worker holds a live claim. Do NOT ack; let the
 *       visibility timeout expire so SQS redelivers.</li>
 *   <li>{@link #FAILED} — permanent failure (this delivery, or a prior one). Explicitly
 *       forward to the DLQ, then ack — do not leave it for the redrive policy to
 *       eventually catch, since the failure is already known to be permanent.</li>
 * </ul>
 */
public enum RecoveryOutcome {
    PROCESSED,
    DUPLICATE,
    IN_FLIGHT,
    FAILED
}
