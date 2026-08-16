package com.finedge.chargerecovery.adapter.in.sqs;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.GetQueueUrlRequest;
import software.amazon.awssdk.services.sqs.model.SendMessageRequest;

/**
 * Explicitly forwards a permanently-failed message body to the DLQ. Used
 * instead of relying solely on the queue's redrive policy, because a FAILED
 * outcome here means the failure is already known to be permanent — there's
 * no reason to wait out {@code maxReceiveCount} retries.
 */
@Component
class DlqForwarder {

    private final SqsClient sqsClient;
    private final String dlqName;
    private volatile String dlqUrl;

    DlqForwarder(SqsClient sqsClient, @Value("${app.sqs.dlq-name}") String dlqName) {
        this.sqsClient = sqsClient;
        this.dlqName = dlqName;
    }

    void forward(String rawMessageBody) {
        sqsClient.sendMessage(SendMessageRequest.builder()
                .queueUrl(resolveDlqUrl())
                .messageBody(rawMessageBody)
                .build());
    }

    // Resolved lazily rather than in the constructor: a blocking AWS call during
    // bean creation would make application startup depend on SQS being reachable
    // at that exact moment, for a queue that (hopefully) sees little traffic.
    private String resolveDlqUrl() {
        String url = dlqUrl;
        if (url == null) {
            synchronized (this) {
                url = dlqUrl;
                if (url == null) {
                    url = sqsClient.getQueueUrl(GetQueueUrlRequest.builder().queueName(dlqName).build()).queueUrl();
                    dlqUrl = url;
                }
            }
        }
        return url;
    }
}
