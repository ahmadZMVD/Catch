package io.github.ahmadzmvd.catchapp.music

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import io.github.ahmadzmvd.catchapp.CatchApplication
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException

// Only workers convert raw transfer percentages to overall progress.
internal fun workerProgress(stage: AcquisitionStage, local: Boolean): Data? {
    fun progress(name: String, pct: Int) = workDataOf("stage" to name, "pct" to pct)
    return when (stage) {
        AcquisitionStage.CheckingCache -> progress("CHECKING_CACHE", 10)
        AcquisitionStage.SearchingMetadata -> progress("SEARCHING_METADATA", 20)
        AcquisitionStage.MatchingCandidate -> progress("MATCHING_CANDIDATE", 30)
        is AcquisitionStage.Downloading -> {
            val raw = (stage.progressPct ?: 0).coerceIn(0, 100)
            progress("DOWNLOADING", if (local) 35 + raw * 43 / 100 else 40 + raw * 30 / 100)
        }
        AcquisitionStage.Remuxing -> progress("REMUXING", if (local) 82 else 75)
        is AcquisitionStage.Uploading -> {
            val raw = (stage.progressPct ?: 0).coerceIn(0, 100)
            if (local) progress("SAVING", 85 + raw * 13 / 100)
            else progress("UPLOADING", 80 + raw * 18 / 100)
        }
        else -> null // Completion follows the Room commit.
    }
}

class LocalDownloadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as CatchApplication
        val id = inputData.getLong("song_id", -1)
        val song = app.songRepository.getSongById(id) ?: return failure("Song unavailable")
        val sink = app.localAudio.forTrack(song.fullRawTitle, song.songTitle, song.artistName)
        val request = AcquisitionRequest(id, song.fullRawTitle, song.songTitle, song.artistName, "local_$id")
        return try {
            val result = app.acquisitionEngine(sink).acquireAndDeliver(request) {
                workerProgress(it, local = true)?.let { data -> setProgress(data) }
            }
            when (result) {
                is AcquisitionOutcome.Delivered -> {
                    if (!sink.isSaved(song.fullRawTitle, song.songTitle, song.artistName)) {
                        return failure("Storage verification failed", true)
                    }
                    currentCoroutineContext().ensureActive()
                    app.songRepository.markSongDownloaded(id, true)
                    setProgress(workDataOf("stage" to "COMPLETED", "pct" to 100))
                    Result.success(workDataOf("cache_hit" to result.cacheHit))
                }
                is AcquisitionOutcome.NoMatch -> failure("No match")
                is AcquisitionOutcome.AuthRequired -> failure("Authorization required")
                is AcquisitionOutcome.RateLimited -> failure("Temporary network failure", true)
                is AcquisitionOutcome.Failed -> failure(result.reason, result.retryable)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            failure("Temporary network failure", true)
        } catch (_: Exception) {
            failure("Unable to save audio", true)
        }
    }

    private fun failure(reason: String, retry: Boolean = false): Result =
        if (retry && runAttemptCount < 3) Result.retry()
        else Result.failure(workDataOf("error" to reason.take(240), "retry" to retry))
}
