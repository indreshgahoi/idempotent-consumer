package com.finedge.chargerecovery.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.sqs.SqsClient;

import java.net.URI;

/**
 * LocalStack-aware AWS client wiring. When {@code app.aws.endpoint} is set
 * (LocalStack, e.g. {@code http://localhost:4566}), clients point there with
 * throwaway static credentials. When it's blank (real AWS), clients fall
 * back to the SDK's default region/credential chains, so this same config
 * works unmodified in a real deployment.
 */
@Configuration
public class  AwsClientConfig {

    @Bean
    public DynamoDbClient dynamoDbClient(@Value("${app.aws.endpoint:}") String endpoint,
                                          @Value("${app.aws.region}") String region) {
        var builder = DynamoDbClient.builder().region(Region.of(region));
        applyLocalstackOverride(builder::endpointOverride, builder::credentialsProvider, endpoint);
        return builder.build();
    }

    @Bean
    public SqsClient sqsClient(@Value("${app.aws.endpoint:}") String endpoint,
                                @Value("${app.aws.region}") String region) {
        var builder = SqsClient.builder().region(Region.of(region));
        applyLocalstackOverride(builder::endpointOverride, builder::credentialsProvider, endpoint);
        return builder.build();
    }

    private void applyLocalstackOverride(java.util.function.Consumer<URI> endpointSetter,
                                          java.util.function.Consumer<software.amazon.awssdk.auth.credentials.AwsCredentialsProvider> credsSetter,
                                          String endpoint) {
        if (endpoint != null && !endpoint.isBlank()) {
            endpointSetter.accept(URI.create(endpoint));
            credsSetter.accept(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")));
        }
    }
}
