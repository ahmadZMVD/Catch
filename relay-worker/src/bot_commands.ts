import { generateRandomBase64Url, sha256Hex } from "./crypto";
import { sendMessage } from "./telegram";
import {
  DEFAULT_PAIR_PICKUP_TTL_SEC,
  type Env,
  type PairingRow,
  type TelegramUpdate,
} from "./types";

const PAIR_NONCE_PATTERN = /^[A-Za-z0-9_-]{16,64}$/;

function parsePositiveInt(raw: string | undefined, fallback: number): number {
  if (!raw) {
    return fallback;
  }
  const parsed = Number.parseInt(raw, 10);
  return Number.isFinite(parsed) && parsed > 0 ? parsed : fallback;
}

function extractCommand(text: string): { command: string; arg: string } | null {
  const trimmed = text.trim();
  if (!trimmed.startsWith("/")) {
    return null;
  }
  const firstSpace = trimmed.search(/\s/);
  const head = firstSpace === -1 ? trimmed : trimmed.slice(0, firstSpace);
  const arg = firstSpace === -1 ? "" : trimmed.slice(firstSpace + 1).trim();
  const atIndex = head.indexOf("@");
  const command = (atIndex === -1 ? head : head.slice(0, atIndex)).toLowerCase();
  return { command, arg };
}

async function handlePairStart(
  env: Env,
  chatId: number,
  nonce: string,
  nowSec: number,
): Promise<void> {
  if (!PAIR_NONCE_PATTERN.test(nonce)) {
    await sendMessage(
      env.BOT_TOKEN,
      chatId,
      "This Catch pairing link is invalid. Open the Catch app and tap Connect Telegram Bot to generate a fresh link.",
      env.TELEGRAM_API_BASE,
    );
    return;
  }

  const nonceHash = await sha256Hex(nonce);
  const existing = await env.DB.prepare(
    "SELECT nonce_hash, poll_secret_hash, chat_id, device_token_plain_ephemeral, expires_at, consumed FROM pairings WHERE nonce_hash = ?",
  )
    .bind(nonceHash)
    .first<PairingRow>();

  if (!existing || existing.consumed !== 0 || existing.chat_id !== null || existing.expires_at < nowSec) {
    await sendMessage(
      env.BOT_TOKEN,
      chatId,
      "This Catch pairing link has expired or was already used. Return to Catch and tap Connect Telegram Bot to start a new pairing.",
      env.TELEGRAM_API_BASE,
    );
    return;
  }

  const deviceToken = generateRandomBase64Url(32);
  const tokenHash = await sha256Hex(deviceToken);
  const pickupTtl = parsePositiveInt(env.PAIR_PICKUP_TTL_SEC, DEFAULT_PAIR_PICKUP_TTL_SEC);
  const pickupExpiresAt = nowSec + pickupTtl;

  const claimResult = await env.DB.prepare(
    "UPDATE pairings SET chat_id = ?, device_token_plain_ephemeral = ?, expires_at = ? WHERE nonce_hash = ? AND consumed = 0 AND chat_id IS NULL AND expires_at >= ?",
  )
    .bind(chatId, deviceToken, pickupExpiresAt, nonceHash, nowSec)
    .run();

  if ((claimResult.meta?.changes ?? 0) !== 1) {
    await sendMessage(
      env.BOT_TOKEN,
      chatId,
      "This Catch pairing link has expired or was already used. Return to Catch and tap Connect Telegram Bot to try again.",
      env.TELEGRAM_API_BASE,
    );
    return;
  }

  await env.DB.prepare(
    "INSERT INTO devices (token_hash, chat_id, is_blocked, created_at, last_seen_at) VALUES (?, ?, 0, ?, ?)",
  )
    .bind(tokenHash, chatId, nowSec, nowSec)
    .run();

  await sendMessage(
    env.BOT_TOKEN,
    chatId,
    "Connected to Catch! Return to the Catch app now to complete setup. Captured songs you send will be delivered right here.\n\nCommands: /status, /unlink, /help",
    env.TELEGRAM_API_BASE,
  );
}

async function handleBareStart(env: Env, chatId: number): Promise<void> {
  const botHandle = env.BOT_USERNAME ? `@${env.BOT_USERNAME.replace(/^@/, "")}` : "this bot";
  await sendMessage(
    env.BOT_TOKEN,
    chatId,
    `Welcome to Catch Music Relay (${botHandle})!\n\nTo connect your Android device:\n1. Open the Catch app\n2. Open Settings -> Connect Telegram Bot\n3. Tap the pairing link and press Start\n\nAvailable commands:\n/status - Check linked devices and shared cache\n/unlink - Disconnect all linked Catch devices\n/help - Show help and troubleshooting`,
    env.TELEGRAM_API_BASE,
  );
}

async function handleStatus(env: Env, chatId: number): Promise<void> {
  const deviceRow = await env.DB.prepare(
    "SELECT COUNT(*) AS count FROM devices WHERE chat_id = ? AND is_blocked = 0",
  )
    .bind(chatId)
    .first<{ count: number }>();

  const cacheRow = await env.DB.prepare(
    "SELECT COUNT(*) AS count FROM track_cache",
  ).first<{ count: number }>();

  const linkedDevices = Number(deviceRow?.count ?? 0);
  const cachedTracks = Number(cacheRow?.count ?? 0);

  const statusLine =
    linkedDevices > 0
      ? `Status: Connected (${linkedDevices} linked ${linkedDevices === 1 ? "device" : "devices"})`
      : "Status: Not connected (0 linked devices)";

  await sendMessage(
    env.BOT_TOKEN,
    chatId,
    `Catch Relay Status\n${statusLine}\nCached tracks: ${cachedTracks}\n\nUse /unlink to disconnect all devices or /help for instructions.`,
    env.TELEGRAM_API_BASE,
  );
}

async function handleUnlink(env: Env, chatId: number): Promise<void> {
  const deleteResult = await env.DB.prepare("DELETE FROM devices WHERE chat_id = ?")
    .bind(chatId)
    .run();

  await env.DB.prepare("DELETE FROM pairings WHERE chat_id = ?").bind(chatId).run();

  const removed = Number(deleteResult.meta?.changes ?? 0);
  const replyText =
    removed > 0
      ? `Disconnected ${removed} Catch ${removed === 1 ? "device" : "devices"}. Existing device tokens have been revoked immediately. You can reconnect anytime from the Catch app.`
      : "No Catch devices are currently linked to this chat.";

  await sendMessage(env.BOT_TOKEN, chatId, replyText, env.TELEGRAM_API_BASE);
}

async function handleHelp(env: Env, chatId: number): Promise<void> {
  await sendMessage(
    env.BOT_TOKEN,
    chatId,
    "Catch Music Relay Help\n\nCommands:\n/start - Pairing instructions\n/status - Show linked device count and track cache count\n/unlink - Revoke all linked Catch devices for this chat\n/help - Show this help message\n\nTo deliver a song, capture it in Catch and tap the Telegram icon on the track row.",
    env.TELEGRAM_API_BASE,
  );
}

export async function handleTelegramUpdate(
  update: TelegramUpdate,
  env: Env,
  nowSec = Math.floor(Date.now() / 1000),
): Promise<void> {
  const message = update.message;
  if (!message || !message.chat || typeof message.chat.id !== "number") {
    return;
  }

  const chatId = message.chat.id;
  const text = typeof message.text === "string" ? message.text : "";
  const parsed = extractCommand(text);

  if (!parsed) {
    await sendMessage(
      env.BOT_TOKEN,
      chatId,
      "Use /help to see available Catch commands, or open the Catch app to connect your device.",
      env.TELEGRAM_API_BASE,
    );
    return;
  }

  switch (parsed.command) {
    case "/start":
      if (parsed.arg.startsWith("pair_")) {
        const nonce = parsed.arg.slice("pair_".length).trim();
        await handlePairStart(env, chatId, nonce, nowSec);
      } else {
        await handleBareStart(env, chatId);
      }
      return;
    case "/status":
      await handleStatus(env, chatId);
      return;
    case "/unlink":
      await handleUnlink(env, chatId);
      return;
    case "/help":
      await handleHelp(env, chatId);
      return;
    default:
      await sendMessage(
        env.BOT_TOKEN,
        chatId,
        "Unknown command. Use /status, /unlink, or /help.",
        env.TELEGRAM_API_BASE,
      );
  }
}
