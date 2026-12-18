package io.github.ahmadzmvd.catchapp.telegram

import io.github.ahmadzmvd.catchapp.data.preferences.UserPreferencesRepository
import io.github.ahmadzmvd.catchapp.security.EncryptedSecretStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Implements replay-proof Telegram deep-link pairing against the Cloudflare Worker relay.
 *
 * Security guarantees:
 * - Generates a 24-byte random nonce (32-char base64url) and a 32-byte random poll secret
 *   (43-char base64url).
 * - Sends ONLY SHA-256 hex digests to `POST /api/pair/init`.
 * - Enforces Telegram's deep-link start parameter constraint (`<= 64` chars, `[A-Za-z0-9_-]+`).
 * - Persists the returned `device_token` encrypted at rest via [EncryptedSecretStore].
 */
class TelegramPairingManager(
    private val okHttpClient: OkHttpClient,
    private val secretStore: EncryptedSecretStore,
    private val preferencesRepository: UserPreferencesRepository,
    private val secureRandom: SecureRandom = SecureRandom(),
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
    private val pollIntervalsMs: List<Long> = DEFAULT_POLL_INTERVALS_MS,
    private val allowInsecureLocalhostForTest: Boolean = false
) {

    suspend fun startPairing(
        relayBaseUrl: String,
        botUsername: String
    ): PairingSession {
        val normalizedBaseUrl = UserPreferencesRepository.normalizeRelayBaseUrl(
            rawUrl = relayBaseUrl,
            allowInsecureLocalhostForTest = allowInsecureLocalhostForTest
        )
        require(normalizedBaseUrl.isNotEmpty()) { "Relay base URL is required" }

        val cleanBotUsername = UserPreferencesRepository.normalizeBotUsername(botUsername)
        require(cleanBotUsername.isNotEmpty()) { "Telegram bot username is required" }

        val nonceBytes = ByteArray(NONCE_BYTE_LENGTH)
        val pollSecretBytes = ByteArray(POLL_SECRET_BYTE_LENGTH)
        secureRandom.nextBytes(nonceBytes)
        secureRandom.nextBytes(pollSecretBytes)

        val nonce = encodeBase64UrlNoPadding(nonceBytes)
        val pollSecret = encodeBase64UrlNoPadding(pollSecretBytes)
        val nonceHash = sha256Hex(nonce)
        val pollSecretHash = sha256Hex(pollSecret)

        val startPayload = "pair_$nonce"
        require(startPayload.length <= MAX_TELEGRAM_START_PAYLOAD_LENGTH) {
            "Telegram start payload exceeds 64 chars: ${startPayload.length}"
        }
        require(START_PAYLOAD_REGEX.matches(startPayload)) {
            "Telegram start payload contains disallowed characters"
        }

        val payloadJson = JSONObject().apply {
            put("nonce_hash", nonceHash)
            put("poll_secret_hash", pollSecretHash)
        }.toString()

        val request = Request.Builder()
            .url("$normalizedBaseUrl/api/pair/init")
            .post(payloadJson.toRequestBody(JSON_MEDIA_TYPE))
            .header("Accept", "application/json")
            .build()

        val initResponse = executeCancellable(request) { statusCode, bodyText ->
            val parsed = parseJsonOrNull(bodyText)
            if (statusCode !in 200..299) {
                val errCode = parsed?.optString("error_code").orEmpty().ifBlank { "HTTP_$statusCode" }
                val errMsg = parsed?.optString("message").orEmpty().ifBlank { "Pair init failed ($statusCode)" }
                throw IOException("$errCode: $errMsg")
            }
            val ok = parsed?.optBoolean("ok", true) ?: true
            if (!ok) {
                throw IOException("Pair init returned ok=false")
            }
            PairInitResponse(
                ok = true,
                expiresInSec = parsed?.optInt("expires_in_sec", DEFAULT_PAIR_TTL_SEC) ?: DEFAULT_PAIR_TTL_SEC
            )
        }

        val expiresAtEpochSec = (clockMillis() / 1_000L) + initResponse.expiresInSec.toLong()
        val deepLinkUrl = "https://t.me/$cleanBotUsername?start=$startPayload"

        return PairingSession(
            nonce = nonce,
            pollSecret = pollSecret,
            nonceHash = nonceHash,
            pollSecretHash = pollSecretHash,
            deepLinkUrl = deepLinkUrl,
            expiresAtEpochSec = expiresAtEpochSec
        )
    }

    suspend fun pollForToken(
        relayBaseUrl: String,
        session: PairingSession,
        maxWaitMs: Long = DEFAULT_MAX_WAIT_MS
    ): PairingOutcome {
        val normalizedBaseUrl = UserPreferencesRepository.normalizeRelayBaseUrl(
            rawUrl = relayBaseUrl,
            allowInsecureLocalhostForTest = allowInsecureLocalhostForTest
        )
        require(normalizedBaseUrl.isNotEmpty()) { "Relay base URL is required" }

        val pollUrl = normalizedBaseUrl.toHttpUrl().newBuilder()
            .addPathSegments("api/pair/poll")
            .addQueryParameter("nonce", session.nonce)
            .addQueryParameter("secret", session.pollSecret)
            .build()

        val intervals = pollIntervalsMs.ifEmpty { DEFAULT_POLL_INTERVALS_MS }
        val startMs = clockMillis()
        var attempt = 0
        var lastTransientFailure: PairingOutcome.Failed? = null

        while (true) {
            coroutineContext.ensureActive()

            val request = Request.Builder()
                .url(pollUrl)
                .get()
                .header("Accept", "application/json")
                .build()

            val outcome: PairingOutcome = try {
                executeCancellable(request) { statusCode, bodyText ->
                    val parsed = parseJsonOrNull(bodyText)
                    when (statusCode) {
                        200 -> {
                            val status = parsed?.optString("status").orEmpty()
                            val token = parsed?.optString("device_token").orEmpty().trim()
                            if (status == "PAIRED" && token.isNotEmpty()) {
                                PairingOutcome.Paired(token)
                            } else {
                                PairingOutcome.Failed(
                                    errorCode = "INVALID_RESPONSE",
                                    message = "Relay returned 200 without a valid device_token",
                                    httpStatus = 200
                                )
                            }
                        }

                        202 -> PairingOutcome.Pending

                        410 -> PairingOutcome.Expired

                        401, 403, 404 -> {
                            val errorCode = parsed?.optString("error_code").orEmpty()
                                .ifBlank { "HTTP_$statusCode" }
                            val message = parsed?.optString("message").orEmpty()
                                .ifBlank { "Pairing poll rejected ($statusCode)" }
                            PairingOutcome.Failed(
                                errorCode = errorCode,
                                message = message,
                                httpStatus = statusCode
                            )
                        }

                        else -> {
                            val errorCode = parsed?.optString("error_code").orEmpty()
                                .ifBlank { "HTTP_$statusCode" }
                            val message = parsed?.optString("message").orEmpty()
                                .ifBlank { "Relay error during poll ($statusCode)" }
                            PairingOutcome.Failed(
                                errorCode = errorCode,
                                message = message,
                                httpStatus = statusCode
                            )
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                lastTransientFailure = PairingOutcome.Failed(
                    errorCode = "NETWORK_ERROR",
                    message = e.message ?: "Network error while polling relay",
                    httpStatus = null
                )
                PairingOutcome.Pending
            }

            when (outcome) {
                is PairingOutcome.Paired -> {
                    secretStore.saveDeviceToken(outcome.deviceToken)
                    preferencesRepository.setTelegramPaired(true)
                    return outcome
                }

                is PairingOutcome.Expired -> return PairingOutcome.Expired

                is PairingOutcome.Failed -> {
                    val status = outcome.httpStatus
                    val isRetryableServerError = status != null && status >= 500
                    if (!isRetryableServerError) {
                        return outcome
                    }
                    lastTransientFailure = outcome
                }

                is PairingOutcome.Pending -> Unit
            }

            val elapsedMs = (clockMillis() - startMs).coerceAtLeast(0L)
            val remainingMs = maxWaitMs - elapsedMs
            if (remainingMs <= 0L) {
                return lastTransientFailure ?: PairingOutcome.Pending
            }

            val plannedDelayMs = intervals[attempt.coerceAtMost(intervals.lastIndex)].coerceAtLeast(1L)
            attempt += 1
            delay(minOf(plannedDelayMs, remainingMs))
        }
    }

    suspend fun checkHealth(relayBaseUrl: String): RelayHealthResponse {
        val normalizedBaseUrl = UserPreferencesRepository.normalizeRelayBaseUrl(
            rawUrl = relayBaseUrl,
            allowInsecureLocalhostForTest = allowInsecureLocalhostForTest
        )
        require(normalizedBaseUrl.isNotEmpty()) { "Relay base URL is required" }

        val request = Request.Builder()
            .url("$normalizedBaseUrl/health")
            .get()
            .header("Accept", "application/json")
            .build()

        return executeCancellable(request) { statusCode, bodyText ->
            val parsed = parseJsonOrNull(bodyText)
            if (statusCode !in 200..299 || parsed == null) {
                throw IOException("Relay health check failed ($statusCode)")
            }
            RelayHealthResponse(
                ok = parsed.optBoolean("ok", false),
                service = parsed.optString("service", ""),
                d1 = parsed.optString("d1", ""),
                version = parsed.optString("version", "")
            )
        }
    }

    private suspend fun <T> executeCancellable(
        request: Request,
        parser: (statusCode: Int, bodyText: String) -> T
    ): T = withContext(Dispatchers.IO) {
        suspendCancellableCoroutine { continuation ->
            val call = okHttpClient.newCall(request)
            continuation.invokeOnCancellation {
                call.cancel()
            }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(e)
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        val code = response.code
                        val bodyText = response.use { it.body?.string().orEmpty() }
                        val result = parser(code, bodyText)
                        if (continuation.isActive) {
                            continuation.resume(result)
                        }
                    } catch (t: Throwable) {
                        if (continuation.isActive) {
                            continuation.resumeWithException(t)
                        }
                    }
                }
            })
        }
    }

    private fun parseJsonOrNull(raw: String): JSONObject? {
        if (raw.isBlank()) return null
        return try {
            JSONObject(raw)
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        const val NONCE_BYTE_LENGTH = 24
        const val POLL_SECRET_BYTE_LENGTH = 32
        const val MAX_TELEGRAM_START_PAYLOAD_LENGTH = 64
        const val DEFAULT_PAIR_TTL_SEC = 300
        const val DEFAULT_MAX_WAIT_MS = 90_000L
        val DEFAULT_POLL_INTERVALS_MS: List<Long> = listOf(1_500L, 2_500L, 3_000L)

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val START_PAYLOAD_REGEX = Regex("^[A-Za-z0-9_-]+$")

        fun encodeBase64UrlNoPadding(bytes: ByteArray): String {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }

        fun sha256Hex(value: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(value.toByteArray(Charsets.UTF_8))
            val sb = StringBuilder(digest.size * 2)
            for (byte in digest) {
                val v = byte.toInt() and 0xFF
                sb.append(HEX_CHARS[v ushr 4])
                sb.append(HEX_CHARS[v and 0x0F])
            }
            return sb.toString()
        }

        private val HEX_CHARS = charArrayOf(
            '0', '1', '2', '3', '4', '5', '6', '7',
            '8', '9', 'a', 'b', 'c', 'd', 'e', 'f'
        )
    }
}
