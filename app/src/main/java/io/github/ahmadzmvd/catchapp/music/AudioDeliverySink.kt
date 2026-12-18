package io.github.ahmadzmvd.catchapp.music

import io.github.ahmadzmvd.catchapp.telegram.ResolvedTrackMetadata
import java.io.File

/**
 * Progress and terminal lifecycle stages emitted by [AudioAcquisitionEngine].
 */
sealed class AcquisitionStage {
    data object Idle : AcquisitionStage()
    data object CheckingCache : AcquisitionStage()
    data object SearchingMetadata : AcquisitionStage()
    data object MatchingCandidate : AcquisitionStage()
    data class Downloading(val progressPct: Int? = null) : AcquisitionStage()
    data object Remuxing : AcquisitionStage()
    data class Uploading(val progressPct: Int? = null) : AcquisitionStage()
    data object Completed : AcquisitionStage()
    data class Failed(
        val reason: String,
        val retryable: Boolean,
        val authRequired: Boolean = false,
        val noMatch: Boolean = false
    ) : AcquisitionStage()
}

/**
 * Normalized outcome returned by an [AudioDeliverySink] implementation.
 */
sealed class SinkResult {
    data class Delivered(
        val cacheHit: Boolean,
        val deduped: Boolean = false,
        val messageId: Long? = null,
        val fileId: String? = null
    ) : SinkResult()

    data object CacheMiss : SinkResult()

    data class AuthRequired(
        val reason: String
    ) : SinkResult()

    data class RateLimited(
        val retryAfterSec: Long,
        val reason: String
    ) : SinkResult()

    data class PayloadTooLarge(
        val maxUploadBytes: Long,
        val reason: String
    ) : SinkResult()

    data class Failed(
        val reason: String,
        val retryable: Boolean
    ) : SinkResult()
}

/**
 * Shared delivery sink abstraction decoupled from the media acquisition pipeline.
 * Phase 2 provides [TelegramRelaySink]; Phase 3 can plug in a local MediaStore sink
 * without modifying [AudioAcquisitionEngine].
 */
interface AudioDeliverySink {
    suspend fun tryCacheFastPath(
        trackKey: String,
        idempotencyKey: String,
        title: String,
        performer: String,
        durationSec: Int?
    ): SinkResult

    suspend fun deliverAudioFile(
        trackKey: String,
        idempotencyKey: String,
        audioFile: File,
        mimeType: String,
        metadata: ResolvedTrackMetadata,
        thumbnailJpeg: ByteArray?,
        onProgress: ((Int) -> Unit)? = null
    ): SinkResult
}
