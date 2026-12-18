package io.github.ahmadzmvd.catchapp

import android.content.ComponentName
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import io.github.ahmadzmvd.catchapp.telegram.TelegramDeliveryWorker
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase3PackageAndUpgradeTest {
    @Test fun installedComponentsAndWorkManagerResolveAfterUpgrade() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertEquals("io.github.ahmadzmvd.catchapp.CatchApplication", context.javaClass.name)
        assertEquals(200, BuildConfig.VERSION_CODE)
        for ((service, permission) in mapOf(
            "GoogleMusicAccessibilityService" to "BIND_ACCESSIBILITY_SERVICE",
            "SongCatchTileService" to "BIND_QUICK_SETTINGS_TILE"
        )) {
            val name = ComponentName(context, context.packageName + ".service." + service)
            val info = context.packageManager.getServiceInfo(name, 0)
            assertTrue(info.exported)
            assertEquals("android.permission." + permission, info.permission)
        }
        assertNotNull(WorkManager.getInstance(context))
    }

    @Test fun persistedWorkerKeepsInputsWhileUnknownNamesFallThrough() {
        val app = ApplicationProvider.getApplicationContext<CatchApplication>()
        val delegate = app.workManagerConfiguration.workerFactory
        val id = java.util.UUID.randomUUID()
        val restored = TestListenableWorkerBuilder<TelegramDeliveryWorker>(app)
            .setId(id)
            .setInputData(androidx.work.workDataOf("song_id" to 71L))
            .setWorkerFactory(object : WorkerFactory() {
                override fun createWorker(
                    appContext: Context, workerClassName: String, workerParameters: WorkerParameters
                ): TelegramDeliveryWorker {
                    assertNull(delegate.createWorker(appContext, "unknown.Worker", workerParameters))
                    return delegate.createWorker(
                        appContext, "com.example.telegram.TelegramDeliveryWorker", workerParameters
                    ) as TelegramDeliveryWorker
                }
            }).build()
        assertEquals(id, restored.id)
        assertEquals(71L, restored.inputData.getLong("song_id", -1))
    }
}
