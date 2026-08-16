#!/usr/bin/env bash
# Sends ChargeDueEvent messages to the charge-due-events queue.
#
#   --count N              number of distinct charges to send (default 20)
#   --duplicate-rate R     fraction (0-1) of already-sent charges to re-send
#                          with the SAME chargeId, to prove dedup (default 0)
#   --charge-id X          send exactly one hand-crafted event with this chargeId
set -euo pipefail

ENDPOINT="${AWS_ENDPOINT_URL:-http://localhost:4566}"
export AWS_ACCESS_KEY_ID="${AWS_ACCESS_KEY_ID:-test}"
export AWS_SECRET_ACCESS_KEY="${AWS_SECRET_ACCESS_KEY:-test}"
export AWS_DEFAULT_REGION="${AWS_REGION:-us-east-1}"
export AWS_DEFAULT_OUTPUT=json

if command -v awslocal >/dev/null 2>&1 && awslocal --version >/dev/null 2>&1; then
  AWSLOCAL=(awslocal)
else
  AWSLOCAL=(aws --endpoint-url="$ENDPOINT")
fi

COUNT=20
DUP_RATE=0
SINGLE_CHARGE_ID=""

while [[ $# -gt 0 ]]; do
  case "$1" in
    --count) COUNT="$2"; shift 2 ;;
    --duplicate-rate) DUP_RATE="$2"; shift 2 ;;
    --charge-id) SINGLE_CHARGE_ID="$2"; shift 2 ;;
    *) echo "unknown flag: $1" >&2; exit 1 ;;
  esac
done

QUEUE_URL=$("${AWSLOCAL[@]}" sqs get-queue-url --queue-name charge-due-events --query QueueUrl --output text)
CHARGE_TYPES=(SMS_ALERT_FEE CHEQUE_BOOK_FEE LOCKER_RENT)

send_one() {
  local charge_id="$1" account_id="$2" charge_type="$3" amount="$4"
  local body
  body=$(printf '{"chargeId":"%s","accountId":"%s","chargeType":"%s","amount":%s,"currency":"INR"}' \
    "$charge_id" "$account_id" "$charge_type" "$amount")
  "${AWSLOCAL[@]}" sqs send-message --queue-url "$QUEUE_URL" --message-body "$body" >/dev/null
  echo "sent chargeId=$charge_id accountId=$account_id type=$charge_type amount=$amount"
}

if [[ -n "$SINGLE_CHARGE_ID" ]]; then
  send_one "$SINGLE_CHARGE_ID" "ACC$((RANDOM % 9000 + 1000))" "${CHARGE_TYPES[$((RANDOM % 3))]}" "25.00"
  exit 0
fi

SENT_IDS=()
for ((i = 1; i <= COUNT; i++)); do
  charge_id="charge-$(date +%s)-$RANDOM-$i"
  account_id="ACC$((RANDOM % 9000 + 1000))"
  charge_type="${CHARGE_TYPES[$((RANDOM % 3))]}"
  amount="$(( (RANDOM % 500) + 10 )).00"
  send_one "$charge_id" "$account_id" "$charge_type" "$amount"
  SENT_IDS+=("$charge_id|$account_id|$charge_type|$amount")
done

if awk "BEGIN{exit !($DUP_RATE > 0)}"; then
  DUP_COUNT=$(awk -v n="${#SENT_IDS[@]}" -v r="$DUP_RATE" 'BEGIN{c=int(n*r); if(c<1 && n>0) c=1; print c}')
  echo "==> re-sending $DUP_COUNT duplicate(s) at rate $DUP_RATE to prove dedup"
  for ((i = 0; i < DUP_COUNT; i++)); do
    IFS='|' read -r charge_id account_id charge_type amount <<< "${SENT_IDS[$i]}"
    send_one "$charge_id" "$account_id" "$charge_type" "$amount"
  done
fi

echo "==> done. sent ${#SENT_IDS[@]} unique charge(s)."
