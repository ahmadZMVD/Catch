package io.github.ahmadzmvd.catchapp.telegram

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import io.github.ahmadzmvd.catchapp.CatchApplication
import io.github.ahmadzmvd.catchapp.data.local.CapturedSongEntity
import io.github.ahmadzmvd.catchapp.data.preferences.UserPreferencesRepository
import io.github.ahmadzmvd.catchapp.data.repository.SongRepository
import io.github.ahmadzmvd.catchapp.music.AcquisitionOutcome
import io.github.ahmadzmvd.catchapp.music.AcquisitionRequest
import io.github.ahmadzmvd.catchapp.music.AcquisitionStage
import io.github.ahmadzmvd.catchapp.music.AudioAcquisitionEngine
import io.github.ahmadzmvd.catchapp.music.TelegramRelaySink
import kotlinx.coroutines.CancellationException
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
                Result.failure(workDataOf(KEY_ERROR to outcome.reason, "no_match" to true))
            }

            is AcquisitionOutcome.AuthRequired -> {
                deps.preferencesRepository.setTelegramPaired(false)
                deps.songRepository.updateTelegramDeliveryState(
                    id = songId,
                    state = CapturedSongEntity.TELEGRAM_STATE_AUTH_REQUIRED,
                    deliveredAtEpochMillis = null,
                    errorReason = outcome.reason
                )
                Result.failure(workDataOf(KEY_ERROR to outcome.reason, "auth" to true))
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
                    Result.failure(workDataOf(KEY_ERROR to msg, "retry" to true))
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
                    Result.failure(workDataOf(KEY_ERROR to outcome.reason, "retry" to outcome.retryable))
                }
            }
        }
    }

    private suspend fun handleStageProgress(stage: AcquisitionStage) {
        io.github.ahmadzmvd.catchapp.music.workerProgress(stage, local = false)?.let { setProgress(it) }
    }

    private fun buildProductionDependencies(): DeliveryDependencies {
        val app = applicationContext as CatchApplication
        val repo = app.songRepository
        val prefs = app.preferencesRepository
        val engine = app.acquisitionEngine(TelegramRelaySink(app.telegramRelayClient, prefs, app.encryptedSecretStore))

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
