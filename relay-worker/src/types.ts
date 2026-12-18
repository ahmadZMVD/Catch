export interface Env {
  DB: D1Database;
  BOT_TOKEN: string;
  WEBHOOK_SECRET: string;
  BOT_USERNAME: string;
  MAX_UPLOAD_BYTES?: string;
  PAIR_INIT_TTL_SEC?: string;
  PAIR_PICKUP_TTL_SEC?: string;
  TELEGRAM_API_BASE?: string;
}

export const SERVICE_NAME = "catch-telegram-relay" as const;
export const SERVICE_VERSION = "2.0.0" as const;
export const DEFAULT_MAX_UPLOAD_BYTES = 50_331_648;
export const DEFAULT_PAIR_INIT_TTL_SEC = 300;
export const DEFAULT_PAIR_PICKUP_TTL_SEC = 60;
export const DEFAULT_TELEGRAM_API_BASE = "https://api.telegram.org";

export interface HealthOkResponse {
  ok: true;
  service: typeof SERVICE_NAME;
  d1: "ok";
  version: typeof SERVICE_VERSION;
}

export interface HealthErrorResponse {
  ok: false;
  service: typeof SERVICE_NAME;
  d1: "error";
  version: typeof SERVICE_VERSION;
  error_code: "D1_UNAVAILABLE";
}

export interface ErrorResponse {
  status?: string;
  error_code: string;
  message?: string;
  retry_after?: number;
  max_upload_bytes?: number;
}

export interface PairInitRequest {
  nonce_hash: string;
  poll_secret_hash: string;
}

export interface PairInitResponse {
  ok: true;
  expires_in_sec: number;
}

export interface PairPollPendingResponse {
  status: "PENDING";
}

export interface PairPollPairedResponse {
  status: "PAIRED";
  device_token: string;
}

export type PairPollResponse = PairPollPendingResponse | PairPollPairedResponse;

export interface DeliverCheckRequest {
  track_key: string;
  idempotency_key: string;
  title?: string;
  performer?: string;
  duration_sec?: number;
  caption?: string;
}

export interface DeliverCheckHitResponse {
  status: "DELIVERED";
  cache_hit: true;
  deduped: false;
  file_id?: string;
  message_id?: number;
}

export interface DeliverDedupedResponse {
  status: "DELIVERED";
  cache_hit: false;
  deduped: true;
  message_id?: number;
}

export interface DeliverCheckMissResponse {
  status: "MISS";
}

export type DeliverCheckResponse =
  | DeliverCheckHitResponse
  | DeliverDedupedResponse
  | DeliverCheckMissResponse;

export interface DeliverUploadSuccessResponse {
  status: "DELIVERED";
  cache_hit: false;
  deduped: false;
  file_id: string;
  message_id?: number;
}

export type DeliverUploadResponse =
  | DeliverUploadSuccessResponse
  | DeliverDedupedResponse;

export interface PairingRow {
  nonce_hash: string;
  poll_secret_hash: string;
  chat_id: number | null;
  device_token_plain_ephemeral: string | null;
  expires_at: number;
  consumed: number;
}

export interface DeviceRow {
  token_hash: string;
  chat_id: number;
  is_blocked: number;
  created_at: number;
  last_seen_at: number;
}

export interface TrackCacheRow {
  track_key: string;
  file_id: string;
  title: string;
  performer: string;
  duration_sec: number | null;
  file_size_bytes: number | null;
  created_at: number;
  hit_count: number;
}

export interface DeliveryIdempotencyRow {
  idempotency_key: string;
  status: string;
  message_id: number | null;
  created_at: number;
}

export interface TelegramChat {
  id: number;
  type: string;
  username?: string;
  first_name?: string;
}

export interface TelegramUser {
  id: number;
  is_bot: boolean;
  first_name?: string;
  username?: string;
}

export interface TelegramAudio {
  file_id: string;
  file_unique_id?: string;
  duration?: number;
  performer?: string;
  title?: string;
  file_size?: number;
}

export interface TelegramMessage {
  message_id: number;
  chat: TelegramChat;
  from?: TelegramUser;
  date?: number;
  text?: string;
  audio?: TelegramAudio;
  document?: {
    file_id: string;
    file_size?: number;
  };
}

export interface TelegramUpdate {
  update_id: number;
  message?: TelegramMessage;
}

export interface TelegramApiErrorParameters {
  retry_after?: number;
  migrate_to_chat_id?: number;
}

export interface TelegramApiResponse<T> {
  ok: boolean;
  result?: T;
  error_code?: number;
  description?: string;
  parameters?: TelegramApiErrorParameters;
}

export interface TelegramCallResult<T> {
  ok: boolean;
  httpStatus: number;
  result?: T;
  blocked: boolean;
  rateLimited: boolean;
  retryAfter?: number;
  description?: string;
}
