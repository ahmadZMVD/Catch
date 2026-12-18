package io.github.ahmadzmvd.catchapp.work

import android.content.Context
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import io.github.ahmadzmvd.catchapp.telegram.TelegramDeliveryWorker

/** WorkManager persists the class name even across application updates. */
class CatchWorkerFactory : WorkerFactory() {
    override fun createWorker(
        appContext: Context,
        workerClassName: String,
        workerParameters: WorkerParameters
    ): ListenableWorker? = when (workerClassName) {
        LEGACY_TELEGRAM -> TelegramDeliveryWorker(appContext, workerParameters)
        else -> null
    }

    companion object {
        const val LEGACY_TELEGRAM = "com.example.telegram.TelegramDeliveryWorker"
    }
}
