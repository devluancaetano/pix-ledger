#!/usr/bin/env bash
# End-to-end demo against the deployed stack: two users, a deposit, a transfer and a retried transfer.
# Requires: aws CLI (logged in), curl, jq. Usage: ./scripts/demo.sh
set -euo pipefail

STACK=${STACK:-PixLedger}
output() {
  aws cloudformation describe-stacks --stack-name "$STACK" \
    --query "Stacks[0].Outputs[?OutputKey=='$1'].OutputValue" --output text
}
API=$(output ApiUrl)
POOL=$(output UserPoolId)
CLIENT=$(output UserPoolClientId)
PASSWORD='Demo-password-123'
# Override to trigger a risk alert, e.g. DEPOSIT=10000.00 AMOUNT=6000.00 at night (Sao Paulo time).
DEPOSIT=${DEPOSIT:-100.00}
AMOUNT=${AMOUNT:-30.00}

token_for() {
  local email=$1
  aws cognito-idp admin-create-user --user-pool-id "$POOL" --username "$email" \
    --user-attributes Name=email,Value="$email" Name=email_verified,Value=true \
    --message-action SUPPRESS >/dev/null 2>&1 || true
  aws cognito-idp admin-set-user-password --user-pool-id "$POOL" --username "$email" \
    --password "$PASSWORD" --permanent
  aws cognito-idp initiate-auth --client-id "$CLIENT" --auth-flow USER_PASSWORD_AUTH \
    --auth-parameters USERNAME="$email",PASSWORD="$PASSWORD" \
    --query 'AuthenticationResult.IdToken' --output text
}

call() { # call TOKEN METHOD PATH [BODY] [IDEMPOTENCY_KEY]
  local args=(-s -X "$2" "${API%/}$3" -H "Authorization: $1" -H 'Content-Type: application/json')
  [[ -n "${4:-}" ]] && args+=(-d "$4")
  if [[ -n "${5:-}" ]]; then
    # Headers go to a file in the current folder (works with Windows curl in Git Bash too),
    # then the status line and the replay header are printed above the JSON body.
    local headers=".demo-headers.tmp" body
    args+=(-H "Idempotency-Key: $5" -D "$headers")
    body=$(curl "${args[@]}")
    tr -d '\r' < "$headers" | grep -iE '^(HTTP/|idempotent-replayed)'
    rm -f "$headers"
    printf '%s\n' "$body" | jq .
  else
    curl "${args[@]}"
  fi
}

echo "== signing in two demo users"
ALICE=$(token_for alice@example.com)
BOB=$(token_for bob@example.com)

echo "== opening accounts"
A=$(call "$ALICE" POST /accounts | jq -r .accountId)
B=$(call "$BOB" POST /accounts | jq -r .accountId)
echo "alice=$A bob=$B"

echo "== alice deposits $DEPOSIT (sandbox)"
call "$ALICE" POST "/accounts/$A/deposits" "{\"amount\":\"$DEPOSIT\"}" | jq

KEY=$(uuidgen 2>/dev/null || cat /proc/sys/kernel/random/uuid 2>/dev/null || python -c 'import uuid; print(uuid.uuid4())')
BODY="{\"fromAccountId\":\"$A\",\"toAccountId\":\"$B\",\"amount\":\"$AMOUNT\",\"description\":\"pizza\"}"
echo "== transfer $AMOUNT (Idempotency-Key: $KEY)"
call "$ALICE" POST /transfers "$BODY" "$KEY"
echo "== same request again: must be replayed, not charged twice"
call "$ALICE" POST /transfers "$BODY" "$KEY"

echo "== balances"
call "$ALICE" GET "/accounts/$A" | jq -c
call "$BOB" GET "/accounts/$B" | jq -c
echo "== alice's statement"
call "$ALICE" GET "/accounts/$A/statement?limit=10" | jq
