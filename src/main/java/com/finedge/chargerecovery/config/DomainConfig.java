package com.finedge.chargerecovery.config;

import com.finedge.chargerecovery.adapter.out.dynamodb.DynamoIdempotencyStore;
import com.finedge.chargerecovery.domain.port.AccountDebitPort;
import com.finedge.chargerecovery.domain.port.ChargeRecoveryUseCase;
import com.finedge.chargerecovery.domain.port.IdempotencyStore;
import com.finedge.chargerecovery.domain.port.NotificationPort;
import com.finedge.chargerecovery.domain.service.ChargeRecoveryService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import java.time.Clock;
import java.time.Duration;

/** Wires the framework-free domain service and its DynamoDB-backed idempotency store into Spring. */
@Configuration
public class DomainConfig {

    @Bean
    public IdempotencyStore idempotencyStore(DynamoDbClient dynamoDbClient,
                                              @Value("${app.dynamodb.table}") String table,
                                              @Value("${app.idempotency.dedup-horizon-days}") long dedupHorizonDays) {
        return new DynamoIdempotencyStore(dynamoDbClient, table, Duration.ofDays(dedupHorizonDays), Clock.systemUTC());
    }

    @Bean
    public ChargeRecoveryUseCase chargeRecoveryUseCase(IdempotencyStore idempotencyStore,
                                                         AccountDebitPort accountDebitPort,
                                                         NotificationPort notificationPort,
                                                         @Value("${app.idempotency.lease-seconds}") long leaseSeconds) {
        return new ChargeRecoveryService(idempotencyStore, accountDebitPort, notificationPort,
                Duration.ofSeconds(leaseSeconds));
    }
}
