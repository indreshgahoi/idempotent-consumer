package com.finedge.chargerecovery.adapter.out.dynamodb;

import com.finedge.chargerecovery.domain.port.ClaimOutcome;
import com.finedge.chargerecovery.domain.port.IdempotencyStore;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.ReturnValuesOnConditionCheckFailure;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;

/**
 * {@link IdempotencyStore} backed by a single DynamoDB table with hash key {@code pk}.
 *
 * <p>The claim is a {@code PutItem} guarded by
 * {@code attribute_not_exists(pk) OR (state = IN_PROGRESS AND leaseUntil < :now)}.
 * DynamoDB evaluates the condition atomically server-side, so exactly one
 * concurrent claimant can win — no read-then-write race, no lock service.
 *
 * <p>Records carry a {@code ttl} attribute; DynamoDB TTL is enabled on it
 * (see {@code scripts/setup-infra.sh}) so the table stays bounded to a
 * 14-day dedup horizon — longer than the queue's maximum redrive window.
 */
public final class DynamoIdempotencyStore implements IdempotencyStore {

    private static final String STATE_IN_PROGRESS = "IN_PROGRESS";
    private static final String STATE_DONE = "DONE";
    private static final String STATE_FAILED = "FAILED";

    private final DynamoDbClient dynamo;
    private final String table;
    private final Duration dedupHorizon;
    private final Clock clock;

    public DynamoIdempotencyStore(DynamoDbClient dynamo, String table) {
        this(dynamo, table, Duration.ofDays(14), Clock.systemUTC());
    }

    public DynamoIdempotencyStore(DynamoDbClient dynamo, String table, Duration dedupHorizon, Clock clock) {
        this.dynamo = dynamo;
        this.table = table;
        this.dedupHorizon = dedupHorizon;
        this.clock = clock;
    }

    @Override
    public ClaimOutcome tryClaim(String key, Duration lease) {
        Instant now = clock.instant();
        long leaseUntil = now.plus(lease).getEpochSecond();
        long ttl = now.plus(dedupHorizon).getEpochSecond();

        PutItemRequest put = PutItemRequest.builder()
                .tableName(table)
                .item(Map.of(
                        "pk", s(key),
                        "state", s(STATE_IN_PROGRESS),
                        "leaseUntil", n(leaseUntil),
                        "claimedAt", n(now.getEpochSecond()),
                        "ttl", n(ttl)))
                // Atomic claim: brand-new key, or an IN_PROGRESS claim whose lease expired.
                .conditionExpression("attribute_not_exists(pk) OR (#st = :inprog AND leaseUntil < :now)")
                .expressionAttributeNames(Map.of("#st", "state"))
                .expressionAttributeValues(Map.of(
                        ":inprog", s(STATE_IN_PROGRESS),
                        ":now", n(now.getEpochSecond())))
                .returnValuesOnConditionCheckFailure(ReturnValuesOnConditionCheckFailure.ALL_OLD)
                .build();

        try {
            dynamo.putItem(put);
            return ClaimOutcome.ACQUIRED;
        } catch (ConditionalCheckFailedException e) {
            // The failed-condition response carries the existing item, saving a read.
            String state = e.hasItem() ? e.item().get("state").s() : readState(key);
            return switch (state) {
                case STATE_DONE -> ClaimOutcome.DUPLICATE_DONE;
                case STATE_FAILED -> ClaimOutcome.DUPLICATE_FAILED;
                default -> ClaimOutcome.DUPLICATE_IN_PROGRESS;
            };
        }
    }

    @Override
    public void markDone(String key, String effectResult) {
        transition(key, STATE_DONE, "effectResult", effectResult);
    }

    @Override
    public void markFailed(String key, String reason) {
        transition(key, STATE_FAILED, "failureReason", reason);
    }

    private void transition(String key, String toState, String attr, String value) {
        dynamo.updateItem(UpdateItemRequest.builder()
                .tableName(table)
                .key(Map.of("pk", s(key)))
                .updateExpression("SET #st = :to, #a = :v, completedAt = :at")
                // Only the current claimant may transition — guards against a zombie
                // worker (lease expired, key re-claimed and finished elsewhere) waking
                // up late and stomping on the second worker's result.
                .conditionExpression("#st = :inprog")
                .expressionAttributeNames(Map.of("#st", "state", "#a", attr))
                .expressionAttributeValues(Map.of(
                        ":to", s(toState),
                        ":v", s(value == null ? "" : value),
                        ":inprog", s(STATE_IN_PROGRESS),
                        ":at", n(clock.instant().getEpochSecond())))
                .build());
    }

    private String readState(String key) {
        var item = dynamo.getItem(GetItemRequest.builder()
                .tableName(table)
                .key(Map.of("pk", s(key)))
                .consistentRead(true)
                .build()).item();
        return item == null || item.isEmpty() ? STATE_IN_PROGRESS : item.get("state").s();
    }

    private static AttributeValue s(String v) {
        return AttributeValue.builder().s(v).build();
    }

    private static AttributeValue n(long v) {
        return AttributeValue.builder().n(Long.toString(v)).build();
    }
}
