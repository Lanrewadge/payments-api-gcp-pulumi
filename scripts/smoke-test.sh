#!/usr/bin/env bash
# End-to-end check of the ledger API; usage: smoke-test.sh <base-url>, optional AUTH_TOKEN env for Cloud Run IAM
set -uo pipefail
BASE=${1:?base url, e.g. http://127.0.0.1:8088}
BASE=${BASE%/}
AUTH=()
[ -n "${AUTH_TOKEN:-}" ] && AUTH=(-H "Authorization: Bearer ${AUTH_TOKEN}")
FAILED=0
BODY=$(mktemp)
trap 'rm -f "$BODY"' EXIT

call() { # method path [json] [idempotency-key]; sets CODE and writes body to $BODY
  local args=(-s -o "$BODY" -w '%{http_code}' --max-time 15 -X "$1" "${AUTH[@]}")
  [ -n "${3:-}" ] && args+=(-H 'Content-Type: application/json' --data "$3")
  [ -n "${4:-}" ] && args+=(-H "Idempotency-Key: $4")
  CODE=$(curl "${args[@]}" "$BASE$2" || true)
  CODE=${CODE:-000}
}
expect() { # description expected-code
  if [ "$CODE" = "$2" ]; then echo "PASS  $1 -> $CODE"; else echo "FAIL  $1 -> got $CODE, want $2: $(cat "$BODY")"; FAILED=$((FAILED + 1)); fi
}
check() { # description actual expected
  if [ "$2" = "$3" ]; then echo "PASS  $1"; else echo "FAIL  $1: got $2, want $3"; FAILED=$((FAILED + 1)); fi
}
account() { # name currency allowNegative -> prints id
  call POST /api/v1/accounts "{\"name\":\"$1\",\"currency\":\"$2\",\"allowNegative\":$3}"
  expect "create account $1" 201 >&2
  jq -r .id "$BODY"
}
transfer_body() { # debit credit amount
  echo "{\"debitAccountId\":\"$1\",\"creditAccountId\":\"$2\",\"amountMinor\":$3,\"currency\":\"NGN\",\"reference\":\"smoke-test\"}"
}

for i in $(seq 40); do
  call GET /actuator/health/readiness
  [ "$CODE" = 200 ] && break
  echo "waiting for $BASE (attempt $i, status $CODE)"
  sleep 3
done
expect "readiness (database reachable)" 200

RUN="smoke-$(date +%s)-$RANDOM"
SETTLEMENT=$(account "Settlement $RUN" NGN true)
ALICE=$(account "Alice $RUN" NGN false)
BOB=$(account "Bob $RUN" NGN false)

call POST /api/v1/transfers "$(transfer_body "$SETTLEMENT" "$ALICE" 1000000)" "$RUN-fund"; expect "fund Alice with NGN 10,000.00" 201
call POST /api/v1/transfers "$(transfer_body "$ALICE" "$BOB" 250000)" "$RUN-pay"; expect "Alice pays Bob NGN 2,500.00" 201
TRANSFER=$(jq -r .id "$BODY")
check "transfer wrote DEBIT then CREDIT" "$(jq -c '[.entries[].direction]' "$BODY")" '["DEBIT","CREDIT"]'

call POST /api/v1/transfers "$(transfer_body "$ALICE" "$BOB" 250000)" "$RUN-pay"; expect "retry with same Idempotency-Key replays" 200
check "replay returned the same transfer" "$(jq -r .id "$BODY")" "$TRANSFER"
call POST /api/v1/transfers "$(transfer_body "$ALICE" "$BOB" 1)" "$RUN-pay"; expect "same key, different body" 409
call POST /api/v1/transfers "$(transfer_body "$ALICE" "$BOB" 99999999)" "$RUN-overdraw"; expect "overdraw is refused" 422
call POST /api/v1/transfers "$(transfer_body "$ALICE" "$BOB" 0)" "$RUN-zero"; expect "zero amount is invalid" 400
call POST /api/v1/transfers "$(transfer_body "$ALICE" "$BOB" 100)"; expect "missing Idempotency-Key" 400

call GET "/api/v1/accounts/$ALICE"; expect "get Alice" 200
check "Alice balance is 750000" "$(jq -r .balanceMinor "$BODY")" 750000
call GET "/api/v1/accounts/$BOB"; check "Bob balance is 250000" "$(jq -r .balanceMinor "$BODY")" 250000
call GET "/api/v1/accounts/$ALICE/entries?limit=10"; expect "Alice statement" 200
call GET /api/v1/ledger/trial-balance; expect "trial balance" 200
check "ledger is balanced in every currency" "$(jq -r 'all(.[]; .balanced)' "$BODY")" true

echo
if [ "$FAILED" -eq 0 ]; then echo "All smoke tests passed"; else echo "$FAILED smoke test(s) failed"; fi
exit "$FAILED"
