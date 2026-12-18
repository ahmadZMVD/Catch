import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import { DatabaseSync } from "node:sqlite";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import {
  generateRandomBase64Url,
  isValidSha256Hex,
  sha256Hex,
  timingSafeEqual,
} from "../src/crypto";
import worker from "../src/index";
import type { Env } from "../src/types";

const SCHEMA_SQL = readFileSync(
  resolve(import.meta.dirname, "../schema.sql"),
  "utf8",
);

const WIRE_CONTRACTS = JSON.parse(
  readFileSync(
    resolve(import.meta.dirname, "./fixtures/wire_contracts.json"),
    "utf8",
  ),
) as {
  schema_version: number;
  endpoints: {
    health: { cases: { OK: { status: number; response: Record<string, unknown> } } };
    pair_init: { cases: { CREATED: { status: number; response: Record<string, unknown> } } };
    pair_poll: {
      cases: {
        PENDING: { status: number; response: Record<string, unknown> };
        PAIRED: { status: number; response: Record<string, unknown> };
        EXPIRED: { status: number; response: Record<string, unknown> };
        INVALID_SECRET: { status: number; response: Record<string, unknown> };
      };
    };
    deliver_check: {
      cases: {
        HIT: { status: number; response: Record<string, unknown> };
        DEDUPED: { status: number; response: Record<string, unknown> };
        MISS: { status: number; response: Record<string, unknown> };
        UNAUTHORIZED: { status: number; response: Record<string, unknown> };
        BOT_BLOCKED: { status: number; response: Record<string, unknown> };
        RATE_LIMITED: {
          status: number;
          response_headers: Record<string, string>;
          response: Record<string, unknown>;
        };
      };
    };
    deliver_upload: {
      cases: {
        DELIVERED: { status: number; response: Record<string, unknown> };
        DEDUPED: { status: number; response: Record<string, unknown> };
        PAYLOAD_TOO_LARGE: { status: number; response: Record<string, unknown> };
        BOT_BLOCKED: { status: number; response: Record<string, unknown> };
        RATE_LIMITED: {
          status: number;
          response_headers: Record<string, string>;
          response: Record<string, unknown>;
        };
      };
    };
  };
};

type SqlParam = string | number | bigint | Uint8Array | null;

function createSqliteD1Adapter(db: DatabaseSync): D1Database {
  const buildStatement = (query: string, boundParams: SqlParam[] = []): D1PreparedStatement => {
    const stmt = {
      bind(...values: unknown[]): D1PreparedStatement {
        const normalized = values.map((v) => (v === undefined ? null : (v as SqlParam)));
        return buildStatement(query, normalized);
      },
      async first<T = Record<string, unknown>>(colName?: string): Promise<T | null> {
        const prepared = db.prepare(query);
        const row = prepared.get(...boundParams) as Record<string, unknown> | undefined;
        if (!row) {
          return null;
        }
        if (colName !== undefined) {
          return (row[colName] as T) ?? null;
        }
        return row as T;
      },
      async run<T = Record<string, unknown>>(): Promise<D1Result<T>> {
        const prepared = db.prepare(query);
        const info = prepared.run(...boundParams);
        return {
          results: [],
          success: true,
          meta: {
            duration: 0,
            size_after: 0,
            rows_read: 0,
            rows_written: Number(info.changes ?? 0),
            last_row_id: Number(info.lastInsertRowid ?? 0),
            changed_db: Number(info.changes ?? 0) > 0,
            changes: Number(info.changes ?? 0),
          },
        };
      },
      async all<T = Record<string, unknown>>(): Promise<D1Result<T>> {
        const prepared = db.prepare(query);
        const rows = prepared.all(...boundParams) as T[];
        return {
          results: rows,
          success: true,
          meta: {
            duration: 0,
            size_after: 0,
            rows_read: rows.length,
            rows_written: 0,
            last_row_id: 0,
            changed_db: false,
            changes: 0,
          },
        };
      },
      async raw<T = unknown[]>(): Promise<T[]> {
        const prepared = db.prepare(query);
        const rows = prepared.all(...boundParams) as Record<string, unknown>[];
        return rows.map((row) => Object.values(row) as T);
      },
    };
    return stmt as unknown as D1PreparedStatement;
  };

  const adapter = {
    prepare(query: string): D1PreparedStatement {
      return buildStatement(query);
    },
    async exec(query: string): Promise<D1ExecResult> {
      db.exec(query);
      return { count: 1, duration: 0 };
    },
    async batch<T = unknown>(statements: D1PreparedStatement[]): Promise<D1Result<T>[]> {
      const results: D1Result<T>[] = [];
      for (const s of statements) {
        results.push(await s.run<T>());
      }
      return results;
    },
    async dump(): Promise<ArrayBuffer> {
      return new ArrayBuffer(0);
    },
  };

  return adapter as unknown as D1Database;
}

interface RecordedTelegramCall {
  method: string;
  url: string;
  searchParams: Record<string, string>;
  headers: Record<string, string>;
  jsonBody?: Record<string, unknown>;
  rawBodyBytes?: Uint8Array;
}

async function readStreamBytes(stream: ReadableStream<Uint8Array>): Promise<Uint8Array> {
  const reader = stream.getReader();
  const chunks: Uint8Array[] = [];
  let total = 0;
  while (true) {
    const { done, value } = await reader.read();
    if (done) {
      break;
    }
    if (value) {
      chunks.push(value);
      total += value.byteLength;
    }
  }
  const merged = new Uint8Array(total);
  let offset = 0;
  for (const chunk of chunks) {
    merged.set(chunk, offset);
    offset += chunk.byteLength;
  }
  return merged;
}

const TEST_BOT_TOKEN = "123456789:TEST_BOT_TOKEN_SECRET";
const TEST_WEBHOOK_SECRET = "whsec_catch_test_secret_2026_constant_time";
const TEST_API_BASE = "https://mock.telegram.local";
const TEST_TRACK_KEY =
  "1111222233334444555566667777888899990000aaaabbbbccccddddeeeeffff";

describe("Catch Telegram Relay Worker (real SQLite D1 runtime)", () => {
  let sqlite: DatabaseSync;
  let env: Env;
  let tgCalls: RecordedTelegramCall[];
  let tgHandler: (call: RecordedTelegramCall) => Response;
  let fetchSpy: ReturnType<typeof vi.spyOn>;

  beforeEach(() => {
    sqlite = new DatabaseSync(":memory:");
    sqlite.exec(SCHEMA_SQL);

    env = {
      DB: createSqliteD1Adapter(sqlite),
      BOT_TOKEN: TEST_BOT_TOKEN,
      WEBHOOK_SECRET: TEST_WEBHOOK_SECRET,
      BOT_USERNAME: "CatchMusicRelayBot",
      MAX_UPLOAD_BYTES: "50331648",
      PAIR_INIT_TTL_SEC: "300",
      PAIR_PICKUP_TTL_SEC: "60",
      TELEGRAM_API_BASE: TEST_API_BASE,
    };

    tgCalls = [];
    let nextMessageId = 1001;
    tgHandler = (call) => {
      if (call.method === "sendMessage") {
        return new Response(
          JSON.stringify({
            ok: true,
            result: {
              message_id: nextMessageId++,
              chat: { id: Number(call.jsonBody?.chat_id ?? 0), type: "private" },
              text: String(call.jsonBody?.text ?? ""),
            },
          }),
          { status: 200, headers: { "Content-Type": "application/json" } },
        );
      }
      if (call.method === "sendChatAction") {
        return new Response(JSON.stringify({ ok: true, result: true }), {
          status: 200,
          headers: { "Content-Type": "application/json" },
        });
      }
      if (call.method === "sendAudio") {
        const msgId = nextMessageId++;
        return new Response(
          JSON.stringify({
            ok: true,
            result: {
              message_id: msgId,
              chat: {
                id: Number(call.jsonBody?.chat_id ?? call.searchParams.chat_id ?? 0),
                type: "private",
              },
              audio: {
                file_id: "CQACAgIAAxkBAAIBZ2aBcDeFgHiJkLmNoPqRsTuVwXyZ",
                duration: 244,
                title: "Midnight City",
                performer: "M83",
                file_size: 4096,
              },
            },
          }),
          { status: 200, headers: { "Content-Type": "application/json" } },
        );
      }
      return new Response(JSON.stringify({ ok: false, description: "Unknown method" }), {
        status: 404,
      });
    };

    fetchSpy = vi.spyOn(globalThis, "fetch").mockImplementation(async (input, init) => {
      const urlStr = typeof input === "string" ? input : input instanceof URL ? input.toString() : input.url;
      const parsedUrl = new URL(urlStr);
      const expectedPrefix = `/bot${TEST_BOT_TOKEN}/`;
      expect(parsedUrl.pathname.startsWith(expectedPrefix)).toBe(true);
      const method = parsedUrl.pathname.slice(expectedPrefix.length);

      const headers: Record<string, string> = {};
      const reqHeaders = new Headers(init?.headers);
      reqHeaders.forEach((value, key) => {
        headers[key.toLowerCase()] = value;
      });

      const searchParams: Record<string, string> = {};
      parsedUrl.searchParams.forEach((value, key) => {
        searchParams[key] = value;
      });

      const recorded: RecordedTelegramCall = {
        method,
        url: urlStr,
        searchParams,
        headers,
      };

      if (typeof init?.body === "string") {
        try {
          recorded.jsonBody = JSON.parse(init.body) as Record<string, unknown>;
        } catch {
          recorded.rawBodyBytes = new TextEncoder().encode(init.body);
        }
      } else if (init?.body instanceof ReadableStream) {
        recorded.rawBodyBytes = await readStreamBytes(init.body as ReadableStream<Uint8Array>);
      }

      tgCalls.push(recorded);
      return tgHandler(recorded);
    });
  });

  afterEach(() => {
    fetchSpy.mockRestore();
    sqlite.close();
  });

  async function pairDevice(chatId = 987654321): Promise<{
    nonce: string;
    secret: string;
    deviceToken: string;
  }> {
    const nonce = generateRandomBase64Url(24);
    const secret = generateRandomBase64Url(32);
    const nonceHash = await sha256Hex(nonce);
    const secretHash = await sha256Hex(secret);

    const initRes = await worker.fetch(
      new Request("https://relay.catchmusic.app/api/pair/init", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          nonce_hash: nonceHash,
          poll_secret_hash: secretHash,
        }),
      }),
      env,
    );
    expect(initRes.status).toBe(201);

    const webhookRes = await worker.fetch(
      new Request("https://relay.catchmusic.app/tg-webhook", {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          "X-Telegram-Bot-Api-Secret-Token": TEST_WEBHOOK_SECRET,
        },
        body: JSON.stringify({
          update_id: 1,
          message: {
            message_id: 10,
            chat: { id: chatId, type: "private" },
            text: `/start pair_${nonce}`,
          },
        }),
      }),
      env,
    );
    expect(webhookRes.status).toBe(200);

    const pollRes = await worker.fetch(
      new Request(
        `https://relay.catchmusic.app/api/pair/poll?nonce=${encodeURIComponent(nonce)}&secret=${encodeURIComponent(secret)}`,
        { method: "GET" },
      ),
      env,
    );
    expect(pollRes.status).toBe(200);
    const pollJson = (await pollRes.json()) as { status: string; device_token: string };
    expect(pollJson.status).toBe("PAIRED");
    expect(pollJson.device_token.length).toBeGreaterThanOrEqual(32);

    return { nonce, secret, deviceToken: pollJson.device_token };
  }

  it("TC-P2-27: GET /health runs SELECT 1 AS ok against real SQLite and matches wire_contracts.json", async () => {
    const res = await worker.fetch(
      new Request("https://relay.catchmusic.app/health", { method: "GET" }),
      env,
    );
    expect(res.status).toBe(WIRE_CONTRACTS.endpoints.health.cases.OK.status);
    const json = await res.json();
    expect(json).toEqual(WIRE_CONTRACTS.endpoints.health.cases.OK.response);

    const brokenEnv: Env = {
      ...env,
      DB: {
        prepare() {
          throw new Error("D1 offline");
        },
      } as unknown as D1Database,
    };
    const failRes = await worker.fetch(
      new Request("https://relay.catchmusic.app/health", { method: "GET" }),
      brokenEnv,
    );
    expect(failRes.status).toBe(503);
    const failJson = (await failRes.json()) as { ok: boolean; d1: string };
    expect(failJson.ok).toBe(false);
    expect(failJson.d1).toBe("error");
  });

  it("TC-P2-28: Replay-proof pairing init -> PENDING -> /start pair -> PAIRED -> 1-time pickup 410 EXPIRED + secret validation", async () => {
    // Seed an expired pairing row to verify purge on init
    sqlite
      .prepare(
        "INSERT INTO pairings (nonce_hash, poll_secret_hash, expires_at, consumed) VALUES (?, ?, ?, 0)",
      )
      .run(
        "0000000000000000000000000000000000000000000000000000000000000000",
        "1111111111111111111111111111111111111111111111111111111111111111",
        Math.floor(Date.now() / 1000) - 10,
      );

    const nonce = generateRandomBase64Url(24);
    const secret = generateRandomBase64Url(32);
    const nonceHash = await sha256Hex(nonce);
    const secretHash = await sha256Hex(secret);

    const initRes = await worker.fetch(
      new Request("https://relay.catchmusic.app/api/pair/init", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ nonce_hash: nonceHash, poll_secret_hash: secretHash }),
      }),
      env,
    );
    expect(initRes.status).toBe(WIRE_CONTRACTS.endpoints.pair_init.cases.CREATED.status);
    expect(await initRes.json()).toEqual(
      WIRE_CONTRACTS.endpoints.pair_init.cases.CREATED.response,
    );

    // Expired row was purged
    const expiredCount = sqlite
      .prepare("SELECT COUNT(*) AS cnt FROM pairings WHERE nonce_hash = ?")
      .get("0000000000000000000000000000000000000000000000000000000000000000") as {
      cnt: number;
    };
    expect(expiredCount.cnt).toBe(0);

    // Unknown nonce -> 404 NOT_FOUND
    const notFoundRes = await worker.fetch(
      new Request("https://relay.catchmusic.app/api/pair/poll?nonce=unknown&secret=abc"),
      env,
    );
    expect(notFoundRes.status).toBe(404);
    expect((await notFoundRes.json()) as Record<string, unknown>).toMatchObject({
      error_code: "NOT_FOUND",
    });

    // Wrong poll secret -> 401 INVALID_SECRET
    const badSecretRes = await worker.fetch(
      new Request(
        `https://relay.catchmusic.app/api/pair/poll?nonce=${encodeURIComponent(nonce)}&secret=wrong_secret`,
      ),
      env,
    );
    expect(badSecretRes.status).toBe(
      WIRE_CONTRACTS.endpoints.pair_poll.cases.INVALID_SECRET.status,
    );
    expect(await badSecretRes.json()).toEqual(
      WIRE_CONTRACTS.endpoints.pair_poll.cases.INVALID_SECRET.response,
    );

    // Before Telegram /start -> 202 PENDING
    const pendingRes = await worker.fetch(
      new Request(
        `https://relay.catchmusic.app/api/pair/poll?nonce=${encodeURIComponent(nonce)}&secret=${encodeURIComponent(secret)}`,
      ),
      env,
    );
    expect(pendingRes.status).toBe(
      WIRE_CONTRACTS.endpoints.pair_poll.cases.PENDING.status,
    );
    expect(await pendingRes.json()).toEqual(
      WIRE_CONTRACTS.endpoints.pair_poll.cases.PENDING.response,
    );

    // User taps /start pair_<nonce> in Telegram
    const whRes = await worker.fetch(
      new Request("https://relay.catchmusic.app/tg-webhook", {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          "X-Telegram-Bot-Api-Secret-Token": TEST_WEBHOOK_SECRET,
        },
        body: JSON.stringify({
          update_id: 2,
          message: {
            message_id: 20,
            chat: { id: 555001, type: "private" },
            text: `/start pair_${nonce}`,
          },
        }),
      }),
      env,
    );
    expect(whRes.status).toBe(200);
    expect(await whRes.json()).toEqual({ ok: true });

    // First poll picks up device_token
    const pairedRes = await worker.fetch(
      new Request(
        `https://relay.catchmusic.app/api/pair/poll?nonce=${encodeURIComponent(nonce)}&secret=${encodeURIComponent(secret)}`,
      ),
      env,
    );
    expect(pairedRes.status).toBe(WIRE_CONTRACTS.endpoints.pair_poll.cases.PAIRED.status);
    const pairedJson = (await pairedRes.json()) as { status: string; device_token: string };
    expect(pairedJson.status).toBe("PAIRED");
    expect(typeof pairedJson.device_token).toBe("string");
    expect(pairedJson.device_token.length).toBeGreaterThanOrEqual(32);

    // Ephemeral plaintext token cleared and consumed = 1 in SQLite
    const dbPairing = sqlite
      .prepare(
        "SELECT consumed, device_token_plain_ephemeral FROM pairings WHERE nonce_hash = ?",
      )
      .get(nonceHash) as { consumed: number; device_token_plain_ephemeral: string | null };
    expect(dbPairing.consumed).toBe(1);
    expect(dbPairing.device_token_plain_ephemeral).toBeNull();

    // Replay poll -> 410 EXPIRED matching wire_contracts.json
    const replayRes = await worker.fetch(
      new Request(
        `https://relay.catchmusic.app/api/pair/poll?nonce=${encodeURIComponent(nonce)}&secret=${encodeURIComponent(secret)}`,
      ),
      env,
    );
    expect(replayRes.status).toBe(WIRE_CONTRACTS.endpoints.pair_poll.cases.EXPIRED.status);
    expect(await replayRes.json()).toEqual(
      WIRE_CONTRACTS.endpoints.pair_poll.cases.EXPIRED.response,
    );
  });

  it("TC-P2-29: /tg-webhook checks X-Telegram-Bot-Api-Secret-Token via timingSafeEqual BEFORE JSON.parse", async () => {
    expect(await timingSafeEqual("abc", "abc")).toBe(true);
    expect(await timingSafeEqual("abc", "abd")).toBe(false);
    expect(await timingSafeEqual("short", "much-longer-secret")).toBe(false);
    expect(isValidSha256Hex(TEST_TRACK_KEY)).toBe(true);
    expect(isValidSha256Hex("NOT_HEX")).toBe(false);
    expect(isValidSha256Hex(TEST_TRACK_KEY.toUpperCase())).toBe(false);

    // Malformed JSON body with invalid secret MUST return 401 INVALID_WEBHOOK_SECRET (not 400 INVALID_JSON)
    const badRes = await worker.fetch(
      new Request("https://relay.catchmusic.app/tg-webhook", {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          "X-Telegram-Bot-Api-Secret-Token": "wrong-secret",
        },
        body: "{malformed-json",
      }),
      env,
    );
    expect(badRes.status).toBe(401);
    expect(await badRes.json()).toEqual({ error_code: "INVALID_WEBHOOK_SECRET" });

    // Missing secret header -> 401
    const missingRes = await worker.fetch(
      new Request("https://relay.catchmusic.app/tg-webhook", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ update_id: 99 }),
      }),
      env,
    );
    expect(missingRes.status).toBe(401);
    expect(await missingRes.json()).toEqual({ error_code: "INVALID_WEBHOOK_SECRET" });
  });

  it("TC-P2-30: Bot UX (/start, /status, /help, /unlink) and /unlink revokes Bearer token to 401", async () => {
    const chatId = 777888;

    // Bare /start
    const bareStartRes = await worker.fetch(
      new Request("https://relay.catchmusic.app/tg-webhook", {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          "X-Telegram-Bot-Api-Secret-Token": TEST_WEBHOOK_SECRET,
        },
        body: JSON.stringify({
          update_id: 10,
          message: { message_id: 1, chat: { id: chatId, type: "private" }, text: "/start" },
        }),
      }),
      env,
    );
    expect(bareStartRes.status).toBe(200);
    expect(await bareStartRes.json()).toEqual({ ok: true });
    expect(String(tgCalls.at(-1)?.jsonBody?.text)).toContain("Connect Telegram Bot");

    // Pair device and insert a track_cache row
    const { deviceToken } = await pairDevice(chatId);
    sqlite
      .prepare(
        "INSERT INTO track_cache (track_key, file_id, title, performer, duration_sec, file_size_bytes, created_at, hit_count) VALUES (?, ?, ?, ?, ?, ?, ?, 0)",
      )
      .run(TEST_TRACK_KEY, "file_cached_1", "Midnight City", "M83", 244, 4096, 1765929600);

    // /status reports 1 linked device and 1 cached track
    const statusRes = await worker.fetch(
      new Request("https://relay.catchmusic.app/tg-webhook", {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          "X-Telegram-Bot-Api-Secret-Token": TEST_WEBHOOK_SECRET,
        },
        body: JSON.stringify({
          update_id: 11,
          message: { message_id: 2, chat: { id: chatId, type: "private" }, text: "/status" },
        }),
      }),
      env,
    );
    expect(statusRes.status).toBe(200);
    expect(await statusRes.json()).toEqual({ ok: true });
    const statusText = String(tgCalls.at(-1)?.jsonBody?.text);
    expect(statusText).toContain("1 linked device");
    expect(statusText).toContain("Cached tracks: 1");

    // /help
    const helpRes = await worker.fetch(
      new Request("https://relay.catchmusic.app/tg-webhook", {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          "X-Telegram-Bot-Api-Secret-Token": TEST_WEBHOOK_SECRET,
        },
        body: JSON.stringify({
          update_id: 12,
          message: { message_id: 3, chat: { id: chatId, type: "private" }, text: "/help" },
        }),
      }),
      env,
    );
    expect(helpRes.status).toBe(200);
    expect(String(tgCalls.at(-1)?.jsonBody?.text)).toContain("/unlink");

    // /unlink removes device rows for chat_id
    const unlinkRes = await worker.fetch(
      new Request("https://relay.catchmusic.app/tg-webhook", {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          "X-Telegram-Bot-Api-Secret-Token": TEST_WEBHOOK_SECRET,
        },
        body: JSON.stringify({
          update_id: 13,
          message: { message_id: 4, chat: { id: chatId, type: "private" }, text: "/unlink" },
        }),
      }),
      env,
    );
    expect(unlinkRes.status).toBe(200);
    expect(await unlinkRes.json()).toEqual({ ok: true });

    // Previously valid Bearer token is now immediately revoked -> 401 UNAUTHORIZED
    const postUnlinkRes = await worker.fetch(
      new Request("https://relay.catchmusic.app/api/deliver-check", {
        method: "POST",
        headers: {
          Authorization: `Bearer ${deviceToken}`,
          "Content-Type": "application/json",
        },
        body: JSON.stringify({
          track_key: TEST_TRACK_KEY,
          idempotency_key: "revoked-check-1",
        }),
      }),
      env,
    );
    expect(postUnlinkRes.status).toBe(
      WIRE_CONTRACTS.endpoints.deliver_check.cases.UNAUTHORIZED.status,
    );
    expect(await postUnlinkRes.json()).toEqual(
      WIRE_CONTRACTS.endpoints.deliver_check.cases.UNAUTHORIZED.response,
    );
  });

  it("TC-P2-31: deliver-check MISS -> zero-buffer streaming deliver-upload (no arrayBuffer/blob/formData) -> deliver-check HIT with upload_document", async () => {
    const chatId = 123123;
    const { deviceToken } = await pairDevice(chatId);
    tgCalls.length = 0;

    // 1. deliver-check MISS
    const missRes = await worker.fetch(
      new Request("https://relay.catchmusic.app/api/deliver-check", {
        method: "POST",
        headers: {
          Authorization: `Bearer ${deviceToken}`,
          "Content-Type": "application/json",
        },
        body: JSON.stringify({
          track_key: TEST_TRACK_KEY,
          idempotency_key: "idem-upload-1",
          title: "Midnight City",
          performer: "M83",
          duration_sec: 244,
        }),
      }),
      env,
    );
    expect(missRes.status).toBe(WIRE_CONTRACTS.endpoints.deliver_check.cases.MISS.status);
    expect(await missRes.json()).toEqual(
      WIRE_CONTRACTS.endpoints.deliver_check.cases.MISS.response,
    );
    expect(tgCalls.length).toBe(0);

    // 2. deliver-upload with ReadableStream passthrough and buffering spies
    const multipartPayload =
      "------CatchBoundary\r\n" +
      'Content-Disposition: form-data; name="audio"; filename="track.m4a"\r\n' +
      "Content-Type: audio/mp4\r\n\r\n" +
      "FAKE_M4A_BINARY_STREAM_BYTES\r\n" +
      "------CatchBoundary\r\n" +
      'Content-Disposition: form-data; name="thumb"; filename="thumb.jpg"\r\n' +
      "Content-Type: image/jpeg\r\n\r\n" +
      "FAKE_JPEG_BYTES\r\n" +
      "------CatchBoundary--\r\n";
    const payloadBytes = new TextEncoder().encode(multipartPayload);

    const stream = new ReadableStream<Uint8Array>({
      start(controller) {
        controller.enqueue(payloadBytes);
        controller.close();
      },
    });

    const uploadReq = new Request("https://relay.catchmusic.app/api/deliver-upload", {
      method: "POST",
      headers: {
        Authorization: `Bearer ${deviceToken}`,
        "Content-Type": "multipart/form-data; boundary=----CatchBoundary",
        "Content-Length": String(payloadBytes.byteLength),
        "X-Track-Key": TEST_TRACK_KEY,
        "X-Idempotency-Key": "idem-upload-1",
        "X-Track-Title": encodeURIComponent("Midnight City"),
        "X-Track-Performer": encodeURIComponent("M83"),
        "X-Track-Duration": "244",
        "X-Has-Thumbnail": "true",
      },
      body: stream,
      duplex: "half",
    } as RequestInit);

    const arrayBufferSpy = vi.spyOn(uploadReq, "arrayBuffer");
    const blobSpy = vi.spyOn(uploadReq, "blob");
    const formDataSpy = vi.spyOn(uploadReq, "formData");

    const uploadRes = await worker.fetch(uploadReq, env);
    expect(uploadRes.status).toBe(
      WIRE_CONTRACTS.endpoints.deliver_upload.cases.DELIVERED.status,
    );
    const uploadJson = (await uploadRes.json()) as Record<string, unknown>;
    expect(uploadJson).toMatchObject({
      status: "DELIVERED",
      cache_hit: false,
      deduped: false,
      file_id: "CQACAgIAAxkBAAIBZ2aBcDeFgHiJkLmNoPqRsTuVwXyZ",
    });
    expect(typeof uploadJson.message_id).toBe("number");

    // Zero-buffer guarantee: arrayBuffer, blob, formData MUST NEVER be called
    expect(arrayBufferSpy).not.toHaveBeenCalled();
    expect(blobSpy).not.toHaveBeenCalled();
    expect(formDataSpy).not.toHaveBeenCalled();

    // Verify Bot API 10.5 calls: sendChatAction("upload_document") + streamed sendAudio
    expect(tgCalls.length).toBe(2);
    expect(tgCalls[0]?.method).toBe("sendChatAction");
    expect(tgCalls[0]?.jsonBody).toEqual({
      chat_id: chatId,
      action: "upload_document",
    });

    const uploadCall = tgCalls[1];
    expect(uploadCall?.method).toBe("sendAudio");
    expect(uploadCall?.headers["content-type"]).toBe(
      "multipart/form-data; boundary=----CatchBoundary",
    );
    expect(uploadCall?.headers["content-length"]).toBe(String(payloadBytes.byteLength));
    expect(uploadCall?.searchParams).toEqual({
      chat_id: String(chatId),
      title: "Midnight City",
      performer: "M83",
      duration: "244",
      thumbnail: "attach://thumb",
    });
    expect(new TextDecoder().decode(uploadCall?.rawBodyBytes)).toBe(multipartPayload);

    // 3. Subsequent deliver-check with new idempotency key hits track_cache!
    tgCalls.length = 0;
    const hitRes = await worker.fetch(
      new Request("https://relay.catchmusic.app/api/deliver-check", {
        method: "POST",
        headers: {
          Authorization: `Bearer ${deviceToken}`,
          "Content-Type": "application/json",
        },
        body: JSON.stringify({
          track_key: TEST_TRACK_KEY,
          idempotency_key: "idem-hit-2",
          title: "Midnight City",
          performer: "M83",
          duration_sec: 244,
        }),
      }),
      env,
    );
    expect(hitRes.status).toBe(WIRE_CONTRACTS.endpoints.deliver_check.cases.HIT.status);
    const hitJson = (await hitRes.json()) as Record<string, unknown>;
    expect(hitJson).toMatchObject({
      status: "DELIVERED",
      cache_hit: true,
      deduped: false,
      file_id: "CQACAgIAAxkBAAIBZ2aBcDeFgHiJkLmNoPqRsTuVwXyZ",
    });
    expect(tgCalls.length).toBe(2);
    expect(tgCalls[0]?.method).toBe("sendChatAction");
    expect(tgCalls[0]?.jsonBody?.action).toBe("upload_document");
    expect(tgCalls[1]?.method).toBe("sendAudio");
    expect(tgCalls[1]?.jsonBody).toMatchObject({
      chat_id: chatId,
      audio: "CQACAgIAAxkBAAIBZ2aBcDeFgHiJkLmNoPqRsTuVwXyZ",
      title: "Midnight City",
      performer: "M83",
      duration: 244,
    });

    const cacheRow = sqlite
      .prepare("SELECT hit_count FROM track_cache WHERE track_key = ?")
      .get(TEST_TRACK_KEY) as { hit_count: number };
    expect(cacheRow.hit_count).toBe(1);
  });

  it("TC-P2-32: delivery_idempotency deduplicates repeated deliver-check and deliver-upload without calling Telegram", async () => {
    const { deviceToken } = await pairDevice(222333);
    sqlite
      .prepare(
        "INSERT INTO delivery_idempotency (idempotency_key, status, message_id, created_at) VALUES (?, 'DELIVERED', ?, ?)",
      )
      .run("idem-dedup-key", 1001, Math.floor(Date.now() / 1000));
    tgCalls.length = 0;

    // Deduped deliver-check
    const checkDedup = await worker.fetch(
      new Request("https://relay.catchmusic.app/api/deliver-check", {
        method: "POST",
        headers: {
          Authorization: `Bearer ${deviceToken}`,
          "Content-Type": "application/json",
        },
        body: JSON.stringify({
          track_key: TEST_TRACK_KEY,
          idempotency_key: "idem-dedup-key",
        }),
      }),
      env,
    );
    expect(checkDedup.status).toBe(
      WIRE_CONTRACTS.endpoints.deliver_check.cases.DEDUPED.status,
    );
    expect(await checkDedup.json()).toEqual(
      WIRE_CONTRACTS.endpoints.deliver_check.cases.DEDUPED.response,
    );
    expect(tgCalls.length).toBe(0);

    // Deduped deliver-upload (does not read body or call Telegram)
    let streamPulled = false;
    const unreadStream = new ReadableStream<Uint8Array>(
      {
        pull() {
          streamPulled = true;
        },
      },
      { highWaterMark: 0 },
    );
    const uploadDedupReq = new Request("https://relay.catchmusic.app/api/deliver-upload", {
      method: "POST",
      headers: {
        Authorization: `Bearer ${deviceToken}`,
        "Content-Type": "multipart/form-data; boundary=----CatchBoundary",
        "Content-Length": "128",
        "X-Track-Key": TEST_TRACK_KEY,
        "X-Idempotency-Key": "idem-dedup-key",
      },
      body: unreadStream,
      duplex: "half",
    } as RequestInit);
    const uploadDedup = await worker.fetch(uploadDedupReq, env);
    expect(uploadDedup.status).toBe(
      WIRE_CONTRACTS.endpoints.deliver_upload.cases.DEDUPED.status,
    );
    expect(await uploadDedup.json()).toEqual({
      status: "DELIVERED",
      cache_hit: false,
      deduped: true,
      message_id: 1001,
    });
    expect(uploadDedupReq.bodyUsed).toBe(false);
    expect(streamPulled).toBe(false);
    expect(tgCalls.length).toBe(0);
  });

  it("TC-P2-33: deliver-upload rejects Content-Length > 50331648 with 413 PAYLOAD_TOO_LARGE without reading body", async () => {
    const { deviceToken } = await pairDevice(333444);
    tgCalls.length = 0;

    let bodyReadAttempted = false;
    const hugeStream = new ReadableStream<Uint8Array>(
      {
        pull() {
          bodyReadAttempted = true;
        },
      },
      { highWaterMark: 0 },
    );

    const hugeReq = new Request("https://relay.catchmusic.app/api/deliver-upload", {
      method: "POST",
      headers: {
        Authorization: `Bearer ${deviceToken}`,
        "Content-Type": "multipart/form-data; boundary=----CatchBoundary",
        "Content-Length": "50331649",
        "X-Track-Key": TEST_TRACK_KEY,
        "X-Idempotency-Key": "idem-huge-1",
      },
      body: hugeStream,
      duplex: "half",
    } as RequestInit);

    const arrayBufferSpy = vi.spyOn(hugeReq, "arrayBuffer");
    const blobSpy = vi.spyOn(hugeReq, "blob");
    const formDataSpy = vi.spyOn(hugeReq, "formData");

    const res = await worker.fetch(hugeReq, env);

    expect(res.status).toBe(
      WIRE_CONTRACTS.endpoints.deliver_upload.cases.PAYLOAD_TOO_LARGE.status,
    );
    expect(await res.json()).toEqual(
      WIRE_CONTRACTS.endpoints.deliver_upload.cases.PAYLOAD_TOO_LARGE.response,
    );
    expect(hugeReq.bodyUsed).toBe(false);
    expect(bodyReadAttempted).toBe(false);
    expect(arrayBufferSpy).not.toHaveBeenCalled();
    expect(blobSpy).not.toHaveBeenCalled();
    expect(formDataSpy).not.toHaveBeenCalled();
    expect(tgCalls.length).toBe(0);
  });

  it("TC-P2-34: Telegram 403 marks devices.is_blocked=1 and blocks subsequent Bearer calls with 403 BOT_BLOCKED", async () => {
    const { deviceToken } = await pairDevice(444555);
    sqlite
      .prepare(
        "INSERT INTO track_cache (track_key, file_id, title, performer, duration_sec, file_size_bytes, created_at, hit_count) VALUES (?, ?, ?, ?, ?, ?, ?, 0)",
      )
      .run(TEST_TRACK_KEY, "file_403_test", "Midnight City", "M83", 244, 4096, 1765929600);
    tgCalls.length = 0;

    tgHandler = (call) => {
      if (call.method === "sendAudio") {
        return new Response(
          JSON.stringify({
            ok: false,
            error_code: 403,
            description: "Forbidden: bot was blocked by the user",
          }),
          { status: 403, headers: { "Content-Type": "application/json" } },
        );
      }
      return new Response(JSON.stringify({ ok: true, result: true }), { status: 200 });
    };

    const blockedRes = await worker.fetch(
      new Request("https://relay.catchmusic.app/api/deliver-check", {
        method: "POST",
        headers: {
          Authorization: `Bearer ${deviceToken}`,
          "Content-Type": "application/json",
        },
        body: JSON.stringify({
          track_key: TEST_TRACK_KEY,
          idempotency_key: "idem-403-1",
        }),
      }),
      env,
    );
    expect(blockedRes.status).toBe(
      WIRE_CONTRACTS.endpoints.deliver_check.cases.BOT_BLOCKED.status,
    );
    expect(await blockedRes.json()).toEqual(
      WIRE_CONTRACTS.endpoints.deliver_check.cases.BOT_BLOCKED.response,
    );

    const tokenHash = await sha256Hex(deviceToken);
    const devRow = sqlite
      .prepare("SELECT is_blocked FROM devices WHERE token_hash = ?")
      .get(tokenHash) as { is_blocked: number };
    expect(devRow.is_blocked).toBe(1);

    // Subsequent request short-circuits at Bearer auth with 403 BOT_BLOCKED without calling Telegram
    tgCalls.length = 0;
    const secondRes = await worker.fetch(
      new Request("https://relay.catchmusic.app/api/deliver-check", {
        method: "POST",
        headers: {
          Authorization: `Bearer ${deviceToken}`,
          "Content-Type": "application/json",
        },
        body: JSON.stringify({
          track_key: TEST_TRACK_KEY,
          idempotency_key: "idem-403-2",
        }),
      }),
      env,
    );
    expect(secondRes.status).toBe(403);
    expect(await secondRes.json()).toEqual(
      WIRE_CONTRACTS.endpoints.deliver_check.cases.BOT_BLOCKED.response,
    );
    expect(tgCalls.length).toBe(0);

    // Also verify deliver-upload handles Telegram 403 BOT_BLOCKED on a fresh device
    const { deviceToken: uploadToken } = await pairDevice(444556);
    tgCalls.length = 0;
    const upload403Bytes = new TextEncoder().encode("------b\r\naudio\r\n------b--\r\n");
    const upload403Res = await worker.fetch(
      new Request("https://relay.catchmusic.app/api/deliver-upload", {
        method: "POST",
        headers: {
          Authorization: `Bearer ${uploadToken}`,
          "Content-Type": "multipart/form-data; boundary=----b",
          "Content-Length": String(upload403Bytes.byteLength),
          "X-Track-Key": TEST_TRACK_KEY,
          "X-Idempotency-Key": "idem-403-upload",
        },
        body: new ReadableStream<Uint8Array>({
          start(controller) {
            controller.enqueue(upload403Bytes);
            controller.close();
          },
        }),
        duplex: "half",
      } as RequestInit),
      env,
    );
    expect(upload403Res.status).toBe(
      WIRE_CONTRACTS.endpoints.deliver_upload.cases.BOT_BLOCKED.status,
    );
    expect(await upload403Res.json()).toEqual(
      WIRE_CONTRACTS.endpoints.deliver_upload.cases.BOT_BLOCKED.response,
    );
  });

  it("TC-P2-35: Telegram 429 propagates retry_after JSON + Retry-After header on deliver-check and deliver-upload", async () => {
    const { deviceToken } = await pairDevice(555666);
    sqlite
      .prepare(
        "INSERT INTO track_cache (track_key, file_id, title, performer, duration_sec, file_size_bytes, created_at, hit_count) VALUES (?, ?, ?, ?, ?, ?, ?, 0)",
      )
      .run(TEST_TRACK_KEY, "file_429_test", "Midnight City", "M83", 244, 4096, 1765929600);

    // 429 on deliver-check
    tgHandler = (call) => {
      if (call.method === "sendAudio") {
        return new Response(
          JSON.stringify({
            ok: false,
            error_code: 429,
            description: "Too Many Requests: retry after 12",
            parameters: { retry_after: 12 },
          }),
          { status: 429, headers: { "Content-Type": "application/json" } },
        );
      }
      return new Response(JSON.stringify({ ok: true, result: true }), { status: 200 });
    };

    const check429 = await worker.fetch(
      new Request("https://relay.catchmusic.app/api/deliver-check", {
        method: "POST",
        headers: {
          Authorization: `Bearer ${deviceToken}`,
          "Content-Type": "application/json",
        },
        body: JSON.stringify({
          track_key: TEST_TRACK_KEY,
          idempotency_key: "idem-429-check",
        }),
      }),
      env,
    );
    expect(check429.status).toBe(
      WIRE_CONTRACTS.endpoints.deliver_check.cases.RATE_LIMITED.status,
    );
    expect(check429.headers.get("Retry-After")).toBe(
      WIRE_CONTRACTS.endpoints.deliver_check.cases.RATE_LIMITED.response_headers["Retry-After"],
    );
    expect(await check429.json()).toEqual(
      WIRE_CONTRACTS.endpoints.deliver_check.cases.RATE_LIMITED.response,
    );

    // 429 on deliver-upload
    tgHandler = (call) => {
      if (call.method === "sendAudio") {
        return new Response(
          JSON.stringify({
            ok: false,
            error_code: 429,
            description: "Too Many Requests: retry after 15",
            parameters: { retry_after: 15 },
          }),
          { status: 429, headers: { "Content-Type": "application/json" } },
        );
      }
      return new Response(JSON.stringify({ ok: true, result: true }), { status: 200 });
    };

    const bodyBytes = new TextEncoder().encode("------b\r\nhello\r\n------b--\r\n");
    const uploadStream = new ReadableStream<Uint8Array>({
      start(controller) {
        controller.enqueue(bodyBytes);
        controller.close();
      },
    });
    const upload429 = await worker.fetch(
      new Request("https://relay.catchmusic.app/api/deliver-upload", {
        method: "POST",
        headers: {
          Authorization: `Bearer ${deviceToken}`,
          "Content-Type": "multipart/form-data; boundary=----b",
          "Content-Length": String(bodyBytes.byteLength),
          "X-Track-Key": TEST_TRACK_KEY,
          "X-Idempotency-Key": "idem-429-upload",
        },
        body: uploadStream,
        duplex: "half",
      } as RequestInit),
      env,
    );
    expect(upload429.status).toBe(
      WIRE_CONTRACTS.endpoints.deliver_upload.cases.RATE_LIMITED.status,
    );
    expect(upload429.headers.get("Retry-After")).toBe(
      WIRE_CONTRACTS.endpoints.deliver_upload.cases.RATE_LIMITED.response_headers["Retry-After"],
    );
    expect(await upload429.json()).toEqual(
      WIRE_CONTRACTS.endpoints.deliver_upload.cases.RATE_LIMITED.response,
    );
  });
});
