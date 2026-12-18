import {
  DEFAULT_TELEGRAM_API_BASE,
  type TelegramApiResponse,
  type TelegramCallResult,
  type TelegramMessage,
} from "./types";

export type SupportedChatAction = "upload_document" | "typing" | "upload_voice";

export interface SendAudioByFileIdParams {
  fileId: string;
  title?: string;
  performer?: string;
  duration?: number;
  caption?: string;
}

export interface StreamUploadAudioParams {
  body: ReadableStream<Uint8Array>;
  contentType: string;
  contentLength?: string | null;
  title?: string;
  performer?: string;
  duration?: number;
  hasThumbnail?: boolean;
  caption?: string;
}

function resolveApiBase(apiBase?: string): string {
  const trimmed = (apiBase ?? DEFAULT_TELEGRAM_API_BASE).trim();
  if (!trimmed) {
    return DEFAULT_TELEGRAM_API_BASE;
  }
  return trimmed.replace(/\/+$/, "");
}

function buildBotMethodUrl(
  token: string,
  method: string,
  apiBase?: string,
  query?: URLSearchParams,
): string {
  const base = `${resolveApiBase(apiBase)}/bot${token.trim()}/${method}`;
  if (!query) {
    return base;
  }
  const qs = query.toString();
  return qs ? `${base}?${qs}` : base;
}

async function parseTelegramResponse<T>(
  response: Response,
): Promise<TelegramCallResult<T>> {
  let payload: TelegramApiResponse<T> | null = null;
  try {
    payload = (await response.json()) as TelegramApiResponse<T>;
  } catch {
    payload = null;
  }

  const effectiveStatus = payload?.error_code ?? response.status;

  if (response.ok && payload?.ok === true) {
    return {
      ok: true,
      httpStatus: response.status,
      result: payload.result,
      blocked: false,
      rateLimited: false,
    };
  }

  if (response.status === 403 || effectiveStatus === 403) {
    return {
      ok: false,
      httpStatus: 403,
      blocked: true,
      rateLimited: false,
      description: payload?.description ?? "Forbidden: bot was blocked by the user",
    };
  }

  if (response.status === 429 || effectiveStatus === 429) {
    const headerRetry = response.headers.get("Retry-After");
    const parsedHeaderRetry = headerRetry ? Number.parseInt(headerRetry, 10) : Number.NaN;
    const retryAfter =
      typeof payload?.parameters?.retry_after === "number" &&
      Number.isFinite(payload.parameters.retry_after) &&
      payload.parameters.retry_after > 0
        ? Math.ceil(payload.parameters.retry_after)
        : Number.isFinite(parsedHeaderRetry) && parsedHeaderRetry > 0
          ? parsedHeaderRetry
          : 5;

    return {
      ok: false,
      httpStatus: 429,
      blocked: false,
      rateLimited: true,
      retryAfter,
      description: payload?.description ?? "Too Many Requests",
    };
  }

  return {
    ok: false,
    httpStatus: response.status,
    blocked: false,
    rateLimited: false,
    description: payload?.description ?? `Telegram Bot API HTTP ${response.status}`,
  };
}

export async function sendMessage(
  token: string,
  chatId: number,
  text: string,
  apiBase?: string,
  parseMode?: "HTML" | "MarkdownV2",
): Promise<TelegramCallResult<TelegramMessage>> {
  const url = buildBotMethodUrl(token, "sendMessage", apiBase);
  const body: Record<string, unknown> = {
    chat_id: chatId,
    text,
  };
  if (parseMode) {
    body.parse_mode = parseMode;
  }

  const response = await fetch(url, {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
    },
    body: JSON.stringify(body),
  });
  return parseTelegramResponse<TelegramMessage>(response);
}

/**
 * Telegram Bot API 10.5 sendChatAction helper.
 * Always use "upload_document" for audio transfers per Bot API 10.5 spec.
 */
export async function sendChatAction(
  token: string,
  chatId: number,
  action: SupportedChatAction = "upload_document",
  apiBase?: string,
): Promise<TelegramCallResult<boolean>> {
  const url = buildBotMethodUrl(token, "sendChatAction", apiBase);
  const response = await fetch(url, {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
    },
    body: JSON.stringify({
      chat_id: chatId,
      action,
    }),
  });
  return parseTelegramResponse<boolean>(response);
}

export async function sendAudioByFileId(
  token: string,
  chatId: number,
  params: SendAudioByFileIdParams,
  apiBase?: string,
): Promise<TelegramCallResult<TelegramMessage>> {
  const url = buildBotMethodUrl(token, "sendAudio", apiBase);
  const payload: Record<string, unknown> = {
    chat_id: chatId,
    audio: params.fileId,
  };
  if (params.title) {
    payload.title = params.title;
  }
  if (params.performer) {
    payload.performer = params.performer;
  }
  if (typeof params.duration === "number" && Number.isFinite(params.duration) && params.duration >= 0) {
    payload.duration = Math.trunc(params.duration);
  }
  if (params.caption) {
    payload.caption = params.caption;
  }

  const response = await fetch(url, {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
    },
    body: JSON.stringify(payload),
  });
  return parseTelegramResponse<TelegramMessage>(response);
}

/**
 * Streams request.body untouched into Telegram Bot API sendAudio without buffering.
 * Preserves Content-Type and Content-Length headers and passes metadata via query string.
 */
export async function streamUploadAudio(
  token: string,
  chatId: number,
  params: StreamUploadAudioParams,
  apiBase?: string,
): Promise<TelegramCallResult<TelegramMessage>> {
  const query = new URLSearchParams();
  query.set("chat_id", String(chatId));
  if (params.title) {
    query.set("title", params.title);
  }
  if (params.performer) {
    query.set("performer", params.performer);
  }
  if (typeof params.duration === "number" && Number.isFinite(params.duration) && params.duration >= 0) {
    query.set("duration", String(Math.trunc(params.duration)));
  }
  if (params.hasThumbnail) {
    query.set("thumbnail", "attach://thumb");
  }
  if (params.caption) {
    query.set("caption", params.caption);
  }

  const url = buildBotMethodUrl(token, "sendAudio", apiBase, query);
  const headers = new Headers();
  headers.set("Content-Type", params.contentType);
  if (params.contentLength) {
    headers.set("Content-Length", params.contentLength);
  }

  const init: RequestInit & { duplex?: "half" } = {
    method: "POST",
    headers,
    body: params.body,
    duplex: "half",
  };

  const response = await fetch(url, init);
  return parseTelegramResponse<TelegramMessage>(response);
}
