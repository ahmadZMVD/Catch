package io.github.ahmadzmvd.catchapp

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.ahmadzmvd.catchapp.data.local.AppDatabase
import io.github.ahmadzmvd.catchapp.data.local.CapturedSongEntity
import io.github.ahmadzmvd.catchapp.data.repository.SongRepository
import io.github.ahmadzmvd.catchapp.domain.interception.InterceptionStateMachine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class FM22AndConcurrencyTest {

    private lateinit var context: Context
    private lateinit var database: AppDatabase
    private lateinit var repository: SongRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        database = AppDatabase.createInMemory(context)
        repository = SongRepository(database.capturedSongDao())
    }

    @After
    fun tearDown() {
        database.close()
    }

    private fun resolveProjectRoot(): File {
        val cwd = File(System.getProperty("user.dir") ?: ".")
        return if (File(cwd, "settings.gradle.kts").exists()) {
            cwd
        } else {
            cwd.parentFile ?: cwd
        }
    }

    @Test
    fun `TC-P2-01 AndroidManifest enforces FM-22 Play Protect ordering lock with INTERNET and zero dropper hooks`() {
        val root = resolveProjectRoot()
        val manifest = File(root, "app/src/main/AndroidManifest.xml").readText(Charsets.UTF_8)

        assertTrue(
            "AndroidManifest.xml must declare android.permission.INTERNET",
            manifest.contains("android.permission.INTERNET")
        )
        assertTrue(
            "AndroidManifest.xml must declare android.permission.ACCESS_NETWORK_STATE",
            manifest.contains("android.permission.ACCESS_NETWORK_STATE")
        )
        assertFalse(
            "AndroidManifest.xml must NEVER declare REQUEST_INSTALL_PACKAGES (FM-22)",
            manifest.contains("REQUEST_INSTALL_PACKAGES")
        )
        assertFalse(
            "AndroidManifest.xml must NEVER declare SessionUnlockReceiver (FM-22)",
            manifest.contains("SessionUnlockReceiver")
        )
    }

    @Test
    fun `TC-P2-02 FM-22 hidden API files, Unsafe rule, and omni trigger are removed while LOCK-05 timings remain intact`() {
        val root = resolveProjectRoot()

        assertFalse(
            "HiddenApiHelper.kt must be permanently deleted (FM-22)",
            File(root, "app/src/main/java/io/github/ahmadzmvd/catchapp/service/HiddenApiHelper.kt").exists()
        )
        assertFalse(
            "RestrictedSettingsSessionUnlocker.kt must be permanently deleted (FM-22)",
            File(root, "app/src/main/java/io/github/ahmadzmvd/catchapp/util/RestrictedSettingsSessionUnlocker.kt").exists()
        )

        val proguard = File(root, "app/proguard-rules.pro").readText(Charsets.UTF_8)
        assertFalse(
            "proguard-rules.pro must not reference sun.misc.Unsafe",
            proguard.contains("sun.misc.Unsafe")
        )
        assertTrue(proguard.contains("io.github.ahmadzmvd.catchapp.security.**"))
        assertTrue(proguard.contains("io.github.ahmadzmvd.catchapp.telegram.**"))
        assertTrue(proguard.contains("io.github.ahmadzmvd.catchapp.music.**"))

        val engineSrc = File(
            root,
            "app/src/main/java/io/github/ahmadzmvd/catchapp/service/CircleToSearchInternalAudioEngine.kt"
        ).readText(Charsets.UTF_8)
        assertFalse(
            "CircleToSearchInternalAudioEngine.kt must not contain omniWaitTimeoutMs",
            engineSrc.contains("omniWaitTimeoutMs")
        )
        assertFalse(
            "CircleToSearchInternalAudioEngine.kt must not contain triggerCircleToSearchOmni",
            engineSrc.contains("triggerCircleToSearchOmni")
        )

        // Verify LOCK-05 timing constants remain strictly preserved
        assertEquals(3_200L, InterceptionStateMachine.MIN_AUDIO_SAMPLING_WINDOW_MS)
        assertEquals(5_500L, InterceptionStateMachine.EXPLICIT_FAILURE_MIN_ELAPSED_MS)
        assertTrue(engineSrc.contains("stabilizationDebounceMs: Long = 250L"))
        assertTrue(engineSrc.contains("hardWatchdogTimeoutMs: Long = 17_500L"))
        assertTrue(engineSrc.contains("InterceptionStateMachine.MIN_AUDIO_SAMPLING_WINDOW_MS"))
        assertTrue(engineSrc.contains("InterceptionStateMachine.EXPLICIT_FAILURE_MIN_ELAPSED_MS"))
    }

    @Test
    fun `TC-P2-03 same-ID 100-coroutine concurrency stress preserves DELIVERED, isDownloaded, and exact atomic captureCount`() = runBlocking {
        val seeded = repository.recordCapturedSong(
            fullRawTitle = "Midnight City - M83",
            songTitle = "Midnight City",
            artistName = "M83",
            captureMode = CapturedSongEntity.CAPTURE_MODE_CIRCLE_TO_SEARCH,
            sourceAppPackage = "com.instagram.android",
            capturedAtEpochMillis = 1_765_929_000_000L,
            mergeDuplicates = true
        )
        val songId = seeded.id
        assertEquals(1, seeded.captureCount)

        val deliveredTs = 1_765_929_600_000L
        val downloadedTs = 1_765_929_600_500L

        val jobs = (0 until 100).map { idx ->
            async(Dispatchers.IO) {
                when {
                    idx < 50 -> {
                        repository.recordCapturedSong(
                            fullRawTitle = "Midnight City - M83",
                            songTitle = "Midnight City",
                            artistName = "M83",
                            captureMode = CapturedSongEntity.CAPTURE_MODE_CIRCLE_TO_SEARCH,
                            sourceAppPackage = if (idx % 2 == 0) "com.instagram.android" else null,
                            capturedAtEpochMillis = 1_765_929_100_000L + idx,
                            mergeDuplicates = true
                        )
                    }

                    idx < 75 -> {
                        repository.updateTelegramDeliveryState(
                            id = songId,
                            state = CapturedSongEntity.TELEGRAM_STATE_DELIVERED,
                            deliveredAtEpochMillis = deliveredTs,
                            errorReason = null
                        )
                    }

                    else -> {
                        repository.markSongDownloaded(
                            id = songId,
                            downloaded = true,
                            downloadedAtEpochMillis = downloadedTs
                        )
                    }
                }
            }
        }
        jobs.awaitAll()

        assertEquals(
            "All 50 duplicate merges on same songId must remain a single row",
            1,
            repository.totalCountFlow.first()
        )

        val finalRow = repository.getSongById(songId)
        assertNotNull(finalRow)
        assertEquals(
            "Atomic SQLite mergeDuplicateCapture must preserve all 50 increments (1 + 50 = 51)",
            51,
            finalRow!!.captureCount
        )
        assertEquals(
            "Concurrent mergeDuplicates=true must NEVER clobber DELIVERED state",
            CapturedSongEntity.TELEGRAM_STATE_DELIVERED,
            finalRow.telegramDeliveryState
        )
        assertEquals(deliveredTs, finalRow.telegramDeliveredAtEpochMillis)
        assertNull(finalRow.telegramErrorReason)
        assertTrue(
            "Concurrent mergeDuplicates=true must NEVER clobber isDownloaded=true",
            finalRow.isDownloaded
        )
        assertEquals(downloadedTs, finalRow.downloadedAtEpochMillis)
        assertEquals("com.instagram.android", finalRow.sourceAppPackage)
    }
}
