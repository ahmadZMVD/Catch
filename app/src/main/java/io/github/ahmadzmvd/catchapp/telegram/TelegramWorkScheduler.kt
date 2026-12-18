package io.github.ahmadzmvd.catchapp.telegram

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import kotlinx.coroutines.flow.Flow
import java.util.concurrent.TimeUnit

/**
 * Schedules idempotent background Telegram audio delivery work via WorkManager 2.12.0.
 *
 * Uses `ExistingWorkPolicy.KEEP` keyed by `"deliver_song_${songId}"` so rapid double-taps
 * never enqueue duplicate uploads, with `NetworkType.CONNECTED` and exponential backoff
 * (`10s -> 30s -> 90s`).
 */
open class TelegramWorkScheduler(
    private val context: Context,
    private val workManagerProvider: () -> WorkManager = { WorkManager.getInstance(context) },
    private val workInfosFlowOverride: ((Long) -> Flow<List<WorkInfo>>)? = null
) {

    open fun enqueueDelivery(
        songId: Long,
        initialDelaySeconds: Long = 0L
    ): String {
        val workName = uniqueWorkName(songId)
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        val requestBuilder = OneTimeWorkRequestBuilder<TelegramDeliveryWorker>()
            .setConstraints(constraints)
            .setBackoffCriteria(
                BackoffPolicy.EXPONENTIAL,
                INITIAL_BACKOFF_SECONDS,
                TimeUnit.SECONDS
            )
            .setInputData(workDataOf(TelegramDeliveryWorker.KEY_SONG_ID to songId))
            .addTag(TAG_TELEGRAM_DELIVERY)
            .addTag(workName)

        if (initialDelaySeconds > 0L) {
            requestBuilder.setInitialDelay(initialDelaySeconds, TimeUnit.SECONDS)
        }

        workManagerProvider().enqueueUniqueWork(
            workName,
            ExistingWorkPolicy.KEEP,
            requestBuilder.build()
        )
        return workName
    }

    open fun observeDeliveryWork(songId: Long): Flow<List<WorkInfo>> {
        return workInfosFlowOverride?.invoke(songId)
            ?: workManagerProvider().getWorkInfosForUniqueWorkFlow(uniqueWorkName(songId))
    }

    open fun cancelDelivery(songId: Long) {
        workManagerProvider().cancelUniqueWork(uniqueWorkName(songId))
    }

    companion object {
        const val TAG_TELEGRAM_DELIVERY = "catch_telegram_delivery"
        const val INITIAL_BACKOFF_SECONDS = 10L

        fun uniqueWorkName(songId: Long): String = "deliver_song_$songId"
    }
}
