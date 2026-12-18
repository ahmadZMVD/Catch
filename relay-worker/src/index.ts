import { handleTelegramUpdate } from "./bot_commands";
import { isValidSha256Hex, sha256Hex, timingSafeEqual } from "./crypto";
import { sendAudioByFileId, sendChatAction, streamUploadAudio } from "./telegram";
import {
  DEFAULT_MAX_UPLOAD_BYTES,
  DEFAULT_PAIR_INIT_TTL_SEC,
  SERVICE_NAME,
  SERVICE_VERSION,
  type DeliverCheckRequest,
  type DeliveryIdempotencyRow,
  type DeviceRow,
  type Env,
  type PairInitRequest,
  type PairingRow,
  type TelegramUpdate,
  type TrackCacheRow,
} from "./types";

function jsonResponse(
  body: unknown,
  status = 200,
  extraHeaders?: Record<string, string>,
): Response {
  const headers = new Headers({
    "Content-Type": "application/json; charset=utf-8",
    "Cache-Control": "no-store",
  });
  if (extraHeaders) {
    for (const [key, value] of Object.entries(extraHeaders)) {
      headers.set(key, value);
    }
  }
  return new Response(JSON.stringify(body), { status, headers });
}

function nowEpochSec(): number {
  return Math.floor(Date.now() / 1000);
}

function parsePositiveInt(raw: string | undefined, fallback: number): number {
  if (!raw) {
    return fallback;
  }
  const parsed = Number.parseInt(raw, 10);
  return Number.isFinite(parsed) && parsed > 0 ? parsed : fallback;
}

function decodeOptionalHeader(raw: string | null): string | undefined {
  if (raw === null) {
    return undefined;
  }
  const trimmed = raw.trim();
  if (!trimmed) {
    return undefined;
  }
  try {
    return decodeURIComponent(trimmed);
  } catch {
    return trimmed;
  }
}

function parseOptionalDuration(raw: string | null): number | undefined {
  if (raw === null || raw.trim() === "") {
    return undefined;
  }
  const parsed = Number.parseInt(raw.trim(), 10);
  if (!Number.isFinite(parsed) || parsed < 0) {
    return undefined;
  }
  return parsed;
}

async function authenticateDevice(
  request: Request,
  env: Env,
  nowSec: number,
): Promise<{ ok: true; device: DeviceRow } | { ok: false; response: Response }> {
  const authHeader = request.headers.get("Authorization");
  if (!authHeader || !authHeader.startsWith("Bearer ")) {
    return {
      ok: false,
      response: jsonResponse(
        { error_code: "UNAUTHORIZED", message: "Missing or invalid device token" },
        401,
      ),
    };
  }

  const token = authHeader.slice("Bearer ".length).trim();
  if (!token) {
    return {
      ok: false,
      response: jsonResponse(
        { error_code: "UNAUTHORIZED", message: "Missing or invalid device token" },
        401,
      ),
    };
  }

  const tokenHash = await sha256Hex(token);
  const device = await env.DB.prepare(
    "SELECT token_hash, chat_id, is_blocked, created_at, last_seen_at FROM devices WHERE token_hash = ?",
  )
    .bind(tokenHash)
    .first<DeviceRow>();

  if (!device) {
    return {
      ok: false,
      response: jsonResponse(
        { error_code: "UNAUTHORIZED", message: "Missing or invalid device token" },
        401,
      ),
    };
  }

  if (device.is_blocked === 1) {
    return {
      ok: false,
      response: jsonResponse(
        { error_code: "BOT_BLOCKED", message: "Bot was blocked by the user" },
        403,
      ),
    };
  }

  await env.DB.prepare("UPDATE devices SET last_seen_at = ? WHERE token_hash = ?")
    .bind(nowSec, tokenHash)
    .run();

  return { ok: true, device };
}

async function handleHealth(env: Env): Promise<Response> {
  try {
    const row = await env.DB.prepare("SELECT 1 AS ok").first<{ ok: number }>();
    if (row && Number(row.ok) === 1) {
      return jsonResponse(
        {
          ok: true,
          service: SERVICE_NAME,
          d1: "ok",
          version: SERVICE_VERSION,
        },
        200,
      );
    }
  } catch {
    // Fall through to 503 response.
  }

  return jsonResponse(
    {
      ok: false,
      service: SERVICE_NAME,
      d1: "error",
      version: SERVICE_VERSION,
      error_code: "D1_UNAVAILABLE",
    },
    503,
  );
}

async function handlePairInit(request: Request, env: Env): Promise<Response> {
  let body: Partial<PairInitRequest>;
  try {
    body = (await request.json()) as Partial<PairInitRequest>;
  } catch {
    return jsonResponse({ error_code: "INVALID_JSON" }, 400);
  }

  if (
    !body ||
    !isValidSha256Hex(body.nonce_hash) ||
    !isValidSha256Hex(body.poll_secret_hash)
  ) {
    return jsonResponse(
      {
        error_code: "INVALID_REQUEST",
        message: "nonce_hash and poll_secret_hash must be 64-char lowercase hex SHA-256",
      },
      400,
    );
  }

  const nowSec = nowEpochSec();
  const ttlSec = parsePositiveInt(env.PAIR_INIT_TTL_SEC, DEFAULT_PAIR_INIT_TTL_SEC);
  const expiresAt = nowSec + ttlSec;

  await env.DB.prepare("DELETE FROM pairings WHERE expires_at < ?")
    .bind(nowSec)
    .run();

  try {
    await env.DB.prepare(
      "INSERT INTO pairings (nonce_hash, poll_secret_hash, chat_id, device_token_plain_ephemeral, expires_at, consumed) VALUES (?, ?, NULL, NULL, ?, 0)",
    )
      .bind(body.nonce_hash, body.poll_secret_hash, expiresAt)
      .run();
  } catch {
    return jsonResponse(
      { error_code: "NONCE_CONFLICT", message: "Pairing nonce already exists" },
      409,
    );
  }

  return jsonResponse({ ok: true, expires_in_sec: ttlSec }, 201);
}

async function handleTelegramWebhook(request: Request, env: Env): Promise<Response> {
  const secretHeader = request.headers.get("X-Telegram-Bot-Api-Secret-Token");
  if (
    !secretHeader ||
    !env.WEBHOOK_SECRET ||
    !(await timingSafeEqual(secretHeader, env.WEBHOOK_SECRET))
  ) {
    return jsonResponse({ error_code: "INVALID_WEBHOOK_SECRET" }, 401);
  }

  let update: TelegramUpdate;
  try {
    update = (await request.json()) as TelegramUpdate;
  } catch {
    return jsonResponse({ error_code: "INVALID_JSON" }, 400);
  }

  await handleTelegramUpdate(update, env, nowEpochSec());
  return jsonResponse({ ok: true }, 200);
}

async function handlePairPoll(request: Request, env: Env): Promise<Response> {
  const url = new URL(request.url);
  const nonce = url.searchParams.get("nonce")?.trim() ?? "";
  const secret = url.searchParams.get("secret")?.trim() ?? "";

  if (!nonce || !secret) {
    return jsonResponse(
      { error_code: "INVALID_REQUEST", message: "nonce and secret query params are required" },
      400,
    );
  }

  const [nonceHash, secretHash] = await Promise.all([
    sha256Hex(nonce),
    sha256Hex(secret),
  ]);

  const row = await env.DB.prepare(
    "SELECT nonce_hash, poll_secret_hash, chat_id, device_token_plain_ephemeral, expires_at, consumed FROM pairings WHERE nonce_hash = ?",
  )
    .bind(nonceHash)
    .first<PairingRow>();

  if (!row) {
    return jsonResponse({ error_code: "NOT_FOUND" }, 404);
  }

  if (!(await timingSafeEqual(secretHash, row.poll_secret_hash))) {
    return jsonResponse(
      {
        error_code: "INVALID_SECRET",
        message: "Invalid pairing nonce or poll secret",
      },
      401,
    );
  }

  const nowSec = nowEpochSec();
  if (row.consumed !== 0 || nowSec > row.expires_at) {
    return jsonResponse(
      {
        status: "EXPIRED",
        error_code: "EXPIRED",
        message: "Pairing session expired or already consumed",
      },
      410,
    );
  }

  if (row.chat_id === null || !row.device_token_plain_ephemeral) {
    return jsonResponse({ status: "PENDING" }, 202);
  }

  const consumeResult = await env.DB.prepare(
    "UPDATE pairings SET consumed = 1, device_token_plain_ephemeral = NULL WHERE nonce_hash = ? AND consumed = 0",
  )
    .bind(nonceHash)
    .run();

  if ((consumeResult.meta?.changes ?? 0) !== 1) {
    return jsonResponse(
      {
        status: "EXPIRED",
        error_code: "EXPIRED",
        message: "Pairing session expired or already consumed",
      },
      410,
    );
  }

  return jsonResponse(
    {
      status: "PAIRED",
      device_token: row.device_token_plain_ephemeral,
    },
    200,
  );
}

async function markDeviceBlocked(env: Env, tokenHash: string): Promise<void> {
  await env.DB.prepare("UPDATE devices SET is_blocked = 1 WHERE token_hash = ?")
    .bind(tokenHash)
    .run();
}

async function handleDeliverCheck(request: Request, env: Env): Promise<Response> {
  const nowSec = nowEpochSec();
  const auth = await authenticateDevice(request, env, nowSec);
  if (!auth.ok) {
    return auth.response;
  }

  let body: Partial<DeliverCheckRequest>;
  try {
    body = (await request.json()) as Partial<DeliverCheckRequest>;
  } catch {
    return jsonResponse({ error_code: "INVALID_JSON" }, 400);
  }

  if (
    !body ||
    !isValidSha256Hex(body.track_key) ||
    typeof body.idempotency_key !== "string" ||
    body.idempotency_key.trim().length === 0
  ) {
    return jsonResponse(
      {
        error_code: "INVALID_REQUEST",
        message: "track_key (64-hex) and idempotency_key are required",
      },
      400,
    );
  }

  const idempotencyKey = body.idempotency_key.trim();
  const existingIdem = await env.DB.prepare(
    "SELECT idempotency_key, status, message_id, created_at FROM delivery_idempotency WHERE idempotency_key = ?",
  )
    .bind(idempotencyKey)
    .first<DeliveryIdempotencyRow>();

  if (existingIdem && existingIdem.status === "DELIVERED") {
    return jsonResponse(
      {
        status: "DELIVERED",
        cache_hit: false,
        deduped: true,
        ...(existingIdem.message_id !== null ? { message_id: existingIdem.message_id } : {}),
      },
      200,
    );
  }

  const cached = await env.DB.prepare(
    "SELECT track_key, file_id, title, performer, duration_sec, file_size_bytes, created_at, hit_count FROM track_cache WHERE track_key = ?",
  )
    .bind(body.track_key)
    .first<TrackCacheRow>();

  if (!cached) {
    return jsonResponse({ status: "MISS" }, 200);
  }

  const actionResult = await sendChatAction(
    env.BOT_TOKEN,
    auth.device.chat_id,
    "upload_document",
    env.TELEGRAM_API_BASE,
  );
  if (actionResult.blocked) {
    await markDeviceBlocked(env, auth.device.token_hash);
    return jsonResponse(
      { error_code: "BOT_BLOCKED", message: "Bot was blocked by the user" },
      403,
    );
  }
  if (actionResult.rateLimited) {
    const retryAfter = actionResult.retryAfter ?? 5;
    return jsonResponse(
      {
        error_code: "RATE_LIMITED",
        retry_after: retryAfter,
        message: "Too Many Requests",
      },
      429,
      { "Retry-After": String(retryAfter) },
    );
  }

  const sendResult = await sendAudioByFileId(
    env.BOT_TOKEN,
    auth.device.chat_id,
    {
      fileId: cached.file_id,
      title: typeof body.title === "string" && body.title.trim() ? body.title.trim() : cached.title,
      performer:
        typeof body.performer === "string" && body.performer.trim()
          ? body.performer.trim()
          : cached.performer,
      duration:
        typeof body.duration_sec === "number" && Number.isFinite(body.duration_sec)
          ? body.duration_sec
          : cached.duration_sec ?? undefined,
      caption: typeof body.caption === "string" && body.caption.trim() ? body.caption.trim() : undefined,
    },
    env.TELEGRAM_API_BASE,
  );

  if (sendResult.blocked) {
    await markDeviceBlocked(env, auth.device.token_hash);
    return jsonResponse(
      { error_code: "BOT_BLOCKED", message: "Bot was blocked by the user" },
      403,
    );
  }

  if (sendResult.rateLimited) {
    const retryAfter = sendResult.retryAfter ?? 5;
    return jsonResponse(
      {
        error_code: "RATE_LIMITED",
        retry_after: retryAfter,
        message: "Too Many Requests",
      },
      429,
      { "Retry-After": String(retryAfter) },
    );
  }

  if (!sendResult.ok) {
    return jsonResponse(
      {
        error_code: "TELEGRAM_UPSTREAM_ERROR",
        message: sendResult.description ?? "Failed to send audio via Telegram",
      },
      502,
    );
  }

  const messageId = sendResult.result?.message_id ?? null;

  await env.DB.prepare("UPDATE track_cache SET hit_count = hit_count + 1 WHERE track_key = ?")
    .bind(body.track_key)
    .run();

  await env.DB.prepare(
    "INSERT OR REPLACE INTO delivery_idempotency (idempotency_key, status, message_id, created_at) VALUES (?, 'DELIVERED', ?, ?)",
  )
    .bind(idempotencyKey, messageId, nowSec)
    .run();

  return jsonResponse(
    {
      status: "DELIVERED",
      cache_hit: true,
      deduped: false,
      file_id: cached.file_id,
      ...(messageId !== null ? { message_id: messageId } : {}),
    },
    200,
  );
}

async function handleDeliverUpload(request: Request, env: Env): Promise<Response> {
  const nowSec = nowEpochSec();
  const auth = await authenticateDevice(request, env, nowSec);
  if (!auth.ok) {
    return auth.response;
  }

  const trackKey = request.headers.get("X-Track-Key")?.trim() ?? "";
  const idempotencyKey = request.headers.get("X-Idempotency-Key")?.trim() ?? "";
  const contentType = request.headers.get("Content-Type") ?? "";
  const contentLengthHeader = request.headers.get("Content-Length");

  if (!isValidSha256Hex(trackKey) || !idempotencyKey) {
    return jsonResponse(
      {
        error_code: "INVALID_REQUEST",
        message: "X-Track-Key (64-hex) and X-Idempotency-Key headers are required",
      },
      400,
    );
  }

  if (!contentType.toLowerCase().includes("multipart/form-data")) {
    return jsonResponse(
      {
        error_code: "INVALID_CONTENT_TYPE",
        message: "Content-Type must be multipart/form-data",
      },
      400,
    );
  }

  const maxUploadBytes = parsePositiveInt(env.MAX_UPLOAD_BYTES, DEFAULT_MAX_UPLOAD_BYTES);
  let parsedContentLength: number | null = null;
  if (contentLengthHeader !== null) {
    parsedContentLength = Number.parseInt(contentLengthHeader.trim(), 10);
    if (!Number.isFinite(parsedContentLength) || parsedContentLength < 0) {
      return jsonResponse(
        { error_code: "INVALID_CONTENT_LENGTH", message: "Invalid Content-Length header" },
        400,
      );
    }
    if (parsedContentLength > maxUploadBytes) {
      return jsonResponse(
        {
          error_code: "PAYLOAD_TOO_LARGE",
          max_upload_bytes: maxUploadBytes,
          message: "Upload exceeds MAX_UPLOAD_BYTES limit",
        },
        413,
      );
    }
  }

  const existingIdem = await env.DB.prepare(
    "SELECT idempotency_key, status, message_id, created_at FROM delivery_idempotency WHERE idempotency_key = ?",
  )
    .bind(idempotencyKey)
    .first<DeliveryIdempotencyRow>();

  if (existingIdem && existingIdem.status === "DELIVERED") {
    return jsonResponse(
      {
        status: "DELIVERED",
        cache_hit: false,
        deduped: true,
        ...(existingIdem.message_id !== null ? { message_id: existingIdem.message_id } : {}),
      },
      200,
    );
  }

  if (!request.body) {
    return jsonResponse(
      { error_code: "EMPTY_BODY", message: "Multipart upload body is required" },
      400,
    );
  }

  const title = decodeOptionalHeader(request.headers.get("X-Track-Title")) ?? "";
  const performer = decodeOptionalHeader(request.headers.get("X-Track-Performer")) ?? "";
  const duration = parseOptionalDuration(request.headers.get("X-Track-Duration"));
  const hasThumbnailHeader = (request.headers.get("X-Has-Thumbnail") ?? "").trim().toLowerCase();
  const hasThumbnail = hasThumbnailHeader === "true" || hasThumbnailHeader === "1";
  const caption = decodeOptionalHeader(request.headers.get("X-Track-Caption"));

  const actionResult = await sendChatAction(
    env.BOT_TOKEN,
    auth.device.chat_id,
    "upload_document",
    env.TELEGRAM_API_BASE,
  );
  if (actionResult.blocked) {
    await markDeviceBlocked(env, auth.device.token_hash);
    return jsonResponse(
      { error_code: "BOT_BLOCKED", message: "Bot was blocked by the user" },
      403,
    );
  }
  if (actionResult.rateLimited) {
    const retryAfter = actionResult.retryAfter ?? 5;
    return jsonResponse(
      {
        error_code: "RATE_LIMITED",
        retry_after: retryAfter,
        message: "Too Many Requests",
      },
      429,
      { "Retry-After": String(retryAfter) },
    );
  }

  const uploadResult = await streamUploadAudio(
    env.BOT_TOKEN,
    auth.device.chat_id,
    {
      body: request.body,
      contentType,
      contentLength: contentLengthHeader,
      title: title || undefined,
      performer: performer || undefined,
      duration,
      hasThumbnail,
      caption,
    },
    env.TELEGRAM_API_BASE,
  );

  if (uploadResult.blocked) {
    await markDeviceBlocked(env, auth.device.token_hash);
    return jsonResponse(
      { error_code: "BOT_BLOCKED", message: "Bot was blocked by the user" },
      403,
    );
  }

  if (uploadResult.rateLimited) {
    const retryAfter = uploadResult.retryAfter ?? 5;
    return jsonResponse(
      {
        error_code: "RATE_LIMITED",
        retry_after: retryAfter,
        message: "Too Many Requests",
      },
      429,
      { "Retry-After": String(retryAfter) },
    );
  }

  if (!uploadResult.ok) {
    return jsonResponse(
      {
        error_code: "TELEGRAM_UPSTREAM_ERROR",
        message: uploadResult.description ?? "Failed to upload audio to Telegram",
      },
      502,
    );
  }

  const fileId =
    uploadResult.result?.audio?.file_id ??
    uploadResult.result?.document?.file_id ??
    "";
  const messageId = uploadResult.result?.message_id ?? null;
  const fileSizeBytes =
    uploadResult.result?.audio?.file_size ??
    uploadResult.result?.document?.file_size ??
    parsedContentLength;

  if (fileId) {
    await env.DB.prepare(
      `INSERT INTO track_cache (track_key, file_id, title, performer, duration_sec, file_size_bytes, created_at, hit_count)
       VALUES (?, ?, ?, ?, ?, ?, ?, 0)
       ON CONFLICT(track_key) DO UPDATE SET
         file_id = excluded.file_id,
         title = excluded.title,
         performer = excluded.performer,
         duration_sec = excluded.duration_sec,
         file_size_bytes = excluded.file_size_bytes`,
    )
      .bind(
        trackKey,
        fileId,
        title || uploadResult.result?.audio?.title || "Unknown Title",
        performer || uploadResult.result?.audio?.performer || "Unknown Artist",
        duration ?? uploadResult.result?.audio?.duration ?? null,
        fileSizeBytes,
        nowSec,
      )
      .run();
  }

  await env.DB.prepare(
    "INSERT OR REPLACE INTO delivery_idempotency (idempotency_key, status, message_id, created_at) VALUES (?, 'DELIVERED', ?, ?)",
  )
    .bind(idempotencyKey, messageId, nowSec)
    .run();

  return jsonResponse(
    {
      status: "DELIVERED",
      cache_hit: false,
      deduped: false,
      file_id: fileId,
      ...(messageId !== null ? { message_id: messageId } : {}),
    },
    200,
  );
}

export default {
  async fetch(request: Request, env: Env): Promise<Response> {
    const url = new URL(request.url);
    const { pathname } = url;
    const method = request.method.toUpperCase();

    if (method === "GET" && pathname === "/health") {
      return handleHealth(env);
    }
    if (method === "POST" && pathname === "/api/pair/init") {
      return handlePairInit(request, env);
    }
    if (method === "POST" && pathname === "/tg-webhook") {
      return handleTelegramWebhook(request, env);
    }
    if (method === "GET" && pathname === "/api/pair/poll") {
      return handlePairPoll(request, env);
    }
    if (method === "POST" && pathname === "/api/deliver-check") {
      return handleDeliverCheck(request, env);
    }
    if (method === "POST" && pathname === "/api/deliver-upload") {
      return handleDeliverUpload(request, env);
    }

    return jsonResponse({ error_code: "NOT_FOUND" }, 404);
  },
};
