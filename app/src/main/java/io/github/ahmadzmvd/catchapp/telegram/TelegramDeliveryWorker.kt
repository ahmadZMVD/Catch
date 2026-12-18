package io.github.ahmadzmvd.catchapp.telegram

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import io.github.ahmadzmvd.catchapp.CatchApplication
import io.github.ahmadzmvd.catchapp.data.local.AppDatabase
import io.github.ahmadzmvd.catchapp.data.local.CapturedSongEntity
import io.github.ahmadzmvd.catchapp.data.preferences.UserPreferencesRepository
import io.github.ahmadzmvd.catchapp.data.preferences.catchSongDataStore
import io.github.ahmadzmvd.catchapp.data.repository.SongRepository
import io.github.ahmadzmvd.catchapp.music.AcquisitionOutcome
import io.github.ahmadzmvd.catchapp.music.AcquisitionRequest
import io.github.ahmadzmvd.catchapp.music.AcquisitionStage
import io.github.ahmadzmvd.catchapp.music.AudioAcquisitionEngine
import io.github.ahmadzmvd.catchapp.music.AudioRemuxer
import io.github.ahmadzmvd.catchapp.music.AudioStreamExtractor
import io.github.ahmadzmvd.catchapp.music.InnerTubeClient
import io.github.ahmadzmvd.catchapp.music.MetadataResolver
import io.github.ahmadzmvd.catchapp.music.TelegramRelaySink
import io.github.ahmadzmvd.catchapp.music.ThumbnailProcessor
import io.github.ahmadzmvd.catchapp.security.EncryptedSecretStore
import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient
import java.io.IOException

/**
 * WorkManager 2.12.0 worker executing the Room v2 Telegram delivery state machine:
 * `QUEUED -> RESOLVING -> UPLOADING -> DELIVERED | NO_MATCH | AUTH_REQUIRED | FAILED_RETRYABLE`.
 */
class TelegramDeliveryWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    interface DeliveryDependencies {
        val songRepository: SongRepository
        val preferencesRepository: UserPreferencesRepository
        val acquisitionEngine: AudioAcquisitionEngine
        val clockMillis: () -> Long
    }

    override suspend fun doWork(): Result {
        val songId = inputData.getLong(KEY_SONG_ID, -1L)
        if (songId <= 0L) {
            return Result.failure(workDataOf(KEY_ERROR to "Invalid song_id"))
        }

        val deps = testDependenciesOverride ?: buildProductionDependencies()
        val song = deps.songRepository.getSongById(songId)
            ?: return Result.failure(workDataOf(KEY_ERROR to "Song not found"))

        deps.songRepository.updateTelegramDeliveryState(
            id = songId,
            state = CapturedSongEntity.TELEGRAM_STATE_RESOLVING,
            deliveredAtEpochMillis = null,
            errorReason = null
        )
        setProgress(workDataOf(KEY_PROGRESS_STAGE to STAGE_RESOLVING, KEY_PROGRESS_PCT to 10))

        val idempotencyKey = buildIdempotencyKey(songId)
        val request = AcquisitionRequest(
            songId = song.id,
            fullRawTitle = song.fullRawTitle,
            songTitle = song.songTitle,
            artistName = song.artistName,
            idempotencyKey = idempotencyKey
        )

        var markedUploading = false
        val outcome = try {
            deps.acquisitionEngine.acquireAndDeliver(request) { stage ->
                if (stage is AcquisitionStage.Uploading && !markedUploading) {
                    markedUploading = true
                    deps.songRepository.updateTelegramDeliveryState(
                        id = songId,
                        state = CapturedSongEntity.TELEGRAM_STATE_UPLOADING,
                        deliveredAtEpochMillis = null,
                        errorReason = null
                    )
                }
                handleStageProgress(stage)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            AcquisitionOutcome.Failed(
                reason = e.message ?: "Network error during delivery",
                retryable = true
            )
        } catch (e: Exception) {
            AcquisitionOutcome.Failed(
                reason = e.message ?: "Unexpected delivery error",
                retryable = false
            )
        }

        return when (outcome) {
            is AcquisitionOutcome.Delivered -> {
                val now = deps.clockMillis()
                deps.songRepository.updateTelegramDeliveryState(
                    id = songId,
                    state = CapturedSongEntity.TELEGRAM_STATE_DELIVERED,
                    deliveredAtEpochMillis = now,
                    errorReason = null
                )
                deps.songRepository.markSongDownloaded(
                    id = songId,
                    downloaded = true,
                    downloadedAtEpochMillis = now
                )
                setProgress(workDataOf(KEY_PROGRESS_STAGE to STAGE_COMPLETED, KEY_PROGRESS_PCT to 100))
                Result.success(
                    workDataOf(
                        KEY_SONG_ID to songId,
                        KEY_CACHE_HIT to outcome.cacheHit,
                        KEY_DEDUPED to outcome.deduped
                    )
                )
            }

            is AcquisitionOutcome.NoMatch -> {
                deps.songRepository.updateTelegramDeliveryState(
                    id = songId,
                    state = CapturedSongEntity.TELEGRAM_STATE_NO_MATCH,
                    deliveredAtEpochMillis = null,
                    errorReason = outcome.reason
                )
                Result.failure(workDataOf(KEY_ERROR to outcome.reason))
            }

            is AcquisitionOutcome.AuthRequired -> {
                deps.preferencesRepository.setTelegramPaired(false)
                deps.songRepository.updateTelegramDeliveryState(
                    id = songId,
                    state = CapturedSongEntity.TELEGRAM_STATE_AUTH_REQUIRED,
                    deliveredAtEpochMillis = null,
                    errorReason = outcome.reason
                )
                Result.failure(workDataOf(KEY_ERROR to outcome.reason))
            }

            is AcquisitionOutcome.RateLimited -> {
                val msg = "Rate limited (retry after ${outcome.retryAfterSec}s): ${outcome.reason}"
                deps.songRepository.updateTelegramDeliveryState(
                    id = songId,
                    state = CapturedSongEntity.TELEGRAM_STATE_FAILED_RETRYABLE,
                    deliveredAtEpochMillis = null,
                    errorReason = msg
                )
                if (runAttemptCount < MAX_RETRY_ATTEMPTS) {
                    Result.retry()
                } else {
                    Result.failure(workDataOf(KEY_ERROR to msg))
                }
            }

            is AcquisitionOutcome.Failed -> {
                deps.songRepository.updateTelegramDeliveryState(
                    id = songId,
                    state = CapturedSongEntity.TELEGRAM_STATE_FAILED_RETRYABLE,
                    deliveredAtEpochMillis = null,
                    errorReason = outcome.reason
                )
                if (outcome.retryable && runAttemptCount < MAX_RETRY_ATTEMPTS) {
                    Result.retry()
                } else {
                    Result.failure(workDataOf(KEY_ERROR to outcome.reason))
                }
            }
        }
    }

    private suspend fun handleStageProgress(stage: AcquisitionStage) {
        when (stage) {
            is AcquisitionStage.CheckingCache -> {
                setProgress(workDataOf(KEY_PROGRESS_STAGE to "CHECKING_CACHE", KEY_PROGRESS_PCT to 15))
            }
            is AcquisitionStage.SearchingMetadata -> {
                setProgress(workDataOf(KEY_PROGRESS_STAGE to "SEARCHING_METADATA", KEY_PROGRESS_PCT to 25))
            }
            is AcquisitionStage.MatchingCandidate -> {
                setProgress(workDataOf(KEY_PROGRESS_STAGE to "MATCHING_CANDIDATE", KEY_PROGRESS_PCT to 35))
            }
            is AcquisitionStage.Downloading -> {
                val pct = 40 + ((stage.progressPct ?: 0) * 30 / 100)
                setProgress(workDataOf(KEY_PROGRESS_STAGE to "DOWNLOADING", KEY_PROGRESS_PCT to pct))
            }
            is AcquisitionStage.Remuxing -> {
                setProgress(workDataOf(KEY_PROGRESS_STAGE to "REMUXING", KEY_PROGRESS_PCT to 75))
            }
            is AcquisitionStage.Uploading -> {
                val pct = 80 + ((stage.progressPct ?: 0) * 18 / 100)
                setProgress(workDataOf(KEY_PROGRESS_STAGE to STAGE_UPLOADING, KEY_PROGRESS_PCT to pct))
            }
            is AcquisitionStage.Completed -> {
                setProgress(workDataOf(KEY_PROGRESS_STAGE to STAGE_COMPLETED, KEY_PROGRESS_PCT to 100))
            }
            is AcquisitionStage.Idle,
            is AcquisitionStage.Failed -> Unit
        }
    }

    private fun buildProductionDependencies(): DeliveryDependencies {
        val app = applicationContext as? CatchApplication
        val repo = app?.songRepository
            ?: SongRepository(AppDatabase.getInstance(applicationContext).capturedSongDao())
        val prefs = app?.preferencesRepository
            ?: UserPreferencesRepository(applicationContext.catchSongDataStore)
        val okHttp = app?.okHttpClient ?: OkHttpClient.Builder().build()
        val secretStore = app?.encryptedSecretStore
            ?: EncryptedSecretStore(applicationContext.catchSongDataStore)
        val relayClient = app?.telegramRelayClient ?: TelegramRelayClient(okHttp)

        val innerTube = InnerTubeClient(okHttp)
        val engine = AudioAcquisitionEngine(
            metadataResolver = MetadataResolver(okHttp, innerTube),
            streamExtractor = AudioStreamExtractor(okHttp, innerTube),
            audioRemuxer = AudioRemuxer(),
            thumbnailProcessor = ThumbnailProcessor(okHttp),
            sink = TelegramRelaySink(relayClient, prefs, secretStore),
            cacheDir = applicationContext.cacheDir
        )

        return object : DeliveryDependencies {
            override val songRepository: SongRepository = repo
            override val preferencesRepository: UserPreferencesRepository = prefs
            override val acquisitionEngine: AudioAcquisitionEngine = engine
            override val clockMillis: () -> Long = { System.currentTimeMillis() }
        }
    }

    companion object {
        const val KEY_SONG_ID = "song_id"
        const val KEY_PROGRESS_STAGE = "stage"
        const val KEY_PROGRESS_PCT = "pct"
        const val KEY_ERROR = "error"
        const val KEY_CACHE_HIT = "cache_hit"
        const val KEY_DEDUPED = "deduped"
        const val STAGE_RESOLVING = "RESOLVING"
        const val STAGE_UPLOADING = "UPLOADING"
        const val STAGE_COMPLETED = "COMPLETED"
        const val MAX_RETRY_ATTEMPTS = 3

        @Volatile
        var testDependenciesOverride: DeliveryDependencies? = null

        fun buildIdempotencyKey(songId: Long): String = "catch_song_${songId}_v2"
    }
}
