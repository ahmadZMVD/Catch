package io.github.ahmadzmvd.catchapp.telegram

import io.github.ahmadzmvd.catchapp.data.preferences.UserPreferencesRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.net.URLEncoder

/**
 * HTTP client communicating with the Catch Cloudflare Worker relay (`POST /api/deliver-check`,
 * streaming multipart `POST /api/deliver-upload`) and optional direct Own-Bot Telegram Bot API
 * mode (`sendChatAction("upload_document")` + multipart `sendAudio`).
 */
class TelegramRelayClient(
    private val okHttpClient: OkHttpClient,
    private val telegramApiBaseUrl: String = DEFAULT_TELEGRAM_API_BASE_URL,
    private val allowInsecureLocalhostForTest: Boolean = false
) {

    suspend fun deliverCheck(
        relayBaseUrl: String,
        deviceToken: String,
        requestPayload: DeliverCheckRequest
    ): RelayDeliveryResponse = withContext(Dispatchers.IO) {
        val normalizedBase = try {
            UserPreferencesRepository.normalizeRelayBaseUrl(relayBaseUrl, allowInsecureLocalhostForTest)
        } catch (e: IllegalArgumentException) {
            return@withContext RelayDeliveryResponse.Failed(
                errorCode = "INVALID_RELAY_URL",
                message = e.message ?: "Invalid relay URL",
                retryable = false
            )
        }
        if (normalizedBase.isEmpty() || deviceToken.isBlank()) {
            return@withContext RelayDeliveryResponse.Unauthorized("Relay URL or device token missing")
        }

        val json = JSONObject().apply {
            put("track_key", requestPayload.trackKey)
            put("idempotency_key", requestPayload.idempotencyKey)
            put("title", requestPayload.title)
            put("performer", requestPayload.performer)
            if (requestPayload.durationSec != null && requestPayload.durationSec > 0) {
                put("duration_sec", requestPayload.durationSec)
            }
        }.toString()

        val request = Request.Builder()
            .url("$normalizedBase/api/deliver-check")
            .post(json.toRequestBody(JSON_MEDIA_TYPE))
            .header("Authorization", "Bearer ${deviceToken.trim()}")
            .header("Accept", "application/json")
            .build()

        executeRelayRequest(request)
    }

    suspend fun deliverUpload(
        relayBaseUrl: String,
        deviceToken: String,
        trackKey: String,
        idempotencyKey: String,
        audioFile: File,
        mimeType: String,
        metadata: ResolvedTrackMetadata,
        thumbnailJpeg: ByteArray?,
        onProgress: ((Int) -> Unit)? = null
    ): RelayDeliveryResponse = withContext(Dispatchers.IO) {
        val normalizedBase = try {
            UserPreferencesRepository.normalizeRelayBaseUrl(relayBaseUrl, allowInsecureLocalhostForTest)
        } catch (e: IllegalArgumentException) {
            return@withContext RelayDeliveryResponse.Failed(
                errorCode = "INVALID_RELAY_URL",
                message = e.message ?: "Invalid relay URL",
                retryable = false
            )
        }
        if (normalizedBase.isEmpty() || deviceToken.isBlank()) {
            return@withContext RelayDeliveryResponse.Unauthorized("Relay URL or device token missing")
        }
        if (!audioFile.exists() || audioFile.length() <= 0L) {
            return@withContext RelayDeliveryResponse.Failed(
                errorCode = "MISSING_AUDIO_FILE",
                message = "Prepared audio file is missing or empty",
                retryable = false
            )
        }

        val hasThumb = thumbnailJpeg != null && thumbnailJpeg.isNotEmpty()
        val audioFileName = resolveAudioFileName(metadata, mimeType)
        val audioMediaType = mimeType.ifBlank { "audio/mp4" }.toMediaType()

        val multipartBuilder = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart(
                "audio",
                audioFileName,
                StreamingFileRequestBody(audioFile, audioMediaType, onProgress)
            )
        if (hasThumb) {
            multipartBuilder.addFormDataPart(
                "thumb",
                "thumb.jpg",
                thumbnailJpeg!!.toRequestBody(JPEG_MEDIA_TYPE)
            )
        }

        val requestBuilder = Request.Builder()
            .url("$normalizedBase/api/deliver-upload")
            .post(multipartBuilder.build())
            .header("Authorization", "Bearer ${deviceToken.trim()}")
            .header("Accept", "application/json")
            .header("X-Track-Key", trackKey)
            .header("X-Idempotency-Key", idempotencyKey)
            .header("X-Track-Title", encodeHeaderValue(metadata.title))
            .header("X-Track-Performer", encodeHeaderValue(metadata.artist))
            .header("X-Has-Thumbnail", hasThumb.toString())

        if (metadata.durationSec != null && metadata.durationSec > 0) {
            requestBuilder.header("X-Track-Duration", metadata.durationSec.toString())
        }

        executeRelayRequest(requestBuilder.build())
    }

    /**
     * Optional power-user direct Bot API 10.5 delivery using the user's own `@BotFather` token
     * and chat ID. Always emits `sendChatAction(action = "upload_document")` followed by
     * multipart `sendAudio` with `attach://thumb`.
     */
    suspend fun deliverDirectlyViaOwnBot(
        botToken: String,
        chatId: String,
        audioFile: File,
        mimeType: String,
        metadata: ResolvedTrackMetadata,
        thumbnailJpeg: ByteArray?,
        onProgress: ((Int) -> Unit)? = null
    ): RelayDeliveryResponse = withContext(Dispatchers.IO) {
        val cleanToken = botToken.trim()
        val cleanChatId = chatId.trim()
        if (cleanToken.isEmpty() || cleanChatId.isEmpty()) {
            return@withContext RelayDeliveryResponse.Unauthorized("Custom bot token or chat ID missing")
        }

        val normalizedApiBase = try {
            UserPreferencesRepository.normalizeRelayBaseUrl(telegramApiBaseUrl, allowInsecureLocalhostForTest)
        } catch (e: IllegalArgumentException) {
            return@withContext RelayDeliveryResponse.Failed(
                errorCode = "INVALID_API_URL",
                message = e.message ?: "Invalid Telegram API URL",
                retryable = false
            )
        }

        // Best-effort chat action using spec-verified Bot API 10.5 action enum
        val chatActionJson = JSONObject().apply {
            put("chat_id", cleanChatId)
            put("action", CHAT_ACTION_UPLOAD_DOCUMENT)
        }.toString()
        val actionRequest = Request.Builder()
            .url("$normalizedApiBase/bot$cleanToken/sendChatAction")
            .post(chatActionJson.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        try {
            okHttpClient.newCall(actionRequest).execute().close()
        } catch (_: IOException) {
            // Non-fatal: proceed to sendAudio
        }

        val hasThumb = thumbnailJpeg != null && thumbnailJpeg.isNotEmpty()
        val audioFileName = resolveAudioFileName(metadata, mimeType)
        val audioMediaType = mimeType.ifBlank { "audio/mp4" }.toMediaType()

        val multipart = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("chat_id", cleanChatId)
            .addFormDataPart("title", metadata.title)
            .addFormDataPart("performer", metadata.artist)
            .apply {
                if (metadata.durationSec != null && metadata.durationSec > 0) {
                    addFormDataPart("duration", metadata.durationSec.toString())
                }
                addFormDataPart(
                    "audio",
                    audioFileName,
                    StreamingFileRequestBody(audioFile, audioMediaType, onProgress)
                )
                if (hasThumb) {
                    addFormDataPart("thumbnail", "attach://thumb")
                    addFormDataPart(
                        "thumb",
                        "thumb.jpg",
                        thumbnailJpeg!!.toRequestBody(JPEG_MEDIA_TYPE)
                    )
                }
            }
            .build()

        val sendRequest = Request.Builder()
            .url("$normalizedApiBase/bot$cleanToken/sendAudio")
            .post(multipart)
            .header("Accept", "application/json")
            .build()

        return@withContext try {
            okHttpClient.newCall(sendRequest).execute().use { resp ->
                val code = resp.code
                val bodyStr = resp.body?.string().orEmpty()
                val json = parseJsonOrNull(bodyStr)
                when (code) {
                    in 200..299 -> {
                        val ok = json?.optBoolean("ok", false) == true
                        if (ok) {
                            val resultObj = json?.optJSONObject("result")
                            val messageId = resultObj?.optLong("message_id", -1L)?.takeIf { it > 0L }
                            val fileId = resultObj?.optJSONObject("audio")?.optString("file_id")
                                ?.takeIf { it.isNotBlank() }
                            RelayDeliveryResponse.Delivered(
                                cacheHit = false,
                                deduped = false,
                                messageId = messageId,
                                fileId = fileId
                            )
                        } else {
                            RelayDeliveryResponse.Failed(
                                errorCode = "TELEGRAM_API_ERROR",
                                message = json?.optString("description").orEmpty().ifBlank { "Telegram rejected sendAudio" },
                                httpStatus = code,
                                retryable = false
                            )
                        }
                    }

                    401 -> RelayDeliveryResponse.Unauthorized(
                        json?.optString("description").orEmpty().ifBlank { "Invalid BotFather token" }
                    )

                    403 -> RelayDeliveryResponse.BotBlocked(
                        json?.optString("description").orEmpty().ifBlank { "Bot was blocked by the user" }
                    )

                    413 -> RelayDeliveryResponse.PayloadTooLarge(
                        message = json?.optString("description").orEmpty().ifBlank { "Track exceeds Telegram 50 MB Bot API limit" }
                    )

                    429 -> {
                        val retryAfter = json?.optJSONObject("parameters")?.optLong("retry_after", -1L)
                            ?.takeIf { it > 0L }
                            ?: resp.header("Retry-After")?.trim()?.toLongOrNull()
                            ?: 10L
                        RelayDeliveryResponse.RateLimited(
                            retryAfterSec = retryAfter,
                            message = json?.optString("description").orEmpty().ifBlank { "Too Many Requests" }
                        )
                    }

                    else -> RelayDeliveryResponse.Failed(
                        errorCode = "HTTP_$code",
                        message = json?.optString("description").orEmpty().ifBlank { "Telegram HTTP $code" },
                        httpStatus = code,
                        retryable = code >= 500
                    )
                }
            }
        } catch (e: IOException) {
            RelayDeliveryResponse.Failed(
                errorCode = "NETWORK_ERROR",
                message = e.message ?: "Network error contacting Telegram Bot API",
                retryable = true
            )
        }
    }

    private fun executeRelayRequest(request: Request): RelayDeliveryResponse {
        return try {
            okHttpClient.newCall(request).execute().use { resp ->
                val code = resp.code
                val bodyStr = resp.body?.string().orEmpty()
                val json = parseJsonOrNull(bodyStr)
                when (code) {
                    200, 201 -> {
                        val status = json?.optString("status").orEmpty()
                        when (status) {
                            "DELIVERED" -> RelayDeliveryResponse.Delivered(
                                cacheHit = json?.optBoolean("cache_hit", false) == true,
                                deduped = json?.optBoolean("deduped", false) == true,
                                messageId = json?.optLong("message_id", -1L)?.takeIf { it > 0L },
                                fileId = json?.optString("file_id").orEmpty().takeIf { it.isNotBlank() }
                            )

                            "MISS" -> RelayDeliveryResponse.CacheMiss

                            else -> RelayDeliveryResponse.Failed(
                                errorCode = "INVALID_RELAY_RESPONSE",
                                message = "Unexpected relay status: $status",
                                httpStatus = code,
                                retryable = false
                            )
                        }
                    }

                    401 -> RelayDeliveryResponse.Unauthorized(
                        json?.optString("message").orEmpty().ifBlank { "Missing or invalid device token" }
                    )

                    403 -> RelayDeliveryResponse.BotBlocked(
                        json?.optString("message").orEmpty().ifBlank { "Bot was blocked by the user" }
                    )

                    413 -> RelayDeliveryResponse.PayloadTooLarge(
                        maxUploadBytes = json?.optLong("max_upload_bytes", 50_331_648L) ?: 50_331_648L,
                        message = json?.optString("message").orEmpty().ifBlank { "Track exceeds Telegram 50 MB Bot API limit" }
                    )

                    429 -> {
                        val retryAfter = json?.optLong("retry_after", -1L)?.takeIf { it > 0L }
                            ?: resp.header("Retry-After")?.trim()?.toLongOrNull()
                            ?: 10L
                        RelayDeliveryResponse.RateLimited(
                            retryAfterSec = retryAfter,
                            message = json?.optString("message").orEmpty().ifBlank { "Too Many Requests" }
                        )
                    }

                    else -> {
                        val errCode = json?.optString("error_code").orEmpty().ifBlank { "HTTP_$code" }
                        val errMsg = json?.optString("message").orEmpty().ifBlank { "Relay returned HTTP $code" }
                        RelayDeliveryResponse.Failed(
                            errorCode = errCode,
                            message = errMsg,
                            httpStatus = code,
                            retryable = code >= 500
                        )
                    }
                }
            }
        } catch (e: IOException) {
            RelayDeliveryResponse.Failed(
                errorCode = "NETWORK_ERROR",
                message = e.message ?: "Network error contacting relay",
                retryable = true
            )
        }
    }

    private fun resolveAudioFileName(metadata: ResolvedTrackMetadata, mimeType: String): String {
        val ext = if (mimeType.lowercase().contains("mpeg")) "mp3" else "m4a"
        val base = "${metadata.artist} - ${metadata.title}"
            .replace(SAFE_FILENAME_REGEX, "_")
            .trim('_')
            .take(64)
            .ifEmpty { "catch_track" }
        return "$base.$ext"
    }

    private fun parseJsonOrNull(raw: String): JSONObject? {
        if (raw.isBlank()) return null
        return try {
            JSONObject(raw)
        } catch (_: Exception) {
            null
        }
    }

    private class StreamingFileRequestBody(
        private val file: File,
        private val mediaType: MediaType,
        private val onProgress: ((Int) -> Unit)?
    ) : RequestBody() {
        override fun contentType(): MediaType = mediaType
        override fun contentLength(): Long = file.length()

        override fun writeTo(sink: BufferedSink) {
            val total = file.length().coerceAtLeast(1L)
            val buffer = ByteArray(16 * 1024)
            var written = 0L
            var lastPct = -1
            FileInputStream(file).use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    sink.write(buffer, 0, read)
                    written += read.toLong()
                    if (onProgress != null) {
                        val pct = ((written * 100L) / total).toInt().coerceIn(0, 100)
                        if (pct != lastPct) {
                            lastPct = pct
                            onProgress.invoke(pct)
                        }
                    }
                }
            }
        }
    }

    companion object {
        const val DEFAULT_TELEGRAM_API_BASE_URL = "https://api.telegram.org"
        const val CHAT_ACTION_UPLOAD_DOCUMENT = "upload_document"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val JPEG_MEDIA_TYPE = "image/jpeg".toMediaType()
        private val SAFE_FILENAME_REGEX = Regex("[^A-Za-z0-9._ -]+")

        fun encodeHeaderValue(raw: String): String {
            return URLEncoder.encode(raw.trim(), "UTF-8").replace("+", "%20")
        }
    }
}
