package io.github.ahmadzmvd.catchapp.music

import io.github.ahmadzmvd.catchapp.data.preferences.UserPreferencesRepository
import io.github.ahmadzmvd.catchapp.security.EncryptedSecretStore
import io.github.ahmadzmvd.catchapp.telegram.DeliverCheckRequest
import io.github.ahmadzmvd.catchapp.telegram.RelayDeliveryResponse
import io.github.ahmadzmvd.catchapp.telegram.ResolvedTrackMetadata
import io.github.ahmadzmvd.catchapp.telegram.TelegramRelayClient
import kotlinx.coroutines.flow.first
import java.io.File

/**
 * Phase 2 [AudioDeliverySink] backed by [TelegramRelayClient] (Cloudflare Worker relay mode
 * or optional power-user Own-Bot direct mode).
 */
class TelegramRelaySink(
    private val relayClient: TelegramRelayClient,
    private val preferencesRepository: UserPreferencesRepository,
    private val secretStore: EncryptedSecretStore
) : AudioDeliverySink {

    override suspend fun tryCacheFastPath(
        trackKey: String,
        idempotencyKey: String,
        title: String,
        performer: String,
        durationSec: Int?
    ): SinkResult {
        val prefs = preferencesRepository.preferencesFlow.first()
        if (prefs.telegramUseOwnBot) {
            val token = secretStore.getCustomBotToken()
            if (token.isNullOrBlank() || prefs.telegramCustomChatId.isBlank()) {
                return SinkResult.AuthRequired("Configure your BotFather token and chat ID in Settings")
            }
            // Own-Bot direct mode bypasses the shared D1 cache
            return SinkResult.CacheMiss
        }

        val deviceToken = secretStore.getDeviceToken()
        if (prefs.telegramRelayBaseUrl.isBlank() || deviceToken.isNullOrBlank()) {
            return SinkResult.AuthRequired("Pair with the Telegram bot in Settings before delivering")
        }

        val response = relayClient.deliverCheck(
            relayBaseUrl = prefs.telegramRelayBaseUrl,
            deviceToken = deviceToken,
            requestPayload = DeliverCheckRequest(
                trackKey = trackKey,
                idempotencyKey = idempotencyKey,
                title = title,
                performer = performer,
                durationSec = durationSec
            )
        )
        return mapRelayResponse(response)
    }

    override suspend fun deliverAudioFile(
        trackKey: String,
        idempotencyKey: String,
        audioFile: File,
        mimeType: String,
        metadata: ResolvedTrackMetadata,
        thumbnailJpeg: ByteArray?,
        onProgress: ((Int) -> Unit)?
    ): SinkResult {
        val prefs = preferencesRepository.preferencesFlow.first()
        val response = if (prefs.telegramUseOwnBot) {
            val customToken = secretStore.getCustomBotToken()
            if (customToken.isNullOrBlank() || prefs.telegramCustomChatId.isBlank()) {
                return SinkResult.AuthRequired("Configure your BotFather token and chat ID in Settings")
            }
            relayClient.deliverDirectlyViaOwnBot(
                botToken = customToken,
                chatId = prefs.telegramCustomChatId,
                audioFile = audioFile,
                mimeType = mimeType,
                metadata = metadata,
                thumbnailJpeg = thumbnailJpeg,
                onProgress = onProgress
            )
        } else {
            val deviceToken = secretStore.getDeviceToken()
            if (prefs.telegramRelayBaseUrl.isBlank() || deviceToken.isNullOrBlank()) {
                return SinkResult.AuthRequired("Pair with the Telegram bot in Settings before delivering")
            }
            relayClient.deliverUpload(
                relayBaseUrl = prefs.telegramRelayBaseUrl,
                deviceToken = deviceToken,
                trackKey = trackKey,
                idempotencyKey = idempotencyKey,
                audioFile = audioFile,
                mimeType = mimeType,
                metadata = metadata,
                thumbnailJpeg = thumbnailJpeg,
                onProgress = onProgress
            )
        }
        return mapRelayResponse(response)
    }

    private fun mapRelayResponse(response: RelayDeliveryResponse): SinkResult {
        return when (response) {
            is RelayDeliveryResponse.Delivered -> SinkResult.Delivered(
                cacheHit = response.cacheHit,
                deduped = response.deduped,
                messageId = response.messageId,
                fileId = response.fileId
            )

            is RelayDeliveryResponse.CacheMiss -> SinkResult.CacheMiss

            is RelayDeliveryResponse.Unauthorized -> SinkResult.AuthRequired(response.message)

            is RelayDeliveryResponse.BotBlocked -> SinkResult.AuthRequired(response.message)

            is RelayDeliveryResponse.RateLimited -> SinkResult.RateLimited(
                retryAfterSec = response.retryAfterSec,
                reason = response.message
            )

            is RelayDeliveryResponse.PayloadTooLarge -> SinkResult.PayloadTooLarge(
                maxUploadBytes = response.maxUploadBytes,
                reason = response.message
            )

            is RelayDeliveryResponse.Failed -> SinkResult.Failed(
                reason = response.message,
                retryable = response.retryable
            )
        }
    }
}
