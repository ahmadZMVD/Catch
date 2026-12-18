package io.github.ahmadzmvd.catchapp

import android.content.Context
import android.util.Log
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import io.github.ahmadzmvd.catchapp.data.local.AppDatabase
import io.github.ahmadzmvd.catchapp.data.local.CapturedSongEntity
import io.github.ahmadzmvd.catchapp.data.preferences.AppThemeMode
import io.github.ahmadzmvd.catchapp.data.preferences.UserPreferencesRepository
import io.github.ahmadzmvd.catchapp.data.repository.SongRepository
import io.github.ahmadzmvd.catchapp.music.AudioAcquisitionEngine
import io.github.ahmadzmvd.catchapp.music.AudioDeliverySink
import io.github.ahmadzmvd.catchapp.music.AudioRemuxer
import io.github.ahmadzmvd.catchapp.music.AudioStreamExtractor
import io.github.ahmadzmvd.catchapp.music.InnerTubeClient
import io.github.ahmadzmvd.catchapp.music.MetadataResolver
import io.github.ahmadzmvd.catchapp.music.SinkResult
import io.github.ahmadzmvd.catchapp.music.ThumbnailProcessor
import io.github.ahmadzmvd.catchapp.security.EncryptedSecretStore
import io.github.ahmadzmvd.catchapp.security.SecretCipher
import io.github.ahmadzmvd.catchapp.telegram.ResolvedTrackMetadata
import io.github.ahmadzmvd.catchapp.telegram.TelegramDeliveryWorker
import io.github.ahmadzmvd.catchapp.telegram.TelegramWorkScheduler
import io.github.ahmadzmvd.catchapp.ui.CatchViewModel
import io.github.ahmadzmvd.catchapp.ui.SongHistoryScreen
import io.github.ahmadzmvd.catchapp.ui.theme.CatchSongBoneTheme
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import android.os.Looper
import java.io.File

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h780dp-xxxhdpi")
class TelegramDeliveryWorkerTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var songRepository: SongRepository
    private lateinit var dataStore: InMemoryPreferencesDataStore
    private lateinit var prefsRepository: UserPreferencesRepository
    private lateinit var mockServer: MockWebServer
    private lateinit var okHttpClient: OkHttpClient

    private class InMemoryPreferencesDataStore : DataStore<Preferences> {
        private val mutex = Mutex()
        private val state = MutableStateFlow<Preferences>(emptyPreferences())
        override val data: Flow<Preferences> = state

        override suspend fun updateData(
            transform: suspend (t: Preferences) -> Preferences
        ): Preferences = mutex.withLock {
            val updated = transform(state.value)
            state.value = updated
            updated
        }
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        val wmConfig = Configuration.Builder()
            .setMinimumLoggingLevel(Log.DEBUG)
            .setExecutor(SynchronousExecutor())
            .build()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, wmConfig)

        db = AppDatabase.createInMemory(context)
        songRepository = SongRepository(db.capturedSongDao())
        dataStore = InMemoryPreferencesDataStore()
        prefsRepository = UserPreferencesRepository(dataStore)
        mockServer = MockWebServer()
        mockServer.start()
        okHttpClient = OkHttpClient.Builder().build()
    }

    @After
    fun tearDown() {
        TelegramDeliveryWorker.testDependenciesOverride = null
        mockServer.shutdown()
        db.close()
    }

    private fun seedSong(title: String = "Midnight City", artist: String = "M83"): CapturedSongEntity = runBlocking {
        songRepository.recordCapturedSong(
            fullRawTitle = "$title - $artist",
            songTitle = title,
            artistName = artist,
            captureMode = CapturedSongEntity.CAPTURE_MODE_CIRCLE_TO_SEARCH,
            sourceAppPackage = "com.instagram.android",
            mergeDuplicates = false
        )
    }

    private fun installDepsWithSink(
        sink: AudioDeliverySink,
        nowMillis: Long = 1_765_929_600_000L
    ) {
        val baseUrl = mockServer.url("").toString().trimEnd('/')
        val innerTube = InnerTubeClient(okHttpClient, "$baseUrl/ytm", "$baseUrl/yt")
        val engine = AudioAcquisitionEngine(
            metadataResolver = MetadataResolver(okHttpClient, innerTube, "$baseUrl/itunes", "$baseUrl/deezer"),
            streamExtractor = AudioStreamExtractor(okHttpClient, innerTube),
            audioRemuxer = AudioRemuxer(),
            thumbnailProcessor = ThumbnailProcessor(okHttpClient),
            sink = sink,
            cacheDir = tempFolder.newFolder("worker_cache_${System.nanoTime()}")
        )
        TelegramDeliveryWorker.testDependenciesOverride = object : TelegramDeliveryWorker.DeliveryDependencies {
            override val songRepository: SongRepository = this@TelegramDeliveryWorkerTest.songRepository
            override val preferencesRepository: UserPreferencesRepository = this@TelegramDeliveryWorkerTest.prefsRepository
            override val acquisitionEngine: AudioAcquisitionEngine = engine
            override val clockMillis: () -> Long = { nowMillis }
        }
    }

    @Test
    fun `TC-P2-21 TelegramWorkScheduler enqueues ExistingWorkPolicy KEEP unique work with CONNECTED constraint and prevents duplicate double-taps`() {
        val scheduler = TelegramWorkScheduler(context)
        val name1 = scheduler.enqueueDelivery(42L)
        val name2 = scheduler.enqueueDelivery(42L)
        assertEquals("deliver_song_42", name1)
        assertEquals(name1, name2)

        val workInfos = WorkManager.getInstance(context)
            .getWorkInfosForUniqueWork("deliver_song_42")
            .get()
        assertEquals("Double-tap must keep single unique work entry", 1, workInfos.size)
        assertEquals(NetworkType.CONNECTED, workInfos.first().constraints.requiredNetworkType)
    }

    @Test
    fun `TC-P2-22 TelegramDeliveryWorker transitions song to DELIVERED and preserves local download state on delivery success`() = runBlocking {
        val song = seedSong()
        val fixedNow = 1_765_929_700_000L
        installDepsWithSink(
            sink = object : AudioDeliverySink {
                override suspend fun tryCacheFastPath(
                    trackKey: String,
                    idempotencyKey: String,
                    title: String,
                    performer: String,
                    durationSec: Int?
                ): SinkResult = SinkResult.Delivered(cacheHit = true, messageId = 1001L, fileId = "FILE_HIT")

                override suspend fun deliverAudioFile(
                    trackKey: String,
                    idempotencyKey: String,
                    audioFile: File,
                    mimeType: String,
                    metadata: ResolvedTrackMetadata,
                    thumbnailJpeg: ByteArray?,
                    onProgress: ((Int) -> Unit)?
                ): SinkResult = error("Not expected on cache hit")
            },
            nowMillis = fixedNow
        )

        val worker = TestListenableWorkerBuilder<TelegramDeliveryWorker>(context)
            .setInputData(workDataOf(TelegramDeliveryWorker.KEY_SONG_ID to song.id))
            .build()

        val result = worker.doWork()
        assertTrue("Expected Result.success(), got $result", result is ListenableWorker.Result.Success)

        val updated = songRepository.getSongById(song.id)!!
        assertEquals(CapturedSongEntity.TELEGRAM_STATE_DELIVERED, updated.telegramDeliveryState)
        assertEquals(fixedNow, updated.telegramDeliveredAtEpochMillis)
        assertNull(updated.telegramErrorReason)
        assertFalse(updated.isDownloaded)
        assertNull(updated.downloadedAtEpochMillis)
    }

    @Test
    fun `TC-P2-23 TelegramDeliveryWorker marks NO_MATCH and returns failure when TrackMatcher abstains`() = runBlocking {
        val song = seedSong("Midnight City", "M83")
        mockServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/itunes/search") -> {
                        val json = JSONObject().put(
                            "results",
                            JSONArray().put(
                                JSONObject()
                                    .put("trackId", 9L)
                                    .put("trackName", "Midnight City (Club Remix)")
                                    .put("artistName", "M83")
                                    .put("trackTimeMillis", 260_000L)
                            )
                        )
                        MockResponse().setResponseCode(200).setBody(json.toString())
                    }
                    path.startsWith("/deezer/search") -> MockResponse().setResponseCode(200).setBody("""{"data":[]}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        installDepsWithSink(
            sink = object : AudioDeliverySink {
                override suspend fun tryCacheFastPath(
                    trackKey: String,
                    idempotencyKey: String,
                    title: String,
                    performer: String,
                    durationSec: Int?
                ): SinkResult = SinkResult.CacheMiss

                override suspend fun deliverAudioFile(
                    trackKey: String,
                    idempotencyKey: String,
                    audioFile: File,
                    mimeType: String,
                    metadata: ResolvedTrackMetadata,
                    thumbnailJpeg: ByteArray?,
                    onProgress: ((Int) -> Unit)?
                ): SinkResult = error("Must not upload on NO_MATCH")
            }
        )

        val worker = TestListenableWorkerBuilder<TelegramDeliveryWorker>(context)
            .setInputData(workDataOf(TelegramDeliveryWorker.KEY_SONG_ID to song.id))
            .build()

        val result = worker.doWork()
        assertTrue("Expected Result.failure(), got $result", result is ListenableWorker.Result.Failure)

        val updated = songRepository.getSongById(song.id)!!
        assertEquals(CapturedSongEntity.TELEGRAM_STATE_NO_MATCH, updated.telegramDeliveryState)
        assertFalse(updated.isDownloaded)
        assertNotNull(updated.telegramErrorReason)
    }

    @Test
    fun `TC-P2-24 TelegramDeliveryWorker marks AUTH_REQUIRED and clears telegramPaired on 401 or 403 BOT_BLOCKED`() = runBlocking {
        prefsRepository.setTelegramPaired(true)
        val song = seedSong()

        installDepsWithSink(
            sink = object : AudioDeliverySink {
                override suspend fun tryCacheFastPath(
                    trackKey: String,
                    idempotencyKey: String,
                    title: String,
                    performer: String,
                    durationSec: Int?
                ): SinkResult = SinkResult.AuthRequired("Bot was blocked by the user")

                override suspend fun deliverAudioFile(
                    trackKey: String,
                    idempotencyKey: String,
                    audioFile: File,
                    mimeType: String,
                    metadata: ResolvedTrackMetadata,
                    thumbnailJpeg: ByteArray?,
                    onProgress: ((Int) -> Unit)?
                ): SinkResult = error("Not expected")
            }
        )

        val worker = TestListenableWorkerBuilder<TelegramDeliveryWorker>(context)
            .setInputData(workDataOf(TelegramDeliveryWorker.KEY_SONG_ID to song.id))
            .build()

        val result = worker.doWork()
        assertTrue(result is ListenableWorker.Result.Failure)
        assertFalse("telegramPaired must be cleared on AUTH_REQUIRED", prefsRepository.preferencesFlow.first().telegramPaired)

        val updated = songRepository.getSongById(song.id)!!
        assertEquals(CapturedSongEntity.TELEGRAM_STATE_AUTH_REQUIRED, updated.telegramDeliveryState)
        assertTrue(updated.telegramErrorReason.orEmpty().contains("blocked"))
    }

    @Test
    fun `TC-P2-25 TelegramDeliveryWorker retries RateLimited under 3 attempts, fails at attempt 3, and fails immediately on PayloadTooLarge`() = runBlocking {
        val song = seedSong()
        installDepsWithSink(
            sink = object : AudioDeliverySink {
                override suspend fun tryCacheFastPath(
                    trackKey: String,
                    idempotencyKey: String,
                    title: String,
                    performer: String,
                    durationSec: Int?
                ): SinkResult = SinkResult.RateLimited(retryAfterSec = 12L, reason = "Too Many Requests")

                override suspend fun deliverAudioFile(
                    trackKey: String,
                    idempotencyKey: String,
                    audioFile: File,
                    mimeType: String,
                    metadata: ResolvedTrackMetadata,
                    thumbnailJpeg: ByteArray?,
                    onProgress: ((Int) -> Unit)?
                ): SinkResult = error("Not expected")
            }
        )

        // Attempt 0 -> Result.retry()
        val workerAttempt0 = TestListenableWorkerBuilder<TelegramDeliveryWorker>(context)
            .setInputData(workDataOf(TelegramDeliveryWorker.KEY_SONG_ID to song.id))
            .setRunAttemptCount(0)
            .build()
        val res0 = workerAttempt0.doWork()
        assertTrue("Attempt 0 on 429 must return Result.retry()", res0 is ListenableWorker.Result.Retry)
        assertEquals(
            CapturedSongEntity.TELEGRAM_STATE_FAILED_RETRYABLE,
            songRepository.getSongById(song.id)!!.telegramDeliveryState
        )

        // Attempt 3 -> exhausted -> Result.failure()
        val workerAttempt3 = TestListenableWorkerBuilder<TelegramDeliveryWorker>(context)
            .setInputData(workDataOf(TelegramDeliveryWorker.KEY_SONG_ID to song.id))
            .setRunAttemptCount(3)
            .build()
        val res3 = workerAttempt3.doWork()
        assertTrue("Attempt 3 on 429 must return Result.failure()", res3 is ListenableWorker.Result.Failure)

        // PayloadTooLarge -> immediate Result.failure() even on attempt 0
        installDepsWithSink(
            sink = object : AudioDeliverySink {
                override suspend fun tryCacheFastPath(
                    trackKey: String,
                    idempotencyKey: String,
                    title: String,
                    performer: String,
                    durationSec: Int?
                ): SinkResult = SinkResult.PayloadTooLarge(
                    maxUploadBytes = 50_331_648L,
                    reason = AudioStreamExtractor.OVERSIZED_TRACK_ERROR
                )

                override suspend fun deliverAudioFile(
                    trackKey: String,
                    idempotencyKey: String,
                    audioFile: File,
                    mimeType: String,
                    metadata: ResolvedTrackMetadata,
                    thumbnailJpeg: ByteArray?,
                    onProgress: ((Int) -> Unit)?
                ): SinkResult = error("Not expected")
            }
        )
        val workerOversized = TestListenableWorkerBuilder<TelegramDeliveryWorker>(context)
            .setInputData(workDataOf(TelegramDeliveryWorker.KEY_SONG_ID to song.id))
            .setRunAttemptCount(0)
            .build()
        val resOversized = workerOversized.doWork()
        assertTrue("PayloadTooLarge must fail immediately without retry", resOversized is ListenableWorker.Result.Failure)
        val finalRow = songRepository.getSongById(song.id)!!
        assertEquals(CapturedSongEntity.TELEGRAM_STATE_FAILED_RETRYABLE, finalRow.telegramDeliveryState)
        assertEquals(AudioStreamExtractor.OVERSIZED_TRACK_ERROR, finalRow.telegramErrorReason)
    }

    @Test
    fun `TC-P2-26 SettingsBottomSheet renders TELEGRAM MUSIC DELIVERY without exposing stored secrets and row action button switches when paired`() {
        val secretBotToken = "987654321:SUPER_SECRET_BOT_TOKEN_DO_NOT_RENDER"
        val passThroughCipher = object : SecretCipher {
            override fun encrypt(plaintext: String): String = "ENC:$plaintext"
            override fun decrypt(ciphertextBase64: String): String = ciphertextBase64.removePrefix("ENC:")
        }
        val secretStore = EncryptedSecretStore(dataStore, passThroughCipher)
        runBlocking {
            secretStore.saveCustomBotToken(secretBotToken)
            prefsRepository.setTelegramRelayBaseUrl("https://relay.catchmusic.app")
            prefsRepository.setTelegramBotUsername("CatchMusicBot")
            prefsRepository.setTelegramPaired(true)
        }

        val song = seedSong("Starboy", "The Weeknd")
        val viewModel = CatchViewModel(
            appContext = context,
            songRepository = songRepository,
            preferencesRepository = prefsRepository,
            secretStore = secretStore,
            workScheduler = TelegramWorkScheduler(context)
        )

        val pairedState = viewModel.uiState.value.copy(
            songs = listOf(song),
            totalCount = 1,
            telegramPaired = true,
            telegramRelayUrl = "https://relay.catchmusic.app",
            telegramBotUsername = "CatchMusicBot",
            healthStatus = viewModel.uiState.value.healthStatus.copy(
                isAccessibilityServiceEnabled = true
            )
        )

        composeTestRule.setContent {
            CatchSongBoneTheme(themeMode = AppThemeMode.LIGHT_BONE) {
                Box(modifier = Modifier.size(width = 360.dp, height = 780.dp)) {
                    SongHistoryScreen(
                        uiState = pairedState,
                        viewModel = viewModel,
                        simulatedTopCutoutInset = 38.dp,
                        simulatedBottomNavInset = 16.dp
                    )
                }
            }
        }
        composeTestRule.waitForIdle()

        // 1. Row single 48.dp action button switches contentDescription to Telegram delivery when paired
        val actionNode = composeTestRule.onNodeWithTag("song_row_action_button_${song.id}").fetchSemanticsNode()
        val descList = actionNode.config[SemanticsProperties.ContentDescription]
        assertTrue(
            "Expected Telegram delivery contentDescription, got $descList",
            descList.any { it.contains("Telegram", ignoreCase = true) }
        )

        // Tapping row action button when paired enqueues WorkManager unique work
        composeTestRule.onNodeWithTag("song_row_action_button_${song.id}").performClick()
        composeTestRule.onNodeWithTag("telegram_${song.id}").performClick()
        val deadline = System.currentTimeMillis() + 5_000L
        var enqueued = WorkManager.getInstance(context)
            .getWorkInfosForUniqueWork("deliver_song_${song.id}")
            .get()
        while (enqueued.isEmpty() && System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            composeTestRule.waitForIdle()
            Thread.sleep(20L)
            enqueued = WorkManager.getInstance(context)
                .getWorkInfosForUniqueWork("deliver_song_${song.id}")
                .get()
        }
        assertEquals("Paired row action button must enqueue unique delivery work", 1, enqueued.size)

        // 2. Open Settings bottom sheet and verify TELEGRAM MUSIC DELIVERY controls & zero plaintext token leak
        composeTestRule.onNodeWithTag("open_settings_button").performClick()
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("telegram_relay_url_input").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("telegram_bot_username_input").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("connect_telegram_bot_button").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("disconnect_telegram_button").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("toggle_own_bot_advanced").performScrollTo().performClick()
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("telegram_custom_bot_token_input").performScrollTo().assertIsDisplayed()
        assertTrue(
            "Stored BotFather token must NEVER appear in plaintext in UI tree",
            composeTestRule.onAllNodesWithText(secretBotToken, substring = true).fetchSemanticsNodes().isEmpty()
        )
    }
}
