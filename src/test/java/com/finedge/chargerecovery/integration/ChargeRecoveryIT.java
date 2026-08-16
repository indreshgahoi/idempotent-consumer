package com.finedge.chargerecovery.integration;

import com.finedge.chargerecovery.adapter.out.corebanking.AccountDebitAdapter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.localstack.LocalStackContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.CreateQueueRequest;
import software.amazon.awssdk.services.sqs.model.GetQueueAttributesRequest;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;
import software.amazon.awssdk.services.sqs.model.SendMessageRequest;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.testcontainers.containers.localstack.LocalStackContainer.Service.DYNAMODB;
import static org.testcontainers.containers.localstack.LocalStackContainer.Service.SQS;

/**
 * Real SQS &rarr; listener &rarr; DynamoDB flow against a LocalStack container:
 * the same message is sent five times and exactly one debit / one DONE
 * record must result, proving the pattern end-to-end rather than against
 * fakes.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class ChargeRecoveryIT {

    @Container
    static final LocalStackContainer LOCALSTACK =
            new LocalStackContainer(DockerImageName.parse("localstack/localstack:3.7"))
                    .withServices(DYNAMODB, SQS);

    private static String queueUrl;
    private static SqsClient sqsClient;

    @DynamicPropertySource
    static void registerAwsProperties(DynamicPropertyRegistry registry) {
        registry.add("app.aws.endpoint", () -> LOCALSTACK.getEndpoint().toString());
        registry.add("app.aws.region", () -> LOCALSTACK.getRegion());
        registry.add("spring.cloud.aws.region.static", () -> LOCALSTACK.getRegion());
        registry.add("spring.cloud.aws.sqs.endpoint", () -> LOCALSTACK.getEndpoint().toString());
        registry.add("spring.cloud.aws.credentials.access-key", LOCALSTACK::getAccessKey);
        registry.add("spring.cloud.aws.credentials.secret-key", LOCALSTACK::getSecretKey);

        // Infra must exist before the Spring context starts, since the SQS listener
        // resolves the queue URL at startup. @DynamicPropertySource runs after the
        // container is up but before context refresh, so this is the right hook.
        provisionInfra();
    }

    private static void provisionInfra() {
        var credentials = StaticCredentialsProvider.create(
                AwsBasicCredentials.create(LOCALSTACK.getAccessKey(), LOCALSTACK.getSecretKey()));
        Region region = Region.of(LOCALSTACK.getRegion());

        DynamoDbClient dynamo = DynamoDbClient.builder()
                .endpointOverride(LOCALSTACK.getEndpoint())
                .region(region)
                .credentialsProvider(credentials)
                .build();
        dynamo.createTable(builder -> builder
                .tableName("idempotency")
                .attributeDefinitions(AttributeDefinition.builder()
                        .attributeName("pk").attributeType(ScalarAttributeType.S).build())
                .keySchema(KeySchemaElement.builder()
                        .attributeName("pk").keyType(KeyType.HASH).build())
                .billingMode(BillingMode.PAY_PER_REQUEST));

        sqsClient = SqsClient.builder()
                .endpointOverride(LOCALSTACK.getEndpoint())
                .region(region)
                .credentialsProvider(credentials)
                .build();

        String dlqUrl = sqsClient.createQueue(CreateQueueRequest.builder()
                .queueName("charge-due-events-dlq").build()).queueUrl();
        String dlqArn = sqsClient.getQueueAttributes(GetQueueAttributesRequest.builder()
                        .queueUrl(dlqUrl)
                        .attributeNames(QueueAttributeName.QUEUE_ARN)
                        .build())
                .attributes().get(QueueAttributeName.QUEUE_ARN);

        String redrivePolicy = "{\"deadLetterTargetArn\":\"" + dlqArn + "\",\"maxReceiveCount\":\"3\"}";
        queueUrl = sqsClient.createQueue(CreateQueueRequest.builder()
                .queueName("charge-due-events")
                .attributes(Map.of(
                        QueueAttributeName.VISIBILITY_TIMEOUT, "2",
                        QueueAttributeName.REDRIVE_POLICY, redrivePolicy))
                .build()).queueUrl();
    }

    @Autowired
    private AccountDebitAdapter accountDebitAdapter;

    @Autowired
    private DynamoDbClient dynamoDbClient;

    @Test
    void duplicateDeliveries_produceExactlyOneDebitAndOneDoneRecord() throws InterruptedException {
        String chargeId = "itest-charge-" + UUID.randomUUID();
        String body = "{\"chargeId\":\"%s\",\"accountId\":\"ACC-int-1\",\"chargeType\":\"SMS_ALERT_FEE\",\"amount\":25.00,\"currency\":\"INR\"}"
                .formatted(chargeId);

        for (int i = 0; i < 5; i++) {
            sqsClient.sendMessage(SendMessageRequest.builder().queueUrl(queueUrl).messageBody(body).build());
        }

        waitUntil(Duration.ofSeconds(30), () -> accountDebitAdapter.debitCallCount() >= 1);
        // Let any remaining redeliveries settle as DUPLICATE_DONE instead of racing the assertion.
        Thread.sleep(3000);

        assertThat(accountDebitAdapter.debitCallCount())
                .as("debit calls across 5 identical deliveries")
                .isEqualTo(1);

        var item = dynamoDbClient.getItem(GetItemRequest.builder()
                .tableName("idempotency")
                .key(Map.of("pk", software.amazon.awssdk.services.dynamodb.model.AttributeValue.builder().s(chargeId).build()))
                .consistentRead(true)
                .build()).item();

        assertThat(item).isNotEmpty();
        assertThat(item.get("state").s()).isEqualTo("DONE");
    }

    private static void waitUntil(Duration timeout, BooleanSupplier condition) throws InterruptedException {
        Instant deadline = Instant.now().plus(timeout);
        while (Instant.now().isBefore(deadline)) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(200);
        }
        throw new AssertionError("condition not met within " + timeout);
    }
}
