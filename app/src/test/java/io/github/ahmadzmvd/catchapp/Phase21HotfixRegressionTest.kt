package io.github.ahmadzmvd.catchapp

import android.content.Context
import android.os.Looper
import android.util.Log
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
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
import io.github.ahmadzmvd.catchapp.music.AcquisitionOutcome
import io.github.ahmadzmvd.catchapp.music.AcquisitionRequest
import io.github.ahmadzmvd.catchapp.music.AcquisitionStage
import io.github.ahmadzmvd.catchapp.music.AudioAcquisitionEngine
import io.github.ahmadzmvd.catchapp.music.AudioDeliverySink
import io.github.ahmadzmvd.catchapp.music.AudioRemuxer
import io.github.ahmadzmvd.catchapp.music.AudioStreamCandidate
import io.github.ahmadzmvd.catchapp.music.AudioStreamExtractor
import io.github.ahmadzmvd.catchapp.music.InnerTubeClient
import io.github.ahmadzmvd.catchapp.music.InnerTubeClientProfile
import io.github.ahmadzmvd.catchapp.music.MetadataResolver
import io.github.ahmadzmvd.catchapp.music.RemuxBackend
import io.github.ahmadzmvd.catchapp.music.RemuxResult
import io.github.ahmadzmvd.catchapp.music.SinkResult
import io.github.ahmadzmvd.catchapp.music.ThumbnailProcessor
import io.github.ahmadzmvd.catchapp.security.EncryptedSecretStore
import io.github.ahmadzmvd.catchapp.security.SecretCipher
import io.github.ahmadzmvd.catchapp.telegram.PairingOutcome
import io.github.ahmadzmvd.catchapp.telegram.ResolvedTrackMetadata
import io.github.ahmadzmvd.catchapp.telegram.TelegramDeliveryWorker
import io.github.ahmadzmvd.catchapp.telegram.TelegramPairingManager
import io.github.ahmadzmvd.catchapp.telegram.TelegramWorkScheduler
import io.github.ahmadzmvd.catchapp.ui.CatchViewModel
import io.github.ahmadzmvd.catchapp.ui.SongHistoryScreen
import io.github.ahmadzmvd.catchapp.ui.theme.CatchSongBoneTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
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
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h780dp-xxxhdpi")
class Phase21HotfixRegressionTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var songRepository: SongRepository
    private lateinit var dataStore: InMemoryPreferencesDataStore
    private lateinit var prefsRepository: UserPreferencesRepository
    private lateinit var secretStore: EncryptedSecretStore
    private lateinit var server: MockWebServer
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
        secretStore = EncryptedSecretStore(
            dataStore = dataStore,
            cipher = object : SecretCipher {
                override fun encrypt(plaintext: String): String = "ENC:$plaintext"
                override fun decrypt(ciphertextBase64: String): String = ciphertextBase64.removePrefix("ENC:")
            }
        )
        server = MockWebServer()
        server.start()
        okHttpClient = OkHttpClient.Builder().build()
    }

    @After
    fun tearDown() {
        TelegramDeliveryWorker.testDependenciesOverride = null
        runCatching { server.shutdown() }
        db.close()
    }

    private fun buildMinimalM4aBytes(extraBytes: Int = 0): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0, 0, 0, 24))
        out.write("ftypM4A ".toByteArray(Charsets.US_ASCII))
        out.write(byteArrayOf(0, 0, 0, 0))
        out.write("M4A isom".toByteArray(Charsets.US_ASCII))
        out.write(byteArrayOf(0, 0, 0, 16))
        out.write("mdat12345678".toByteArray(Charsets.US_ASCII))
        if (extraBytes > 0) {
            out.write(ByteArray(extraBytes) { 0x42 })
        }
        return out.toByteArray()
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

    private fun waitUntilWithMainLooper(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() >= deadline) {
                throw AssertionError("Condition not met within ${timeoutMs}ms")
            }
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            composeTestRule.waitForIdle()
            Thread.sleep(15L)
        }
    }

    @Test
    fun `TC-P2-37 BUG-01 saveAndStartTelegramPairing persists and pairs atomically and surfaces INVALID_CONFIG on http URL`() {
        val baseUrl = server.url("").toString().trimEnd('/')
        server.enqueue(
            MockResponse()
                .setResponseCode(201)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"ok":true,"expires_in_sec":300}""")
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"status":"PAIRED","device_token":"tok_atomic_pair_01"}""")
        )

        val pairingManager = TelegramPairingManager(
            okHttpClient = okHttpClient,
            secretStore = secretStore,
            preferencesRepository = prefsRepository,
            pollIntervalsMs = listOf(10L),
            allowInsecureLocalhostForTest = true
        )

        val viewModel = CatchViewModel(
            appContext = context,
            songRepository = songRepository,
            preferencesRepository = prefsRepository,
            secretStore = secretStore,
            pairingManager = pairingManager,
            workScheduler = TelegramWorkScheduler(context),
            allowInsecureLocalhostForTest = true
        )

        val collectorJob = kotlinx.coroutines.GlobalScope.launch(Dispatchers.Main.immediate) {
            viewModel.uiState.collect {}
        }

        try {
            // 1. Invalid remote HTTP URL must fail immediately with INVALID_CONFIG + banner
            var badDeepLinkCalled = false
            viewModel.saveAndStartTelegramPairing(
                relayUrl = "http://insecure.example.com",
                botUsername = "@CatchMusicBot",
                onDeepLinkReady = { badDeepLinkCalled = true }
            )
            waitUntilWithMainLooper {
                val p = viewModel.uiState.value.pairingUiState
                p is PairingOutcome.Failed && p.errorCode == "INVALID_CONFIG"
            }
            assertFalse("Invalid URL must never launch deep link", badDeepLinkCalled)
            assertNotNull(viewModel.uiState.value.statusBannerMessage)

            // 2. Fresh ViewModel with empty prefs saves & pairs atomically in a single coroutine
            var capturedDeepLink: String? = null
            viewModel.saveAndStartTelegramPairing(
                relayUrl = "$baseUrl/",
                botUsername = "@CatchMusicBot",
                onDeepLinkReady = { capturedDeepLink = it }
            )
            waitUntilWithMainLooper {
                viewModel.uiState.value.pairingUiState is PairingOutcome.Paired &&
                    viewModel.uiState.value.telegramPaired
            }
            assertNotNull("Deep link must be emitted after atomic persist + /api/pair/init", capturedDeepLink)
            assertTrue(capturedDeepLink!!.startsWith("https://t.me/CatchMusicBot?start=pair_"))
            assertEquals(baseUrl, viewModel.uiState.value.telegramRelayUrl)
            assertEquals("CatchMusicBot", viewModel.uiState.value.telegramBotUsername)
            assertEquals("tok_atomic_pair_01", runBlocking { secretStore.getDeviceToken() })
        } finally {
            collectorJob.cancel()
        }
    }

    @Test
    fun `TC-P2-38 BUG-02 Own-Bot config activates isTelegramDeliveryConfigured, row routing, Settings badge, and disconnect cleanup`() {
        val song = seedSong("Starboy", "The Weeknd")
        val viewModel = CatchViewModel(
            appContext = context,
            songRepository = songRepository,
            preferencesRepository = prefsRepository,
            secretStore = secretStore,
            workScheduler = TelegramWorkScheduler(context)
        )

        runBlocking {
            assertFalse(secretStore.hasCustomBotToken())
            prefsRepository.setTelegramUseOwnBot(true)
            prefsRepository.setTelegramCustomChatId("99887766")
            secretStore.saveCustomBotToken("123456:AAH_OWN_BOT_SECRET")
            assertTrue(secretStore.hasCustomBotToken())
        }

        composeTestRule.setContent {
            val uiState by viewModel.uiState.collectAsState()
            CatchSongBoneTheme(themeMode = AppThemeMode.LIGHT_BONE) {
                Box(modifier = Modifier.size(width = 360.dp, height = 780.dp)) {
                    SongHistoryScreen(
                        uiState = uiState.copy(
                            healthStatus = uiState.healthStatus.copy(isAccessibilityServiceEnabled = true)
                        ),
                        viewModel = viewModel,
                        simulatedTopCutoutInset = 38.dp,
                        simulatedBottomNavInset = 16.dp
                    )
                }
            }
        }

        waitUntilWithMainLooper {
            val st = viewModel.uiState.value
            st.songs.any { it.id == song.id } &&
                st.hasCustomBotToken &&
                st.isTelegramDeliveryConfigured &&
                !st.telegramPaired
        }

        // Row action button must switch to Telegram delivery in Own-Bot mode even though telegramPaired == false
        val actionNode = composeTestRule.onNodeWithTag("song_row_action_button_${song.id}").fetchSemanticsNode()
        assertTrue(
            actionNode.config[SemanticsProperties.ContentDescription].any {
                it.contains("Telegram", ignoreCase = true)
            }
        )
        composeTestRule.onNodeWithTag("song_row_action_button_${song.id}").performClick()
        composeTestRule.onNodeWithTag("telegram_${song.id}").performClick()
        waitUntilWithMainLooper {
            WorkManager.getInstance(context)
                .getWorkInfosForUniqueWork("deliver_song_${song.id}")
                .get()
                .isNotEmpty()
        }

        // Settings sheet shows "Own Bot Configured" badge and Disconnect button
        composeTestRule.onNodeWithTag("open_settings_button").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Own Bot Configured").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("disconnect_telegram_button").performScrollTo().assertIsDisplayed()

        // Disconnect clears both tokens and telegramUseOwnBot -> "Not Connected"
        composeTestRule.onNodeWithTag("disconnect_telegram_button").performClick()
        waitUntilWithMainLooper {
            val st = viewModel.uiState.value
            !st.isTelegramDeliveryConfigured && !st.hasCustomBotToken && !st.telegramUseOwnBot
        }
        assertNull(runBlocking { secretStore.getCustomBotToken() })
        composeTestRule.onNodeWithText("Not Connected").performScrollTo().assertIsDisplayed()
        assertTrue(
            composeTestRule.onAllNodesWithTag("disconnect_telegram_button").fetchSemanticsNodes().isEmpty()
        )
    }

    @Test
    fun `TC-P2-39 BUG-03 requestTelegramDelivery observes WorkInfo progress into activeAcquisitionStages and cleans up on terminal state`() {
        val song = seedSong("Veridis Quo", "Daft Punk")
        val workId = UUID.randomUUID()
        val progressFlow = MutableStateFlow<List<WorkInfo>>(emptyList())

        val scheduler = TelegramWorkScheduler(
            context = context,
            workInfosFlowOverride = { progressFlow }
        )
        val viewModel = CatchViewModel(
            appContext = context,
            songRepository = songRepository,
            preferencesRepository = prefsRepository,
            secretStore = secretStore,
            workScheduler = scheduler
        )

        val collectorJob = kotlinx.coroutines.GlobalScope.launch(Dispatchers.Main.immediate) {
            viewModel.uiState.collect {}
        }

        try {
            viewModel.requestTelegramDelivery(song)
            waitUntilWithMainLooper {
                viewModel.uiState.value.activeAcquisitionStages[song.id] is AcquisitionStage.CheckingCache
            }

            // A retained terminal job may precede the current one.
            progressFlow.value = listOf(
                WorkInfo(UUID.randomUUID(), WorkInfo.State.SUCCEEDED, setOf("deliver_song_${song.id}")),
                WorkInfo(
                    id = workId,
                    state = WorkInfo.State.RUNNING,
                    tags = setOf("deliver_song_${song.id}"),
                    progress = workDataOf(
                        TelegramDeliveryWorker.KEY_PROGRESS_STAGE to "DOWNLOADING",
                        TelegramDeliveryWorker.KEY_PROGRESS_PCT to 64
                    )
                )
            )
            waitUntilWithMainLooper {
                viewModel.uiState.value.activeAcquisitionStages[song.id] == AcquisitionStage.Downloading(64)
            }

            // Emit UPLOADING(92)
            progressFlow.value = listOf(
                WorkInfo(
                    id = workId,
                    state = WorkInfo.State.RUNNING,
                    tags = setOf("deliver_song_${song.id}"),
                    progress = workDataOf(
                        TelegramDeliveryWorker.KEY_PROGRESS_STAGE to "UPLOADING",
                        TelegramDeliveryWorker.KEY_PROGRESS_PCT to 92
                    )
                )
            )
            waitUntilWithMainLooper {
                viewModel.uiState.value.activeAcquisitionStages[song.id] == AcquisitionStage.Uploading(92)
            }

            // Emit terminal SUCCEEDED -> entry removed cleanly from activeAcquisitionStages
            progressFlow.value = listOf(
                WorkInfo(
                    id = workId,
                    state = WorkInfo.State.SUCCEEDED,
                    tags = setOf("deliver_song_${song.id}")
                )
            )
            waitUntilWithMainLooper {
                !viewModel.uiState.value.activeAcquisitionStages.containsKey(song.id)
            }
        } finally {
            collectorJob.cancel()
        }
    }

    @Test
    fun `TC-P2-40 BUG-04 AudioAcquisitionEngine never downloads previewUrl and returns NoMatch when YouTube Music has only Remix candidates`() = runBlocking {
        val m4aPayload = buildMinimalM4aBytes()
        val previewHits = AtomicInteger(0)
        val ytSearchHits = AtomicInteger(0)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/itunes/search") -> {
                        val json = JSONObject().put(
                            "results",
                            JSONArray().put(
                                JSONObject()
                                    .put("trackId", 10L)
                                    .put("trackName", "Blinding Lights")
                                    .put("artistName", "The Weeknd")
                                    .put("trackTimeMillis", 200_000L)
                                    .put("previewUrl", "${server.url("/preview/30s_clip.m4a")}")
                            )
                        )
                        MockResponse().setResponseCode(200).setBody(json.toString())
                    }

                    path.startsWith("/deezer/search") -> MockResponse().setResponseCode(200).setBody("""{"data":[]}""")

                    path.startsWith("/ytm/youtubei/v1/search") -> {
                        ytSearchHits.incrementAndGet()
                        val json = JSONObject().put(
                            "items",
                            JSONArray().put(
                                JSONObject()
                                    .put("videoId", "vid_remix_trap")
                                    .put("title", "Blinding Lights (Slowed + Reverb Remix)")
                                    .put("artist", "The Weeknd")
                                    .put("durationSec", 230)
                            )
                        )
                        MockResponse().setResponseCode(200).setBody(json.toString())
                    }

                    path.startsWith("/preview/") -> {
                        previewHits.incrementAndGet()
                        MockResponse().setResponseCode(200).setBody(Buffer().write(m4aPayload))
                    }

                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val baseUrl = server.url("").toString().trimEnd('/')
        val innerTube = InnerTubeClient(okHttpClient, "$baseUrl/ytm", "$baseUrl/yt")
        val metadataResolver = MetadataResolver(okHttpClient, innerTube, "$baseUrl/itunes", "$baseUrl/deezer")
        val extractor = AudioStreamExtractor(okHttpClient, innerTube)
        val sink = object : AudioDeliverySink {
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
            ): SinkResult = error("Must not upload when no studio YT candidate passes TrackMatcher")
        }

        val engine = AudioAcquisitionEngine(
            metadataResolver = metadataResolver,
            streamExtractor = extractor,
            audioRemuxer = AudioRemuxer(),
            thumbnailProcessor = ThumbnailProcessor(okHttpClient),
            sink = sink,
            cacheDir = tempFolder.newFolder("bug04_cache")
        )

        val outcome = engine.acquireAndDeliver(
            AcquisitionRequest(10L, "Blinding Lights - The Weeknd", "Blinding Lights", "The Weeknd", "idem:bug04")
        )
        assertTrue("Expected NoMatch when YT Music only yields Remix trap, got $outcome", outcome is AcquisitionOutcome.NoMatch)
        assertEquals("YouTube Music search must be invoked for English iTunes hit", 1, ytSearchHits.get())
        assertEquals("30s previewUrl must NEVER be requested", 0, previewHits.get())
    }

    @Test
    fun `TC-P2-41 BUG-04 AudioAcquisitionEngine emits monotonic Downloading and Uploading progress reaching 100 and worker writes UPLOADING once`() = runBlocking {
        val m4aPayload = buildMinimalM4aBytes(extraBytes = 64 * 1024)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/itunes/search") -> {
                        val json = JSONObject().put(
                            "results",
                            JSONArray().put(
                                JSONObject()
                                    .put("trackId", 20L)
                                    .put("trackName", "Midnight City")
                                    .put("artistName", "M83")
                                    .put("trackTimeMillis", 244_000L)
                            )
                        )
                        MockResponse().setResponseCode(200).setBody(json.toString())
                    }

                    path.startsWith("/deezer/search") -> MockResponse().setResponseCode(200).setBody("""{"data":[]}""")

                    path.startsWith("/ytm/youtubei/v1/search") -> {
                        val json = JSONObject().put(
                            "items",
                            JSONArray().put(
                                JSONObject()
                                    .put("videoId", "vid_progress_01")
                                    .put("title", "Midnight City")
                                    .put("artist", "M83")
                                    .put("durationSec", 244)
                            )
                        )
                        MockResponse().setResponseCode(200).setBody(json.toString())
                    }

                    path.startsWith("/yt/youtubei/v1/player") -> {
                        val json = JSONObject()
                            .put("playabilityStatus", JSONObject().put("status", "OK"))
                            .put(
                                "streamingData",
                                JSONObject().put(
                                    "adaptiveFormats",
                                    JSONArray().put(
                                        JSONObject()
                                            .put("url", "${server.url("/audio/full.m4a")}")
                                            .put("mimeType", "audio/mp4; codecs=\"mp4a.40.2\"")
                                            .put("itag", 140)
                                            .put("bitrate", 128_000)
                                            .put("contentLength", m4aPayload.size.toString())
                                    )
                                )
                            )
                        MockResponse().setResponseCode(200).setBody(json.toString())
                    }

                    path.startsWith("/audio/full.m4a") -> MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "audio/mp4")
                        .setBody(Buffer().write(m4aPayload))

                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val baseUrl = server.url("").toString().trimEnd('/')
        val innerTube = InnerTubeClient(okHttpClient, "$baseUrl/ytm", "$baseUrl/yt")
        val metadataResolver = MetadataResolver(okHttpClient, innerTube, "$baseUrl/itunes", "$baseUrl/deezer")
        val extractor = AudioStreamExtractor(okHttpClient, innerTube)

        val sink = object : AudioDeliverySink {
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
            ): SinkResult {
                // Emit rapid progress updates including duplicates & final 100
                for (p in listOf(5, 6, 20, 45, 70, 99, 100)) {
                    onProgress?.invoke(p)
                }
                return SinkResult.Delivered(cacheHit = false, messageId = 55L, fileId = "F55")
            }
        }

        val engine = AudioAcquisitionEngine(
            metadataResolver = metadataResolver,
            streamExtractor = extractor,
            audioRemuxer = AudioRemuxer(),
            thumbnailProcessor = ThumbnailProcessor(okHttpClient),
            sink = sink,
            cacheDir = tempFolder.newFolder("progress_cache")
        )

        val stages = mutableListOf<AcquisitionStage>()
        val outcome = engine.acquireAndDeliver(
            AcquisitionRequest(20L, "Midnight City - M83", "Midnight City", "M83", "idem:prog"),
            onStageChanged = { stages.add(it) }
        )
        assertTrue(outcome is AcquisitionOutcome.Delivered)

        val downloadPcts = stages.filterIsInstance<AcquisitionStage.Downloading>().mapNotNull { it.progressPct }
        val uploadPcts = stages.filterIsInstance<AcquisitionStage.Uploading>().mapNotNull { it.progressPct }
        assertTrue("Downloading progress must reach 100, got $downloadPcts", downloadPcts.contains(100))
        assertTrue("Uploading progress must reach 100, got $uploadPcts", uploadPcts.contains(100))
        assertEquals("Downloading progress must be monotonic", downloadPcts.sorted(), downloadPcts)
        assertEquals("Uploading progress must be monotonic", uploadPcts.sorted(), uploadPcts)

        // Verify TelegramDeliveryWorker runs cleanly with repeated Uploading progress emissions
        val song = seedSong("Midnight City", "M83")
        TelegramDeliveryWorker.testDependenciesOverride = object : TelegramDeliveryWorker.DeliveryDependencies {
            override val songRepository: SongRepository = this@Phase21HotfixRegressionTest.songRepository
            override val preferencesRepository: UserPreferencesRepository = this@Phase21HotfixRegressionTest.prefsRepository
            override val acquisitionEngine: AudioAcquisitionEngine = engine
            override val clockMillis: () -> Long = { 1_765_929_900_000L }
        }
        val worker = TestListenableWorkerBuilder<TelegramDeliveryWorker>(context)
            .setInputData(workDataOf(TelegramDeliveryWorker.KEY_SONG_ID to song.id))
            .build()
        val result = worker.doWork()
        assertTrue(result is ListenableWorker.Result.Success)
        assertEquals(
            CapturedSongEntity.TELEGRAM_STATE_DELIVERED,
            songRepository.getSongById(song.id)!!.telegramDeliveryState
        )
    }

    @Test
    fun `TC-P2-42 BUG-05 InnerTubeClient sends client headers, skips non-OK playabilityStatus, and AudioStreamExtractor forwards matching profile User-Agent`() = runBlocking {
        assertEquals(67, InnerTubeClientProfile.WEB_REMIX_SABR.clientNameId)
        assertEquals(67, InnerTubeClientProfile.WEB_REMIX.clientNameId)
        assertEquals(75, InnerTubeClientProfile.TVHTML5_SIMPLY.clientNameId)
        assertEquals(92, InnerTubeClientProfile.IOS_PRODUCER.clientNameId)
        assertTrue(InnerTubeClientProfile.IOS_PRODUCER.userAgent.startsWith("com.google.ios.youtubeproducer/19.45.4"))

        val m4aPayload = buildMinimalM4aBytes()
        val seenPlayerHeaders = mutableListOf<Map<String, String?>>()
        var streamUserAgent: String? = null

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/yt/youtubei/v1/player") -> {
                        val clientNameId = request.getHeader("X-YouTube-Client-Name")
                        seenPlayerHeaders.add(
                            mapOf(
                                "clientNameId" to clientNameId,
                                "clientVersion" to request.getHeader("X-YouTube-Client-Version"),
                                "userAgent" to request.getHeader("User-Agent"),
                                "origin" to request.getHeader("Origin"),
                                "referer" to request.getHeader("Referer")
                            )
                        )
                        // Reject WEB_REMIX_SABR, WEB_REMIX, TVHTML5_SIMPLY via playabilityStatus; succeed on IOS_PRODUCER (92)
                        if (clientNameId != "92") {
                            val rejected = JSONObject()
                                .put(
                                    "playabilityStatus",
                                    JSONObject()
                                        .put("status", "LOGIN_REQUIRED")
                                        .put("reason", "Sign in to confirm")
                                )
                                .put(
                                    "streamingData",
                                    JSONObject().put(
                                        "adaptiveFormats",
                                        JSONArray().put(
                                            JSONObject()
                                                .put("url", "${server.url("/audio/should_not_use.m4a")}")
                                                .put("mimeType", "audio/mp4")
                                                .put("itag", 140)
                                        )
                                    )
                                )
                            MockResponse().setResponseCode(200).setBody(rejected.toString())
                        } else {
                            val okJson = JSONObject()
                                .put("playabilityStatus", JSONObject().put("status", "OK"))
                                .put(
                                    "streamingData",
                                    JSONObject().put(
                                        "formats",
                                        JSONArray().put(
                                            JSONObject()
                                                .put("url", "${server.url("/audio/ios_producer_stream.m4a")}")
                                                .put("mimeType", "audio/mp4; codecs=\"mp4a.40.2\"")
                                                .put("itag", 18)
                                                .put("bitrate", 128_000)
                                                .put("contentLength", m4aPayload.size.toString())
                                        )
                                    )
                                )
                            MockResponse().setResponseCode(200).setBody(okJson.toString())
                        }
                    }

                    path.startsWith("/audio/ios_producer_stream.m4a") -> {
                        streamUserAgent = request.getHeader("User-Agent")
                        MockResponse()
                            .setResponseCode(200)
                            .setHeader("Content-Type", "audio/mp4")
                            .setBody(Buffer().write(m4aPayload))
                    }

                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val baseUrl = server.url("").toString().trimEnd('/')
        val innerTube = InnerTubeClient(okHttpClient, "$baseUrl/ytm", "$baseUrl/yt")
        val streams = innerTube.resolvePlayerStreams("vid_test_92")

        assertEquals(4, seenPlayerHeaders.size)
        assertEquals(listOf("67", "67", "75", "92"), seenPlayerHeaders.map { it["clientNameId"] })
        assertEquals("https://music.youtube.com", seenPlayerHeaders[0]["origin"])
        assertEquals("https://music.youtube.com/", seenPlayerHeaders[0]["referer"])
        assertEquals("https://www.youtube.com", seenPlayerHeaders[2]["origin"])
        assertEquals("https://www.youtube.com/tv", seenPlayerHeaders[2]["referer"])
        assertNull("IOS_PRODUCER must not send Origin header", seenPlayerHeaders[3]["origin"])
        assertNull("IOS_PRODUCER must not send Referer header", seenPlayerHeaders[3]["referer"])

        assertEquals(3, innerTube.lastProfileDiagnostics.size)
        assertTrue(innerTube.lastProfileDiagnostics.all { it.contains("LOGIN_REQUIRED") })
        assertEquals(1, streams.size)
        assertEquals(InnerTubeClientProfile.IOS_PRODUCER.userAgent, streams.first().userAgent)

        // AudioStreamExtractor must forward the matching IOS_PRODUCER User-Agent on stream download
        val extractor = AudioStreamExtractor(okHttpClient, innerTube)
        val outDir = tempFolder.newFolder("ua_check")
        val download = extractor.downloadBestStream(
            videoId = null,
            query = "test",
            title = "test",
            artist = "test",
            fallbackDirectStreams = streams,
            outputDir = outDir
        )
        assertTrue(download is io.github.ahmadzmvd.catchapp.music.StreamDownloadResult.Success)
        assertEquals(InnerTubeClientProfile.IOS_PRODUCER.userAgent, streamUserAgent)
    }

    @Test
    fun `TC-P2-43 BUG-06 AudioRemuxer catches RemuxBackend exceptions and deletes partial output cleanly`() {
        val workDir = tempFolder.newFolder("remux_exc")
        val videoMp4 = File(workDir, "itag18.mp4").apply { writeBytes(buildMinimalM4aBytes()) }

        val throwingBackend = object : RemuxBackend {
            override fun remuxAacToM4a(inputFile: File, outputFile: File): Boolean {
                outputFile.writeBytes(byteArrayOf(0x00, 0x01, 0x02))
                throw IllegalStateException("Simulated MediaMuxer stop() failure")
            }
        }

        val remuxer = AudioRemuxer(throwingBackend)
        val result = remuxer.prepareTelegramAudio(videoMp4, "video/mp4", workDir)
        assertTrue("Throwing RemuxBackend must map to RemuxResult.Failed", result is RemuxResult.Failed)
        assertFalse(
            "Partial remuxed_track.m4a must be deleted after backend exception",
            File(workDir, "remuxed_track.m4a").exists()
        )
    }

    @Test
    fun `TC-P2-44 BUG-07 OkHttpCoroutines cancels in-flight MetadataResolver and AudioStreamExtractor calls immediately and deletes partial temp files`() = runBlocking {
        val slowBody = ByteArray(64 * 1024) { 0x33 }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/itunes/search") -> MockResponse()
                        .setResponseCode(200)
                        .setHeadersDelay(3, TimeUnit.SECONDS)
                        .setBody("""{"results":[]}""")

                    path.startsWith("/deezer/search") -> MockResponse()
                        .setResponseCode(200)
                        .setHeadersDelay(3, TimeUnit.SECONDS)
                        .setBody("""{"data":[]}""")

                    path.startsWith("/stream_slow") -> MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "audio/mp4")
                        .setBody(Buffer().write(slowBody))
                        .throttleBody(8192, 500, TimeUnit.MILLISECONDS)

                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val baseUrl = server.url("").toString().trimEnd('/')
        val innerTube = InnerTubeClient(okHttpClient, "$baseUrl/ytm", "$baseUrl/yt")

        // 1. MetadataResolver cancels in-flight calls promptly on coroutine cancellation
        val resolver = MetadataResolver(okHttpClient, innerTube, "$baseUrl/itunes", "$baseUrl/deezer", perSourceTimeoutMs = 10_000L)
        val t0 = System.currentTimeMillis()
        val metaJob = async {
            resolver.resolveCandidates("Slow Track", "Slow Artist")
        }
        delay(80L)
        metaJob.cancel()
        var metaCancelled = false
        try {
            metaJob.await()
        } catch (_: CancellationException) {
            metaCancelled = true
        }
        val metaElapsedMs = System.currentTimeMillis() - t0
        assertTrue("MetadataResolver must honor cooperative cancellation", metaCancelled)
        assertTrue("MetadataResolver cancellation took too long (${metaElapsedMs}ms)", metaElapsedMs < 2_500L)

        // 2. AudioStreamExtractor cancels mid-stream download promptly and cleans up partial temp file
        val extractor = AudioStreamExtractor(okHttpClient, innerTube)
        val outDir = tempFolder.newFolder("cancel_stream")
        val t1 = System.currentTimeMillis()
        val dlJob = async {
            extractor.downloadBestStream(
                videoId = null,
                query = "slow",
                title = "slow",
                artist = "slow",
                fallbackDirectStreams = listOf(
                    AudioStreamCandidate(
                        url = "$baseUrl/stream_slow",
                        mimeType = "audio/mp4",
                        itag = 140,
                        bitrateBps = 128_000,
                        sourceProfile = "WEB_REMIX"
                    )
                ),
                outputDir = outDir
            )
        }
        delay(120L)
        dlJob.cancel()
        var dlCancelled = false
        try {
            dlJob.await()
        } catch (_: CancellationException) {
            dlCancelled = true
        }
        val dlElapsedMs = System.currentTimeMillis() - t1
        assertTrue("AudioStreamExtractor must honor cooperative cancellation", dlCancelled)
        assertTrue("Stream download cancellation took too long (${dlElapsedMs}ms)", dlElapsedMs < 2_500L)
        assertEquals(
            "Cancelled stream download must delete partial temp files",
            0,
            outDir.listFiles()?.size ?: 0
        )
    }
}
