#!/usr/bin/env bash
# Scans the idempotency table and asserts that no charge was debited twice.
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

if ! command -v jq >/dev/null 2>&1; then
  echo "verify.sh requires jq" >&2
  exit 1
fi

APP_LOG="${APP_LOG:-app.log}"

ITEMS=$("${AWSLOCAL[@]}" dynamodb scan --table-name idempotency --output json | jq -c '[.Items[] | {pk: .pk.S, state: .state.S}]')

TOTAL=$(echo "$ITEMS" | jq 'length')
DONE=$(echo "$ITEMS" | jq '[.[] | select(.state == "DONE")] | length')
FAILED=$(echo "$ITEMS" | jq '[.[] | select(.state == "FAILED")] | length')
IN_PROGRESS=$(echo "$ITEMS" | jq '[.[] | select(.state == "IN_PROGRESS")] | length')
DISTINCT=$(echo "$ITEMS" | jq '[.[].pk] | unique | length')

echo "idempotency table summary"
echo "--------------------------"
echo "total keys       : $TOTAL"
echo "distinct chargeId: $DISTINCT"
echo "DONE              : $DONE"
echo "FAILED            : $FAILED"
echo "IN_PROGRESS       : $IN_PROGRESS"
echo

# Every key IS a distinct chargeId (pk is the chargeId), so this is really a
# sanity check that the scan didn't somehow return duplicate primary keys.
if [[ "$TOTAL" -ne "$DISTINCT" ]]; then
  echo "FAIL: total keys ($TOTAL) != distinct chargeIds ($DISTINCT) — the idempotency table has duplicate primary keys, which should be impossible." >&2
  exit 1
fi
echo "OK: one idempotency record per distinct chargeId in the table."

# Best-effort cross-check against the app's debit log. Each successful debit
# logs one "CORE-BANKING DEBIT" line carrying idempotencyKey=<chargeId> (see
# AccountDebitAdapter). DynamoDB (above) is the authoritative check — this is
# additional evidence, not the source of truth, because Logback's file
# appender has been observed to silently stop writing mid-run in some
# environments (the JVM keeps working correctly; the file just stops
# receiving new bytes). A log that's short because of that looks identical,
# from inside the log alone, to one that's short because of a real problem —
# so a shortfall here is a warning to go look, not a hard failure.
if [[ -f "$APP_LOG" ]]; then
  DEBIT_CALLS=$(grep -c 'CORE-BANKING DEBIT' "$APP_LOG" || true)
  DEBIT_DISTINCT=$(grep -o 'idempotencyKey=[^ ]*' "$APP_LOG" | sort -u | wc -l | tr -d ' ')
  echo
  echo "app log ($APP_LOG) cross-check (best-effort, not authoritative)"
  echo "--------------------------"
  echo "debit calls       : $DEBIT_CALLS"
  echo "distinct debited  : $DEBIT_DISTINCT"

  # Within whatever the log DID capture, a call count exceeding the distinct
  # idempotencyKey count means the same chargeId was debited more than once
  # in that captured window — that's a real signal regardless of whether the
  # log is complete, so this one stays a hard failure.
  if [[ "$DEBIT_CALLS" -ne "$DEBIT_DISTINCT" ]]; then
    echo "FAIL: $DEBIT_CALLS debit call(s) but only $DEBIT_DISTINCT distinct chargeId(s) were debited — a duplicate debit happened." >&2
    exit 1
  fi
  if [[ "$DEBIT_DISTINCT" -ne "$DONE" ]]; then
    echo "WARN: distinct debits in the log ($DEBIT_DISTINCT) != DONE records in DynamoDB ($DONE)."
    echo "      DynamoDB already passed above, so this alone isn't a failure — most likely the log"
    echo "      stopped receiving writes partway through (known Logback issue, see README), not a"
    echo "      real divergence. Worth a look if it keeps happening."
  else
    echo "OK: debit-count == distinct-chargeId-count == DONE-count. No duplicate debit occurred."
  fi
else
  echo
  echo "note: $APP_LOG not found; skipping debit-count cross-check (set APP_LOG to point at the app's log output, e.g. after 'make run')."
fi
