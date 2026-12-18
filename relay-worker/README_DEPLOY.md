# Catch Telegram Relay — Deployment & Operations Guide

This Cloudflare Worker + D1 relay powers Catch's Phase 2 Telegram song delivery (`arch_b_ondevice_plus_thin_relay`). All secrets (`BOT_TOKEN`, `WEBHOOK_SECRET`) stay inside Cloudflare encrypted Worker Secrets and are never committed to Git or stored in `wrangler.toml`.

---

## 1. BotFather Setup

1. Open `@BotFather` in Telegram and run `/newbot` (or select your existing Catch bot).
2. Configure commands, description, and about text using [`botfather_commands.txt`](./botfather_commands.txt):
   - `/setcommands` -> paste `status`, `unlink`, `help` lines from `botfather_commands.txt`
   - `/setdescription` -> paste description from `botfather_commands.txt`
   - `/setabouttext` -> paste about text from `botfather_commands.txt`
3. Copy your `BOT_TOKEN` (keep it secret; you will enter it interactively during deployment).

---

## 2. Custom Domain & Iran / Filtered-Network Guidance

- **Do NOT use `*.workers.dev` in production:** Both `api.telegram.org` and `*.workers.dev` are periodically DNS/SNI-blocked in Iran and filtered networks.
- **Use a Cloudflare-proxied custom domain** (e.g., `https://relay.yourdomain.com`):
  1. Add your domain to Cloudflare DNS (`Proxied` orange cloud enabled).
  2. Set SSL/TLS encryption mode to **Full (strict)**.
  3. Attach a Worker Custom Domain (`relay.yourdomain.com`) in Cloudflare Dashboard (`Workers & Pages -> catch-telegram-relay -> Settings -> Domains & Routes`).
- In Catch's Android settings, point the Relay URL to `https://relay.yourdomain.com` (or allow power users to supply their own Cloudflare Worker URL or own `@BotFather` token).

---

## 3. One-Command Deploy & Setup

Use Node 22.22.0, Python 3.11+ and an authenticated Wrangler session in the intended account. Keep local D1 and bot settings out of commits. Run these commands only during an authorized live deployment.

Both scripts run `tsc --noEmit` + `npm test` first, create/migrate the remote D1 database (`schema.sql`), securely prompt for `BOT_TOKEN` (never echoed or written to disk), upload Wrangler secrets, deploy the Worker, call Telegram `setWebhook`, and verify `getWebhookInfo` + `GET /health`.

### Windows (PowerShell 5.1+)

```powershell
cd relay-worker
.\scripts\deploy_and_setup.ps1 -WorkerUrl "https://relay.yourdomain.com" -BotUsername "YourCatchBot"
```

### macOS / Linux (Bash)

```bash
cd relay-worker
chmod +x ./scripts/deploy_and_setup.sh
./scripts/deploy_and_setup.sh "https://relay.yourdomain.com" "YourCatchBot"
```

---

## 4. Live End-to-End Smoke Test

Run [`scripts/smoke_test_live.py`](./scripts/smoke_test_live.py) (Python 3 stdlib-only) against your deployed Worker URL to verify all 5 production invariants (`/health`, bogus webhook `401`, pairing + `410` replay reject, cache-miss `.m4a` + JPEG multipart upload, and cache-hit check):

### Interactive Pairing (Tap Start in Telegram)

```bash
python3 scripts/smoke_test_live.py \
  --base-url "https://relay.yourdomain.com" \
  --bot-username "YourCatchBot"
```

### Non-Interactive (With Your Own Chat ID & Webhook Secret)

```bash
read -rsp 'Webhook secret: ' CATCH_WEBHOOK_SECRET
echo
CATCH_WEBHOOK_SECRET="$CATCH_WEBHOOK_SECRET" python3 scripts/smoke_test_live.py \
  --base-url "https://relay.yourdomain.com" \
  --chat-id 123456789
unset CATCH_WEBHOOK_SECRET
```

Expected output ends with `"all_passed": true`.
