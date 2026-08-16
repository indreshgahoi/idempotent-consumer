#!/usr/bin/env bash
# Ensures LocalStack is running, then creates the DynamoDB idempotency table
# and the SQS main+DLQ queues in it.
#
#   --reset   destructive: drop and recreate the table, and purge both
#             queues, so this run starts from a genuinely clean slate.
#             Without it, setup-infra.sh is safe to re-run any time —
#             existing table/queues are left as-is.
set -euo pipefail

RESET=false
for arg in "$@"; do
  case "$arg" in
    --reset) RESET=true ;;
    *) echo "unknown flag: $arg" >&2; exit 1 ;;
  esac
done

ENDPOINT="${AWS_ENDPOINT_URL:-http://localhost:4566}"
REGION="${AWS_REGION:-us-east-1}"
CONTAINER_NAME="idempotent-consumer-localstack"
LOCALSTACK_IMAGE="localstack/localstack:3.7"
export AWS_ACCESS_KEY_ID="${AWS_ACCESS_KEY_ID:-test}"
export AWS_SECRET_ACCESS_KEY="${AWS_SECRET_ACCESS_KEY:-test}"
export AWS_DEFAULT_REGION="$REGION"
# Force output format explicitly rather than trusting the invoker's ~/.aws/config —
# an invalid value there (e.g. case-sensitive "JSON" instead of "json") breaks
# every AWS CLI call in this script that doesn't pass --output itself.
export AWS_DEFAULT_OUTPUT=json

# `awslocal` is nicer when it works, but it's just `aws --endpoint-url=...` under the
# hood — fall back to that directly so this script doesn't depend on it being installed.
if command -v awslocal >/dev/null 2>&1 && awslocal --version >/dev/null 2>&1; then
  AWSLOCAL=(awslocal)
else
  AWSLOCAL=(aws --endpoint-url="$ENDPOINT")
fi

# This script is meant to work standalone (not just after `make up`), so it
# starts LocalStack itself if nothing is listening yet. Same container name
# and settings as docker-compose.yml, so whichever of the two starts it
# first "owns" it and the other just reuses it — no port conflict.
ensure_localstack_running() {
  if curl -sf "$ENDPOINT/_localstack/health" >/dev/null 2>&1; then
    return
  fi
  if ! command -v docker >/dev/null 2>&1; then
    echo "note: LocalStack isn't reachable at $ENDPOINT and docker isn't on PATH; assuming you're managing it yourself." >&2
    return
  fi
  if docker ps -a --format '{{.Names}}' | grep -qx "$CONTAINER_NAME"; then
    echo "==> starting existing LocalStack container: $CONTAINER_NAME"
    docker start "$CONTAINER_NAME" >/dev/null
  else
    echo "==> LocalStack not running; starting it via 'docker run' ($LOCALSTACK_IMAGE)"
    docker run -d \
      --name "$CONTAINER_NAME" \
      -p 4566:4566 \
      -e SERVICES=dynamodb,sqs \
      -e DEFAULT_REGION="$REGION" \
      -e AWS_ACCESS_KEY_ID=test \
      -e AWS_SECRET_ACCESS_KEY=test \
      "$LOCALSTACK_IMAGE" >/dev/null
  fi
}

ensure_localstack_running

echo "==> waiting for LocalStack at $ENDPOINT ..."
for _ in $(seq 1 60); do
  if curl -sf "$ENDPOINT/_localstack/health" >/dev/null 2>&1; then
    break
  fi
  sleep 1
done

if [ "$RESET" = true ] && "${AWSLOCAL[@]}" dynamodb describe-table --table-name idempotency >/dev/null 2>&1; then
  echo "==> --reset: dropping table 'idempotency'"
  "${AWSLOCAL[@]}" dynamodb delete-table --table-name idempotency >/dev/null
  for _ in $(seq 1 30); do
    "${AWSLOCAL[@]}" dynamodb describe-table --table-name idempotency >/dev/null 2>&1 || break
    sleep 0.5
  done
fi

echo "==> creating DynamoDB table: idempotency"
# describe-then-create has the same TOCTOU race this whole repo exists to warn
# about: two concurrent runs of this script (or this run racing 'make up')
# can both see "doesn't exist" and both call create-table. Tolerate that
# instead of aborting — the table ending up created is all that matters.
if "${AWSLOCAL[@]}" dynamodb describe-table --table-name idempotency >/dev/null 2>&1; then
  echo "    (already exists)"
else
  "${AWSLOCAL[@]}" dynamodb create-table \
    --table-name idempotency \
    --attribute-definitions AttributeName=pk,AttributeType=S \
    --key-schema AttributeName=pk,KeyType=HASH \
    --billing-mode PAY_PER_REQUEST >/dev/null 2>&1 || \
    "${AWSLOCAL[@]}" dynamodb describe-table --table-name idempotency >/dev/null 2>&1 || \
    { echo "failed to create or confirm table 'idempotency'" >&2; exit 1; }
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
MAIN_QUEUE_URL=$("${AWSLOCAL[@]}" sqs create-queue --queue-name charge-due-events --attributes "file://$ATTR_FILE" --query QueueUrl --output text)

if [ "$RESET" = true ]; then
  echo "==> --reset: purging both queues"
  "${AWSLOCAL[@]}" sqs purge-queue --queue-url "$DLQ_URL" >/dev/null 2>&1 || true
  "${AWSLOCAL[@]}" sqs purge-queue --queue-url "$MAIN_QUEUE_URL" >/dev/null 2>&1 || true
fi

echo "==> infra ready:"
"${AWSLOCAL[@]}" dynamodb list-tables --output text
"${AWSLOCAL[@]}" sqs list-queues --output text
