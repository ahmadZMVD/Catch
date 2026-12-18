package io.github.ahmadzmvd.catchapp.telegram

/**
 * Represents an active, replay-proof Telegram pairing session created on-device.
 * Sensitive fields (nonce, pollSecret, deepLinkUrl) are redacted in toString().
 */
data class PairingSession(
    val nonce: String,
    val pollSecret: String,
    val nonceHash: String,
    val pollSecretHash: String,
    val deepLinkUrl: String,
    val expiresAtEpochSec: Long
) {
    override fun toString(): String {
        val prefix = nonceHash.take(8)
        return "PairingSession(nonceHash=$prefix..., expiresAtEpochSec=$expiresAtEpochSec, redacted=true)"
    }
}

/**
 * Result of polling GET /api/pair/poll during Telegram deep-link pairing.
 */
sealed class PairingOutcome {
    data object Pending : PairingOutcome()

    data class Paired(val deviceToken: String) : PairingOutcome() {
        override fun toString(): String = "Paired(deviceToken=<redacted>)"
    }

    data object Expired : PairingOutcome()

    data class Failed(
        val errorCode: String,
        val message: String,
        val httpStatus: Int? = null
    ) : PairingOutcome()
}

/**
 * Canonical track metadata resolved from iTunes, Deezer, or YouTube Music.
 */
data class ResolvedTrackMetadata(
    val title: String,
    val artist: String,
    val durationSec: Int? = null,
    val artworkUrl: String? = null,
    val isrc: String? = null,
    val source: String,
    val previewUrl: String? = null,
    val candidateId: String? = null,
    val matchScore: Double? = null
)

/**
 * Normalized response returned by POST /api/deliver-check and POST /api/deliver-upload.
 */
sealed class RelayDeliveryResponse {
    data class Delivered(
        val cacheHit: Boolean,
        val deduped: Boolean,
        val messageId: Long? = null,
        val fileId: String? = null
    ) : RelayDeliveryResponse()

    data object CacheMiss : RelayDeliveryResponse()

    data class Unauthorized(
        val message: String = "Missing or invalid device token"
    ) : RelayDeliveryResponse()

    data class BotBlocked(
        val message: String = "Bot was blocked by the user"
    ) : RelayDeliveryResponse()

    data class RateLimited(
        val retryAfterSec: Long,
        val message: String = "Too Many Requests"
    ) : RelayDeliveryResponse()

    data class PayloadTooLarge(
        val maxUploadBytes: Long = 50_331_648L,
        val message: String = "Upload exceeds MAX_UPLOAD_BYTES limit"
    ) : RelayDeliveryResponse()

    data class Failed(
        val errorCode: String,
        val message: String,
        val httpStatus: Int? = null,
        val retryable: Boolean = true
    ) : RelayDeliveryResponse()
}

data class RelayHealthResponse(
    val ok: Boolean,
    val service: String,
    val d1: String,
    val version: String
)

data class PairInitResponse(
    val ok: Boolean,
    val expiresInSec: Int
)

data class DeliverCheckRequest(
    val trackKey: String,
    val idempotencyKey: String,
    val title: String,
    val performer: String,
    val durationSec: Int? = null
)
