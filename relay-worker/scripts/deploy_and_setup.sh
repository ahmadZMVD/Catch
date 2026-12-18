#!/usr/bin/env bash
set -euo pipefail

if [[ $# -lt 2 ]]; then
  echo "Usage: $0 <worker_url> <bot_username> [database_name]" >&2
  exit 1
fi

WORKER_URL="${1%/}"
BOT_USERNAME="${2#@}"
DATABASE_NAME="${3:-catch-relay-db}"

if [[ "${WORKER_URL}" != https://* ]]; then
  echo "Error: worker_url must start with https:// (got: ${WORKER_URL})" >&2
  exit 1
fi
if [[ "${WORKER_URL}" =~ \.workers\.dev(:[0-9]+)?$ ]]; then
  echo "Warning: worker_url uses *.workers.dev. For Iran / filtered-network reliability, deploy behind a custom Cloudflare-proxied domain." >&2
fi

BOT_TOKEN=""
WEBHOOK_SECRET=""
PAYLOAD=""
cleanup_secrets() {
  unset BOT_TOKEN WEBHOOK_SECRET PAYLOAD
}
trap cleanup_secrets EXIT

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
WORKER_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
WRANGLER_TOML="${WORKER_DIR}/wrangler.toml"
SCHEMA_SQL="${WORKER_DIR}/schema.sql"

cd "${WORKER_DIR}"

if [[ ! -d node_modules ]]; then
  echo "[1/7] Installing npm dependencies..."
  npm ci --no-audit --no-fund
fi

echo "[2/7] Running TypeScript typecheck and Vitest suite..."
npx tsc --noEmit
npm test

read -rsp "Enter Telegram BOT_TOKEN from @BotFather: " BOT_TOKEN
echo
if [[ -z "${BOT_TOKEN}" ]]; then
  echo "Error: BOT_TOKEN cannot be empty." >&2
  exit 1
fi

read -rsp "Enter WEBHOOK_SECRET (leave empty to auto-generate 32B random): " WEBHOOK_SECRET
echo
if [[ -z "${WEBHOOK_SECRET}" ]]; then
  WEBHOOK_SECRET="$(python3 -c 'import secrets; print(secrets.token_urlsafe(32))')"
  echo "Generated random 32-byte WEBHOOK_SECRET in memory."
fi

echo "[3/7] Checking D1 database configuration in wrangler.toml..."
if grep -q 'REPLACE_WITH_D1_DATABASE_ID' "${WRANGLER_TOML}"; then
  echo "Creating D1 database '${DATABASE_NAME}'..."
  CREATE_OUT="$(npx wrangler d1 create "${DATABASE_NAME}" 2>&1)"
  DB_ID="$(printf '%s\n' "${CREATE_OUT}" | sed -n 's/.*database_id *= *"\([0-9a-fA-F-]*\)".*/\1/p' | head -n 1)"
  if [[ -z "${DB_ID}" ]]; then
    echo "Failed to parse database_id from wrangler output:" >&2
    printf '%s\n' "${CREATE_OUT}" >&2
    exit 1
  fi
  python3 -c '
from pathlib import Path
import sys
p = Path(sys.argv[1])
p.write_text(p.read_text(encoding="utf-8").replace("REPLACE_WITH_D1_DATABASE_ID", sys.argv[2]), encoding="utf-8")
' "${WRANGLER_TOML}" "${DB_ID}"
  echo "Configured database_id=${DB_ID} in wrangler.toml"
fi

if grep -q 'REPLACE_WITH_BOT_USERNAME' "${WRANGLER_TOML}"; then
  python3 -c '
from pathlib import Path
import sys
p = Path(sys.argv[1])
p.write_text(p.read_text(encoding="utf-8").replace("REPLACE_WITH_BOT_USERNAME", sys.argv[2]), encoding="utf-8")
' "${WRANGLER_TOML}" "${BOT_USERNAME}"
  echo "Configured BOT_USERNAME=${BOT_USERNAME} in wrangler.toml"
fi

echo "[4/7] Applying schema.sql to remote D1 database '${DATABASE_NAME}'..."
npx wrangler d1 execute "${DATABASE_NAME}" --remote --file="${SCHEMA_SQL}" --yes

echo "[5/7] Uploading Wrangler secrets (BOT_TOKEN, WEBHOOK_SECRET)..."
printf '%s' "${BOT_TOKEN}" | npx wrangler secret put BOT_TOKEN
printf '%s' "${WEBHOOK_SECRET}" | npx wrangler secret put WEBHOOK_SECRET

echo "[6/7] Deploying Worker..."
npx wrangler deploy

echo "[7/7] Registering Telegram webhook and verifying /health..."
WEBHOOK_TARGET="${WORKER_URL}/tg-webhook"
PAYLOAD="$(WEBHOOK_SECRET="${WEBHOOK_SECRET}" python3 -c 'import json, os, sys; print(json.dumps({"url": sys.argv[1], "secret_token": os.environ["WEBHOOK_SECRET"], "allowed_updates": ["message"], "drop_pending_updates": False}))' "${WEBHOOK_TARGET}")"

SET_RESP="$(printf 'url = "https://api.telegram.org/bot%s/setWebhook"\n' "${BOT_TOKEN}" | curl -fsS -K - -X POST \
  -H "Content-Type: application/json" \
  -d "${PAYLOAD}")"

python3 -c '
import json, sys
data = json.loads(sys.argv[1])
assert data.get("ok") is True, f"setWebhook failed: {data}"
' "${SET_RESP}"

INFO_RESP="$(printf 'url = "https://api.telegram.org/bot%s/getWebhookInfo"\n' "${BOT_TOKEN}" | curl -fsS -K -)"
python3 -c '
import json, sys
data = json.loads(sys.argv[1])
assert data.get("ok") is True and data.get("result", {}).get("url") == sys.argv[2], f"getWebhookInfo mismatch: {data}"
' "${INFO_RESP}" "${WEBHOOK_TARGET}"
echo "Webhook verified: ${WEBHOOK_TARGET}"

HEALTH_RESP="$(curl -fsSL "${WORKER_URL}/health")"
python3 -c '
import json, sys
data = json.loads(sys.argv[1])
assert data.get("ok") is True and data.get("d1") == "ok", f"/health failed: {data}"
print("Worker /health verified:", json.dumps(data))
' "${HEALTH_RESP}"

echo "Deployment and setup complete."
