package com.example.music

import com.example.telegram.ResolvedTrackMetadata
import java.io.File

data class AcquisitionRequest(
    val songId: Long,
    val fullRawTitle: String,
    val songTitle: String,
    val artistName: String,
    val idempotencyKey: String,
    val expectedDurationSec: Int? = null
)

sealed class AcquisitionOutcome {
    data class Delivered(
        val cacheHit: Boolean,
        val deduped: Boolean,
        val messageId: Long? = null,
        val fileId: String? = null
    ) : AcquisitionOutcome()

    data class NoMatch(val reason: String) : AcquisitionOutcome()

    data class AuthRequired(val reason: String) : AcquisitionOutcome()

    data class RateLimited(val retryAfterSec: Long, val reason: String) : AcquisitionOutcome()

    data class Failed(val reason: String, val retryable: Boolean) : AcquisitionOutcome()
}

/**
 * Shared media acquisition and delivery orchestrator decoupled via [AudioDeliverySink].
 *
 * Lifecycle:
 * `CheckingCache -> SearchingMetadata -> MatchingCandidate -> Downloading -> Remuxing -> Uploading -> Completed/Failed`
 *
 * Guarantees cleanup of temporary files under `cacheDir/catch_audio_tmp/` in a `finally` block.
 */
class AudioAcquisitionEngine(
    private val metadataResolver: MetadataResolver,
    private val streamExtractor: AudioStreamExtractor,
    private val audioRemuxer: AudioRemuxer,
    private val thumbnailProcessor: ThumbnailProcessor,
    private val sink: AudioDeliverySink,
    private val cacheDir: File,
    private val maxAudioBytes: Long = AudioStreamExtractor.MAX_TELEGRAM_AUDIO_BYTES
) {

    suspend fun acquireAndDeliver(
        request: AcquisitionRequest,
        onStageChanged: suspend (AcquisitionStage) -> Unit = {}
    ): AcquisitionOutcome {
        val queryTitle = request.songTitle.ifBlank { request.fullRawTitle }.trim()
        val queryArtist = request.artistName.trim()
        val queryVariants = TrackMatcher.extractVariantTags(request.fullRawTitle)
            .ifEmpty { TrackMatcher.extractVariantTags(queryTitle) }
        val initialTrackKey = TrackMatcher.buildCanonicalTrackKey(
            artist = queryArtist,
            title = queryTitle,
            variantTags = queryVariants
        )

        // Stage 1: Fast-path cache check before downloading any audio bytes
        onStageChanged(AcquisitionStage.CheckingCache)
        when (
            val cacheCheck = sink.tryCacheFastPath(
                trackKey = initialTrackKey,
                idempotencyKey = request.idempotencyKey,
                title = queryTitle,
                performer = queryArtist,
                durationSec = request.expectedDurationSec
            )
        ) {
            is SinkResult.Delivered -> {
                onStageChanged(AcquisitionStage.Completed)
                return AcquisitionOutcome.Delivered(
                    cacheHit = cacheCheck.cacheHit,
                    deduped = cacheCheck.deduped,
                    messageId = cacheCheck.messageId,
                    fileId = cacheCheck.fileId
                )
            }

            is SinkResult.AuthRequired -> {
                onStageChanged(
                    AcquisitionStage.Failed(
                        reason = cacheCheck.reason,
                        retryable = false,
                        authRequired = true
                    )
                )
                return AcquisitionOutcome.AuthRequired(cacheCheck.reason)
            }

            is SinkResult.RateLimited -> {
                onStageChanged(
                    AcquisitionStage.Failed(
                        reason = cacheCheck.reason,
                        retryable = true
                    )
                )
                return AcquisitionOutcome.RateLimited(cacheCheck.retryAfterSec, cacheCheck.reason)
            }

            is SinkResult.Failed -> {
                onStageChanged(
                    AcquisitionStage.Failed(
                        reason = cacheCheck.reason,
                        retryable = cacheCheck.retryable
                    )
                )
                return AcquisitionOutcome.Failed(cacheCheck.reason, cacheCheck.retryable)
            }

            is SinkResult.PayloadTooLarge -> {
                onStageChanged(
                    AcquisitionStage.Failed(
                        reason = cacheCheck.reason,
                        retryable = false
                    )
                )
                return AcquisitionOutcome.Failed(cacheCheck.reason, retryable = false)
            }

            is SinkResult.CacheMiss -> Unit
        }

        // Stage 2: Parallel metadata cascade (iTunes + Deezer -> YT Music WEB_REMIX)
        onStageChanged(AcquisitionStage.SearchingMetadata)
        val candidates = metadataResolver.resolveCandidates(
            songTitle = queryTitle,
            artistName = queryArtist,
            rawTitle = request.fullRawTitle
        )
        if (candidates.isEmpty()) {
            val reason = "No metadata candidates found for \"$queryTitle\""
            onStageChanged(AcquisitionStage.Failed(reason = reason, retryable = false, noMatch = true))
            return AcquisitionOutcome.NoMatch(reason)
        }

        // Stage 3: Strict anti-remix TrackMatcher (>= 0.95)
        onStageChanged(AcquisitionStage.MatchingCandidate)
        val queryInput = TrackInput(
            rawText = request.fullRawTitle.ifBlank { "$queryArtist - $queryTitle" },
            title = queryTitle,
            artist = queryArtist.ifEmpty { null },
            durationSec = request.expectedDurationSec
        )

        val indexedCandidates = candidates.mapIndexed { idx, meta ->
            val key = "cand_$idx"
            key to meta
        }
        val candidateInputs = indexedCandidates.map { (key, meta) ->
            TrackInput(
                rawText = if (meta.artist.isNotBlank()) "${meta.artist} - ${meta.title}" else meta.title,
                title = meta.title,
                artist = meta.artist.ifBlank { null },
                durationSec = meta.durationSec,
                candidateId = key
            )
        }

        val decision = TrackMatcher.selectBestCandidate(
            query = queryInput,
            candidates = candidateInputs,
            threshold = TrackMatcher.TARGET_THRESHOLD
        )
        if (!decision.matched || decision.selectedCandidate == null) {
            val scoreStr = decision.bestDetail?.score?.toString() ?: "0.0"
            val reason = "No studio-accurate track match found (best score $scoreStr < ${TrackMatcher.TARGET_THRESHOLD})"
            onStageChanged(AcquisitionStage.Failed(reason = reason, retryable = false, noMatch = true))
            return AcquisitionOutcome.NoMatch(reason)
        }

        val matchedMeta = indexedCandidates
            .first { it.first == decision.selectedCandidate.candidateId }
            .second
            .copy(matchScore = decision.bestDetail?.score)

        val canonicalTrackKey = TrackMatcher.buildCanonicalTrackKey(
            artist = matchedMeta.artist.ifBlank { queryArtist },
            title = matchedMeta.title.ifBlank { queryTitle },
            variantTags = queryVariants
        )

        // Optional second fast-path check if canonical metadata normalized to a different cache key
        if (canonicalTrackKey != initialTrackKey) {
            when (
                val secondCheck = sink.tryCacheFastPath(
                    trackKey = canonicalTrackKey,
                    idempotencyKey = request.idempotencyKey,
                    title = matchedMeta.title,
                    performer = matchedMeta.artist,
                    durationSec = matchedMeta.durationSec
                )
            ) {
                is SinkResult.Delivered -> {
                    onStageChanged(AcquisitionStage.Completed)
                    return AcquisitionOutcome.Delivered(
                        cacheHit = secondCheck.cacheHit,
                        deduped = secondCheck.deduped,
                        messageId = secondCheck.messageId,
                        fileId = secondCheck.fileId
                    )
                }

                is SinkResult.AuthRequired -> {
                    onStageChanged(
                        AcquisitionStage.Failed(
                            reason = secondCheck.reason,
                            retryable = false,
                            authRequired = true
                        )
                    )
                    return AcquisitionOutcome.AuthRequired(secondCheck.reason)
                }

                is SinkResult.RateLimited -> {
                    onStageChanged(AcquisitionStage.Failed(secondCheck.reason, retryable = true))
                    return AcquisitionOutcome.RateLimited(secondCheck.retryAfterSec, secondCheck.reason)
                }

                else -> Unit
            }
        }

        // Stages 4..6 inside guaranteed temp workspace cleanup
        val tmpRoot = File(cacheDir, TEMP_SUBDIR_NAME)
        val jobDir = File(tmpRoot, "job_${request.songId}_${System.nanoTime()}")
        jobDir.mkdirs()

        try {
            // Stage 4: Stream download (< 48 MiB pre-download + live byte guard)
            onStageChanged(AcquisitionStage.Downloading(0))
            val videoId = if (matchedMeta.source == MetadataResolver.SOURCE_YT_MUSIC) {
                matchedMeta.candidateId
            } else {
                candidates.firstOrNull { it.source == MetadataResolver.SOURCE_YT_MUSIC }?.candidateId
            }

            val fallbackStreams = buildList {
                if (!matchedMeta.previewUrl.isNullOrBlank()) {
                    val mime = if (matchedMeta.previewUrl.contains(".mp3", ignoreCase = true)) {
                        "audio/mpeg"
                    } else {
                        "audio/mp4"
                    }
                    add(
                        AudioStreamCandidate(
                            url = matchedMeta.previewUrl,
                            mimeType = mime,
                            itag = 0,
                            bitrateBps = 128_000,
                            contentLengthBytes = null,
                            sourceProfile = matchedMeta.source
                        )
                    )
                }
            }

            val searchQuery = "${matchedMeta.artist} ${matchedMeta.title}".trim()
            val downloadResult = streamExtractor.downloadBestStream(
                videoId = videoId,
                query = searchQuery,
                title = matchedMeta.title,
                artist = matchedMeta.artist,
                fallbackDirectStreams = fallbackStreams,
                outputDir = jobDir,
                onProgress = null
            )

            val downloaded = when (downloadResult) {
                is StreamDownloadResult.Success -> downloadResult
                is StreamDownloadResult.PayloadTooLarge -> {
                    onStageChanged(AcquisitionStage.Failed(downloadResult.reason, retryable = false))
                    return AcquisitionOutcome.Failed(downloadResult.reason, retryable = false)
                }
                is StreamDownloadResult.Failed -> {
                    onStageChanged(
                        AcquisitionStage.Failed(
                            reason = downloadResult.reason,
                            retryable = downloadResult.retryable
                        )
                    )
                    return AcquisitionOutcome.Failed(downloadResult.reason, downloadResult.retryable)
                }
            }

            // Stage 5: Container remuxing + post-remux < 48 MiB guard + thumbnail prep
            onStageChanged(AcquisitionStage.Remuxing)
            val remuxResult = audioRemuxer.prepareTelegramAudio(
                inputFile = downloaded.file,
                declaredMimeType = downloaded.mimeType,
                outputDir = jobDir
            )
            val prepared = when (remuxResult) {
                is RemuxResult.Success -> remuxResult
                is RemuxResult.Failed -> {
                    onStageChanged(AcquisitionStage.Failed(remuxResult.reason, retryable = remuxResult.retryable))
                    return AcquisitionOutcome.Failed(remuxResult.reason, remuxResult.retryable)
                }
            }

            if (prepared.outputFile.length() > maxAudioBytes) {
                val reason = AudioStreamExtractor.OVERSIZED_TRACK_ERROR
                onStageChanged(AcquisitionStage.Failed(reason, retryable = false))
                return AcquisitionOutcome.Failed(reason, retryable = false)
            }

            val thumbnailJpeg = thumbnailProcessor.fetchAndProcessThumbnail(matchedMeta.artworkUrl)

            // Stage 6: Streaming upload to delivery sink
            onStageChanged(AcquisitionStage.Uploading(0))
            return when (
                val uploadResult = sink.deliverAudioFile(
                    trackKey = canonicalTrackKey,
                    idempotencyKey = request.idempotencyKey,
                    audioFile = prepared.outputFile,
                    mimeType = prepared.mimeType,
                    metadata = matchedMeta,
                    thumbnailJpeg = thumbnailJpeg,
                    onProgress = null
                )
            ) {
                is SinkResult.Delivered -> {
                    onStageChanged(AcquisitionStage.Completed)
                    AcquisitionOutcome.Delivered(
                        cacheHit = uploadResult.cacheHit,
                        deduped = uploadResult.deduped,
                        messageId = uploadResult.messageId,
                        fileId = uploadResult.fileId
                    )
                }

                is SinkResult.AuthRequired -> {
                    onStageChanged(
                        AcquisitionStage.Failed(
                            reason = uploadResult.reason,
                            retryable = false,
                            authRequired = true
                        )
                    )
                    AcquisitionOutcome.AuthRequired(uploadResult.reason)
                }

                is SinkResult.RateLimited -> {
                    onStageChanged(AcquisitionStage.Failed(uploadResult.reason, retryable = true))
                    AcquisitionOutcome.RateLimited(uploadResult.retryAfterSec, uploadResult.reason)
                }

                is SinkResult.PayloadTooLarge -> {
                    onStageChanged(AcquisitionStage.Failed(uploadResult.reason, retryable = false))
                    AcquisitionOutcome.Failed(uploadResult.reason, retryable = false)
                }

                is SinkResult.Failed -> {
                    onStageChanged(AcquisitionStage.Failed(uploadResult.reason, retryable = uploadResult.retryable))
                    AcquisitionOutcome.Failed(uploadResult.reason, uploadResult.retryable)
                }

                is SinkResult.CacheMiss -> {
                    val reason = "Unexpected CacheMiss returned from deliverAudioFile"
                    onStageChanged(AcquisitionStage.Failed(reason, retryable = true))
                    AcquisitionOutcome.Failed(reason, retryable = true)
                }
            }
        } finally {
            jobDir.deleteRecursively()
        }
    }

    companion object {
        const val TEMP_SUBDIR_NAME = "catch_audio_tmp"
    }
}
