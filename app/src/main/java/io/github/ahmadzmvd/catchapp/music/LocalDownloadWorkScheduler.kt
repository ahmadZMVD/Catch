package io.github.ahmadzmvd.catchapp.music

import android.content.Context
import androidx.work.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.TimeUnit

class LocalDownloadWorkScheduler(private val context: Context) {
    private val manager get() = WorkManager.getInstance(context)

    suspend fun enqueue(songId: Long): UUID = withContext(Dispatchers.IO) {
        val name = uniqueWorkName(songId)
        val request = OneTimeWorkRequestBuilder<LocalDownloadWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS)
            .setInputData(workDataOf("song_id" to songId))
            .addTag(TAG).addTag(name).build()
        manager.enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, request).result.get()
        manager.getWorkInfosForUniqueWork(name).get().firstOrNull { !it.state.isFinished }?.id ?: request.id
    }

    fun observe(id: Long) = manager.getWorkInfosForUniqueWorkFlow(uniqueWorkName(id))
    fun cancel(id: Long) = manager.cancelUniqueWork(uniqueWorkName(id))

    companion object {
        const val TAG = "catch_local_download"
        fun uniqueWorkName(id: Long) = "local_download_song_$id"
    }
}
