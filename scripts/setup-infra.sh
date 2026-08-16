#!/usr/bin/env bash
# Creates the DynamoDB idempotency table and the SQS main+DLQ queues in LocalStack.
set -euo pipefail

ENDPOINT="${AWS_ENDPOINT_URL:-http://localhost:4566}"
REGION="${AWS_REGION:-us-east-1}"
export AWS_ACCESS_KEY_ID="${AWS_ACCESS_KEY_ID:-test}"
export AWS_SECRET_ACCESS_KEY="${AWS_SECRET_ACCESS_KEY:-test}"
export AWS_DEFAULT_REGION="$REGION"

# `awslocal` is nicer when it works, but it's just `aws --endpoint-url=...` under the
# hood — fall back to that directly so this script doesn't depend on it being installed.
if command -v awslocal >/dev/null 2>&1 && awslocal --version >/dev/null 2>&1; then
  AWSLOCAL=(awslocal)
else
  AWSLOCAL=(aws --endpoint-url="$ENDPOINT")
fi

echo "==> waiting for LocalStack at $ENDPOINT ..."
for _ in $(seq 1 60); do
  if curl -sf "$ENDPOINT/_localstack/health" >/dev/null 2>&1; then
    break
  fi
  sleep 1
done

echo "==> creating DynamoDB table: idempotency"
if ! "${AWSLOCAL[@]}" dynamodb describe-table --table-name idempotency >/dev/null 2>&1; then
  "${AWSLOCAL[@]}" dynamodb create-table \
    --table-name idempotency \
    --attribute-definitions AttributeName=pk,AttributeType=S \
    --key-schema AttributeName=pk,KeyType=HASH \
    --billing-mode PAY_PER_REQUEST >/dev/null
else
  echo "    (already exists)"
fi

echo "==> enabling TTL on attribute 'ttl' (14-day dedup horizon)"
"${AWSLOCAL[@]}" dynamodb update-time-to-live \
  --table-name idempotency \
  --time-to-live-specification "Enabled=true,AttributeName=ttl" >/dev/null 2>&1 || true

echo "==> creating DLQ: charge-due-events-dlq"
DLQ_URL=$("${AWSLOCAL[@]}" sqs create-queue --queue-name charge-due-events-dlq --query QueueUrl --output text)
DLQ_ARN=$("${AWSLOCAL[@]}" sqs get-queue-attributes --queue-url "$DLQ_URL" --attribute-names QueueArn --query 'Attributes.QueueArn' --output text)

echo "==> creating main queue: charge-due-events (redrive -> DLQ after 3 receives)"
ATTR_FILE=$(mktemp)
trap 'rm -f "$ATTR_FILE"' EXIT
cat > "$ATTR_FILE" <<JSON
{
  "VisibilityTimeout": "30",
  "RedrivePolicy": "{\"deadLetterTargetArn\":\"$DLQ_ARN\",\"maxReceiveCount\":\"3\"}"
}
JSON
"${AWSLOCAL[@]}" sqs create-queue --queue-name charge-due-events --attributes "file://$ATTR_FILE" >/dev/null

echo "==> infra ready:"
"${AWSLOCAL[@]}" dynamodb list-tables --output text
"${AWSLOCAL[@]}" sqs list-queues --output text
