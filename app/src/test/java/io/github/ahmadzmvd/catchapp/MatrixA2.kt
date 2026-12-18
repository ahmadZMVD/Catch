package io.github.ahmadzmvd.catchapp

import android.content.Context
import android.content.ContextWrapper
import android.provider.MediaStore.Audio.Media
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.room.Room
import io.github.ahmadzmvd.catchapp.data.local.AppDatabase
import io.github.ahmadzmvd.catchapp.data.local.CapturedSongEntity
import io.github.ahmadzmvd.catchapp.data.preferences.UserPreferencesRepository
import io.github.ahmadzmvd.catchapp.music.*
import io.github.ahmadzmvd.catchapp.security.EncryptedSecretStore
import io.github.ahmadzmvd.catchapp.security.SecretCipher
import io.github.ahmadzmvd.catchapp.telegram.ResolvedTrackMetadata
import io.github.ahmadzmvd.catchapp.telegram.TelegramRelayClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import okio.ByteString.Companion.toByteString
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.createTempDirectory

private enum class Stream { M4A, MP3, FALLBACK, WEBM, OVERSIZE }
private enum class Fault { NONE, CACHE, NETWORK, SINK, CANCEL }

private class AudioScenario(
    val base: String,
    val title: String,
    val stream: Stream,
    val fault: Fault
) : Dispatcher() {
    val paths = CopyOnWriteArrayList<String>()
    val profiles = CopyOnWriteArrayList<String>()
    @Volatile var sentFullAudio = false
    private val mime = when (stream) {
        Stream.MP3 -> "audio/mpeg"
        Stream.WEBM -> "audio/webm"
        else -> "audio/mp4"
    }
    val payload = when (stream) {
        Stream.MP3 -> "ID3".toByteArray()
        Stream.WEBM -> byteArrayOf(0x1a, 0x45, -33, -93)
        else -> "\u0000\u0000\u0000\u0018ftypM4A ".toByteArray()
    } + ByteArray(4096) { (it * 31).toByte() }

    override fun dispatch(request: RecordedRequest): MockResponse {
        val path = request.path.orEmpty().substringBefore('?')
        paths.add(path)
        fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
        return when {
            path == "/itunes/search" -> json(
                """{"results":[{"trackName":"$title","artistName":"Singer","trackTimeMillis":180000,"previewUrl":"$base/preview"}]}"""
            )
            path == "/deezer/search" -> json("""{"data":[]}""")
            path == "/ytm/youtubei/v1/search" -> json(
                """{"items":[{"videoId":"v1234567890","title":"$title","artist":"Singer","durationSec":180}]}"""
            )
            path == "/yt/youtubei/v1/player" -> {
                profiles.add(request.getHeader("X-YouTube-Client-Name").orEmpty())
                if (stream == Stream.FALLBACK && profiles.size < 4) return MockResponse().setResponseCode(403)
                val length = if (stream == Stream.OVERSIZE) 50_331_649 else payload.size
                val itag = when (stream) {
                    Stream.MP3 -> 0
                    Stream.WEBM -> 251
                    else -> 140
                }
                json("""{"streamingData":{"adaptiveFormats":[{"url":"$base/audio","mimeType":"$mime","itag":$itag,"bitrate":128000,"contentLength":"$length"}]}}""")
            }
            path == "/audio" -> if (fault == Fault.NETWORK) MockResponse().setResponseCode(503)
                else MockResponse().setBody(Buffer().write(payload))
            path == "/api/deliver-check" -> if (fault == Fault.CACHE)
                json("""{"status":"DELIVERED","cache_hit":true,"message_id":91}""")
                else json("""{"status":"MISS"}""")
            path.endsWith("/sendChatAction") -> json("""{"ok":true}""")
            path == "/api/deliver-upload" || path.endsWith("/sendAudio") -> {
                sentFullAudio = request.body.indexOf(payload.toByteString()) >= 0
                when {
                    fault == Fault.SINK -> MockResponse().setResponseCode(401)
                    path.endsWith("/sendAudio") -> json("""{"ok":true,"result":{"message_id":91}}""")
                    else -> json("""{"status":"DELIVERED","message_id":91}""")
                }
            }
            else -> MockResponse().setResponseCode(404)
        }
    }
}

private class AudioPreferences : DataStore<Preferences> {
    override val data = MutableStateFlow(emptyPreferences())
    override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
        transform(data.value).also { data.value = it }
}

internal fun runA2(matrix: MatrixRecorder) {
    val context = RuntimeEnvironment.getApplication()
    val rows = Robolectric.buildContentProvider(AudioRows::class.java).create("media").get()
    val root = createTempDirectory("audio-matrix").toFile()
    val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
    val dao = db.capturedSongDao()
    val store = AudioPreferences()
    val prefs = UserPreferencesRepository(store)
    val secrets = EncryptedSecretStore(store, object : SecretCipher {
        override fun encrypt(plaintext: String) = "test-$plaintext"
        override fun decrypt(ciphertextBase64: String) = ciphertextBase64.removePrefix("test-")
    })
    val server = MockWebServer()
    server.start()
    val base = server.url("").toString().trimEnd('/')
    val http = OkHttpClient.Builder().addInterceptor { chain ->
        check(chain.request().url.host == server.hostName && chain.request().url.port == server.port)
        chain.proceed(chain.request())
    }.build()
    val tube = InnerTubeClient(http, "$base/ytm", "$base/yt")
    val resolver = MetadataResolver(http, tube, "$base/itunes", "$base/deezer")
    val telegram = TelegramRelaySink(TelegramRelayClient(http, base, true), prefs, secrets)
    val tracks = linkedMapOf(
        "studio" to "Midnight City",
        "persian" to "\u0631\u0648\u06cc\u0627",
        "arabic" to "\u0642\u0645\u0631",
        "mixed" to "Moon \u0645\u0627\u0647",
        "remix" to "Midnight City (Remix)",
        "nomatch" to "Morning Breeze"
    )
    try {
        runBlocking {
            prefs.setTelegramRelayBaseUrl(base, true)
            prefs.setTelegramCustomChatId("5678")
            secrets.saveDeviceToken("device-matrix")
            secrets.saveCustomBotToken("bot-matrix")
        }
        var number = 0
        for (local in listOf(false, true)) for ((group, title) in tracks) {
            for (stream in Stream.entries) for (fault in Fault.entries) {
                val serial = ++number
                val sdk = listOf(28, 35, 36)[serial % 3]
                val own = !local && serial % 2 == 0
                val destination = if (local) "local$sdk" else if (own) "own" else "relay"
                val id = "A2-$destination-$group-$stream-$fault"
                matrix.vector(id) {
                    runBlocking {
                        rows.reset()
                        prefs.setTelegramUseOwnBot(own)
                        val noMatch = group == "nomatch"
                        val scenario = AudioScenario(base, if (noMatch) "Other Song (Remix)" else title, stream, fault)
                        server.dispatcher = scenario
                        val work = File(root, id).apply { mkdirs() }
                        val music = File(work, "music")
                        val app = object : ContextWrapper(context) {
                            override fun getApplicationContext(): Context = this
                            override fun getExternalFilesDir(type: String?): File = music
                        }
                        val raw = "Singer - $title"
                        val localSink = LocalMediaStoreSink(LocalAudioStorageAdapter(app, sdk)).forTrack(raw, title, "Singer")
                        val engine = AudioAcquisitionEngine(
                            resolver, AudioStreamExtractor(http, tube), AudioRemuxer(),
                            ThumbnailProcessor(http), if (local) localSink else telegram, work
                        )
                        val before = CapturedSongEntity(
                            serial.toLong(), raw, title, "Singer", isDownloaded = !local,
                            downloadedAtEpochMillis = if (local) null else 13L,
                            telegramDeliveryState = if (local) "QUEUED" else "IDLE"
                        )
                        dao.insertSong(before)
                        if (local && fault == Fault.CACHE) {
                            val tags = TrackMatcher.extractVariantTags(raw)
                            val key = TrackMatcher.buildCanonicalTrackKey("Singer", title, tags)
                            val seed = File(work, "seed.mp3").apply { writeBytes("ID3".toByteArray() + ByteArray(500)) }
                            val result = localSink.deliverAudioFile(
                                key, "seed", seed, "audio/mpeg", ResolvedTrackMetadata(title, "Singer", source = "fixture"), null
                            )
                            expect(result is SinkResult.Delivered, "cache fixture publication")
                        }
                        if (local && fault == Fault.SINK) {
                            if (sdk == 28) music.writeText("directory unavailable") else rows.failPublish = true
                        }
                        val stages = mutableListOf<AcquisitionStage>()
                        val outcome = try {
                            engine.acquireAndDeliver(AcquisitionRequest(before.id, raw, title, "Singer", id, 180)) {
                                stages.add(it)
                                reached(it.javaClass.simpleName)
                                if (it is AcquisitionStage.Downloading && fault == Fault.CANCEL) {
                                    throw CancellationException(id)
                                }
                            }
                        } catch (e: CancellationException) {
                            if (e.message != id) throw e
                            reached("cancel-propagated")
                            null
                        }
                        val cache = fault == Fault.CACHE && !own
                        val playable = !cache && !noMatch && fault != Fault.CANCEL
                        val fetch = playable && stream != Stream.OVERSIZE
                        val send = fetch && stream != Stream.WEBM && fault != Fault.NETWORK
                        val delivered = cache || (send && fault != Fault.SINK)
                        val cancelled = !cache && !noMatch && fault == Fault.CANCEL
                        val classification = when {
                            cache -> outcome is AcquisitionOutcome.Delivered && outcome.cacheHit
                            noMatch -> outcome is AcquisitionOutcome.NoMatch
                            cancelled -> outcome == null
                            stream == Stream.OVERSIZE -> outcome is AcquisitionOutcome.Failed && !outcome.retryable &&
                                outcome.reason == AudioStreamExtractor.OVERSIZED_TRACK_ERROR
                            fault == Fault.NETWORK -> outcome is AcquisitionOutcome.Failed && outcome.retryable
                            stream == Stream.WEBM -> outcome is AcquisitionOutcome.Failed && !outcome.retryable &&
                                outcome.reason.contains("Unsupported", true)
                            fault == Fault.SINK && local -> outcome is AcquisitionOutcome.Failed && outcome.retryable
                            fault == Fault.SINK -> outcome is AcquisitionOutcome.AuthRequired
                            else -> outcome is AcquisitionOutcome.Delivered && !outcome.cacheHit
                        }
                        reached("outcome-" + (outcome?.javaClass?.simpleName ?: "cancel"))
                        expect(classification, "unexpected $outcome")
                        expect(stages.firstOrNull() == AcquisitionStage.CheckingCache, "check first")
                        expect((stages.lastOrNull() == AcquisitionStage.Completed) == delivered, "terminal feedback")
                        expect(("/itunes/search" in scenario.paths) == !cache, "cache short circuit")
                        expect("/preview" !in scenario.paths, "never request preview")
                        expect(("/audio" in scenario.paths) == fetch, "stream byte gate")
                        val expectedProfiles = when {
                            !playable -> emptyList()
                            stream == Stream.FALLBACK -> listOf("67", "67", "75", "92")
                            else -> listOf("67")
                        }
                        expect(scenario.profiles == expectedProfiles, "profile fallback order")
                        val download = stages.filterIsInstance<AcquisitionStage.Downloading>().mapNotNull { it.progressPct }
                        val upload = stages.filterIsInstance<AcquisitionStage.Uploading>().mapNotNull { it.progressPct }
                        expect(download.all { it in 0..100 } && download == download.sorted(), "download monotonic")
                        expect(upload.all { it in 0..100 } && upload == upload.sorted(), "delivery monotonic")
                        expect(upload.isNotEmpty() == send, "only supported streams reach sink")
                        expect(scenario.sentFullAudio == (!local && send), "full audio payload to Telegram only")
                        expect(File(work, "catch_audio_tmp").listFiles().isNullOrEmpty(), "no job leftovers")
                        expect(rows.rows.values.none { it.values.getAsInteger(Media.IS_PENDING) == 1 }, "no pending rows")
                        val files = if (sdk == 28) File(music, "Catch").listFiles().orEmpty().toList()
                            else rows.rows.values.map { it.file }
                        expect(files.size == (if (local && delivered) 1 else 0), "local publication count")
                        if (local && delivered && !cache) {
                            expect(files.single().readBytes().contentEquals(scenario.payload), "exact local audio")
                        }
                        if (outcome is AcquisitionOutcome.Delivered) {
                            if (local) dao.updateDownloadedState(before.id, true, 51L)
                            else dao.updateTelegramDeliveryState(before.id, "DELIVERED", 51L, null)
                        }
                        val after = requireNotNull(dao.getSongById(before.id))
                        expect(after.isDownloaded == (!local || delivered), "download column independence")
                        expect(after.telegramDeliveryState == (if (!local && delivered) "DELIVERED" else before.telegramDeliveryState),
                            "Telegram column independence")
                        expect((after.downloadedAtEpochMillis == 51L) == (local && delivered), "local timestamp")
                        expect((after.telegramDeliveredAtEpochMillis == 51L) == (!local && delivered), "relay timestamp")
                    }
                }
            }
        }
    } finally {
        rows.reset()
        db.close()
        server.shutdown()
        http.connectionPool.evictAll()
        http.dispatcher.executorService.shutdown()
        root.deleteRecursively()
    }
}
