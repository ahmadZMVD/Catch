package io.github.ahmadzmvd.catchapp

import android.graphics.Bitmap
import android.graphics.BitmapFactory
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
import io.github.ahmadzmvd.catchapp.music.StreamDownloadResult
import io.github.ahmadzmvd.catchapp.music.ThumbnailProcessor
import io.github.ahmadzmvd.catchapp.telegram.DeliverCheckRequest
import io.github.ahmadzmvd.catchapp.telegram.RelayDeliveryResponse
import io.github.ahmadzmvd.catchapp.telegram.ResolvedTrackMetadata
import io.github.ahmadzmvd.catchapp.telegram.TelegramRelayClient
import kotlinx.coroutines.runBlocking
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
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class AudioPipelineAndRelayTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var okHttpClient: OkHttpClient
    private lateinit var wireContracts: JSONObject

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        okHttpClient = OkHttpClient.Builder().build()

        val contractStream = checkNotNull(
            javaClass.classLoader?.getResourceAsStream("wire_contracts.json")
        ) { "Missing test resource wire_contracts.json" }
        wireContracts = JSONObject(contractStream.bufferedReader(Charsets.UTF_8).use { it.readText() })
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun buildMinimalM4aBytes(): ByteArray {
        val out = ByteArrayOutputStream()
        // ISO BMFF ftyp box: size=24, "ftyp", "M4A ", version=0, "M4A ", "isom"
        out.write(byteArrayOf(0, 0, 0, 24))
        out.write("ftypM4A ".toByteArray(Charsets.US_ASCII))
        out.write(byteArrayOf(0, 0, 0, 0))
        out.write("M4A isom".toByteArray(Charsets.US_ASCII))
        // Dummy mdat payload
        out.write(byteArrayOf(0, 0, 0, 16))
        out.write("mdat12345678".toByteArray(Charsets.US_ASCII))
        return out.toByteArray()
    }

    private fun buildMinimalMp3Bytes(): ByteArray {
        val header = byteArrayOf(0x49, 0x44, 0x33, 0x03, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00)
        val frame = ByteArray(64) { 0x55 }
        return header + frame
    }

    private fun buildTestPngBytes(width: Int, height: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(0xFF336699.toInt())
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        bitmap.recycle()
        return out.toByteArray()
    }

    @Test
    fun `TC-P2-16 MetadataResolver queries iTunes and Deezer in parallel, upgrades art to 600px, cascades Persian to WEB_REMIX, and restricts InnerTube profiles`() = runBlocking {
        // Verify InnerTubeClientProfile contains ONLY the 4 Dec 2026 working clients in order
        assertEquals(
            listOf("WEB_REMIX_SABR", "WEB_REMIX", "TVHTML5_SIMPLY", "IOS_PRODUCER"),
            InnerTubeClientProfile.entries.map { it.name }
        )

        var ytMusicCalledForEnglish = false
        var ytMusicCalledForPersian = false

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/itunes/search") -> {
                        val term = request.requestUrl?.queryParameter("term").orEmpty()
                        if (term.contains("Midnight City")) {
                            val json = JSONObject().put(
                                "results",
                                JSONArray().put(
                                    JSONObject()
                                        .put("trackId", 101L)
                                        .put("trackName", "Midnight City")
                                        .put("artistName", "M83")
                                        .put("trackTimeMillis", 244_000L)
                                        .put("artworkUrl100", "https://img.example.com/100x100bb.jpg")
                                        .put("previewUrl", "https://audio.example.com/preview.m4a")
                                )
                            )
                            MockResponse().setResponseCode(200).setBody(json.toString())
                        } else {
                            MockResponse().setResponseCode(200).setBody("""{"results":[]}""")
                        }
                    }

                    path.startsWith("/deezer/search") -> {
                        val q = request.requestUrl?.queryParameter("q").orEmpty()
                        if (q.contains("Midnight City")) {
                            val json = JSONObject().put(
                                "data",
                                JSONArray().put(
                                    JSONObject()
                                        .put("id", 202L)
                                        .put("title", "Midnight City")
                                        .put("duration", 244)
                                        .put("isrc", "FR9W11112345")
                                        .put("artist", JSONObject().put("name", "M83"))
                                        .put("album", JSONObject().put("cover_xl", "https://cdn.example.com/1000x1000.jpg"))
                                )
                            )
                            MockResponse().setResponseCode(200).setBody(json.toString())
                        } else {
                            MockResponse().setResponseCode(200).setBody("""{"data":[]}""")
                        }
                    }

                    path.startsWith("/ytmusic/youtubei/v1/search") -> {
                        val body = request.body.readUtf8()
                        if (body.contains("Midnight City")) {
                            ytMusicCalledForEnglish = true
                        } else {
                            ytMusicCalledForPersian = true
                        }
                        val json = JSONObject().put(
                            "items",
                            JSONArray().put(
                                JSONObject()
                                    .put("videoId", "vid_persian_01")
                                    .put("title", "\u06AF\u0648\u0647\u0631 \u06A9\u0645\u06CC\u0627\u0628")
                                    .put("artist", "\u0645\u062D\u0633\u0646 \u0686\u0627\u0648\u0634\u06CC")
                                    .put("durationSec", 231)
                                    .put("artworkUrl", "https://yt.example.com/art.jpg")
                            )
                        )
                        MockResponse().setResponseCode(200).setBody(json.toString())
                    }

                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val baseUrl = server.url("").toString().trimEnd('/')
        val innerTube = InnerTubeClient(
            okHttpClient = okHttpClient,
            musicBaseUrl = "$baseUrl/ytmusic",
            youtubeBaseUrl = "$baseUrl/yt"
        )
        val resolver = MetadataResolver(
            okHttpClient = okHttpClient,
            innerTubeClient = innerTube,
            itunesBaseUrl = "$baseUrl/itunes",
            deezerBaseUrl = "$baseUrl/deezer",
            perSourceTimeoutMs = 3_000L
        )

        val enResults = resolver.resolveCandidates("Midnight City", "M83")
        assertEquals(2, enResults.size)
        val itunesItem = enResults.first { it.source == MetadataResolver.SOURCE_ITUNES }
        assertEquals("https://img.example.com/600x600bb.jpg", itunesItem.artworkUrl)
        assertEquals(244, itunesItem.durationSec)
        val deezerItem = enResults.first { it.source == MetadataResolver.SOURCE_DEEZER }
        assertEquals("FR9W11112345", deezerItem.isrc)
        assertEquals("https://cdn.example.com/1000x1000.jpg", deezerItem.artworkUrl)
        assertFalse("English hit should not require YT Music fallback", ytMusicCalledForEnglish)

        val faResults = resolver.resolveCandidates(
            songTitle = "\u06AF\u0648\u0647\u0631 \u06A9\u0645\u06CC\u0627\u0628",
            artistName = "\u0645\u062D\u0633\u0646 \u0686\u0627\u0648\u0634\u06CC"
        )
        assertTrue("Persian script query must cascade to YT Music WEB_REMIX", ytMusicCalledForPersian)
        assertEquals(1, faResults.size)
        assertEquals("vid_persian_01", faResults.first().candidateId)
    }

    @Test
    fun `TC-P2-17 AudioStreamExtractor enforces 48 MiB pre-download guard, falls back to smaller AAC stream, and cleans temp files when live stream exceeds limit`() = runBlocking {
        val m4aPayload = buildMinimalM4aBytes()
        val bigPayload = ByteArray(2_048) { 0x41 }

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/stream_huge_header" -> MockResponse()
                        .setResponseCode(200)
                        .setBody("should_never_download")
                        .setHeader("Content-Type", "audio/mp4")
                        .setHeader("Content-Length", (AudioStreamExtractor.MAX_TELEGRAM_AUDIO_BYTES + 4096L).toString())

                    "/stream_small_aac" -> MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "audio/mp4")
                        .setBody(Buffer().write(m4aPayload))

                    "/stream_chunked_overflow" -> MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "audio/mp4")
                        .setChunkedBody(Buffer().write(bigPayload), 256)

                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val baseUrl = server.url("").toString().trimEnd('/')
        val innerTube = InnerTubeClient(okHttpClient = okHttpClient)
        val outDir1 = tempFolder.newFolder("extract_fallback")
        val extractor = AudioStreamExtractor(
            okHttpClient = okHttpClient,
            innerTubeClient = innerTube,
            maxAudioBytes = AudioStreamExtractor.MAX_TELEGRAM_AUDIO_BYTES
        )

        // 1. Oversized high-bitrate stream falls back cleanly to smaller AAC stream
        val fallbackResult = extractor.downloadBestStream(
            videoId = null,
            query = "M83 Midnight City",
            title = "Midnight City",
            artist = "M83",
            fallbackDirectStreams = listOf(
                AudioStreamCandidate(
                    url = "$baseUrl/stream_huge_header",
                    mimeType = "audio/mp4; codecs=\"mp4a.40.2\"",
                    itag = 140,
                    bitrateBps = 256_000,
                    contentLengthBytes = null,
                    sourceProfile = "WEB_REMIX"
                ),
                AudioStreamCandidate(
                    url = "$baseUrl/stream_small_aac",
                    mimeType = "audio/mp4; codecs=\"mp4a.40.2\"",
                    itag = 140,
                    bitrateBps = 128_000,
                    contentLengthBytes = m4aPayload.size.toLong(),
                    sourceProfile = "WEB_REMIX"
                )
            ),
            outputDir = outDir1
        )
        assertTrue("Expected fallback to smaller AAC stream, got $fallbackResult", fallbackResult is StreamDownloadResult.Success)
        val ok = fallbackResult as StreamDownloadResult.Success
        assertEquals(m4aPayload.size.toLong(), ok.byteCount)
        assertTrue(ok.file.exists())

        // 2. Live running-byte counter aborts chunked overflow and deletes partial temp file
        val outDir2 = tempFolder.newFolder("extract_overflow")
        val strictExtractor = AudioStreamExtractor(
            okHttpClient = okHttpClient,
            innerTubeClient = innerTube,
            maxAudioBytes = 512L
        )
        val overflowResult = strictExtractor.downloadBestStream(
            videoId = null,
            query = "Long Mix",
            title = "Long Mix",
            artist = "DJ",
            fallbackDirectStreams = listOf(
                AudioStreamCandidate(
                    url = "$baseUrl/stream_chunked_overflow",
                    mimeType = "audio/mp4",
                    itag = 140,
                    bitrateBps = 128_000,
                    contentLengthBytes = null,
                    sourceProfile = "WEB_REMIX"
                )
            ),
            outputDir = outDir2
        )
        assertTrue("Expected PayloadTooLarge, got $overflowResult", overflowResult is StreamDownloadResult.PayloadTooLarge)
        assertEquals(
            AudioStreamExtractor.OVERSIZED_TRACK_ERROR,
            (overflowResult as StreamDownloadResult.PayloadTooLarge).reason
        )
        assertEquals(
            "Partial temp file must be deleted on overflow",
            0,
            outDir2.listFiles()?.size ?: 0
        )
    }

    @Test
    fun `TC-P2-18 AudioRemuxer fast-paths MP3 and M4A, rejects Opus cleanly, delegates video MP4 to backend, and ThumbnailProcessor scales under 320px and 200KB`() = runBlocking {
        val workDir = tempFolder.newFolder("remux_work")
        var backendInvocations = 0
        val fakeBackend = object : RemuxBackend {
            override fun remuxAacToM4a(inputFile: File, outputFile: File): Boolean {
                backendInvocations += 1
                outputFile.writeBytes(buildMinimalM4aBytes())
                return true
            }
        }
        val remuxer = AudioRemuxer(fakeBackend)

        // 1. MP3 fast-path
        val mp3File = File(workDir, "in.mp3").apply { writeBytes(buildMinimalMp3Bytes()) }
        val mp3Res = remuxer.prepareTelegramAudio(mp3File, "audio/mpeg", workDir)
        assertTrue(mp3Res is RemuxResult.Success)
        assertEquals("audio/mpeg", (mp3Res as RemuxResult.Success).mimeType)
        assertFalse(mp3Res.remuxed)
        assertEquals(0, backendInvocations)

        // 2. Audio-only M4A fast-path
        val m4aFile = File(workDir, "in.m4a").apply { writeBytes(buildMinimalM4aBytes()) }
        val m4aRes = remuxer.prepareTelegramAudio(m4aFile, "audio/mp4", workDir)
        assertTrue(m4aRes is RemuxResult.Success)
        assertEquals("audio/mp4", (m4aRes as RemuxResult.Success).mimeType)
        assertFalse(m4aRes.remuxed)
        assertEquals(0, backendInvocations)

        // 3. Opus/WebM rejection
        val webmFile = File(workDir, "in.webm").apply {
            writeBytes(byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte(), 0x01, 0x02))
        }
        val opusRes = remuxer.prepareTelegramAudio(webmFile, "audio/webm; codecs=\"opus\"", workDir)
        assertTrue("Opus/WebM must be rejected cleanly", opusRes is RemuxResult.Failed)
        assertEquals(0, backendInvocations)

        // 4. Video-wrapped MP4 (itag 18) delegates to RemuxBackend
        val mp4VideoFile = File(workDir, "itag18.mp4").apply { writeBytes(buildMinimalM4aBytes()) }
        val remuxedRes = remuxer.prepareTelegramAudio(mp4VideoFile, "video/mp4", workDir)
        assertTrue(remuxedRes is RemuxResult.Success)
        assertTrue((remuxedRes as RemuxResult.Success).remuxed)
        assertEquals(1, backendInvocations)

        // 5. ThumbnailProcessor downscales 800x600 -> <= 320x320 JPEG < 200KB and fails safe on corrupt bytes
        val thumbProcessor = ThumbnailProcessor(okHttpClient)
        val pngBytes = buildTestPngBytes(800, 600)
        val processed = thumbProcessor.processThumbnailBytes(pngBytes)
        assertNotNull("Valid PNG must produce scaled JPEG thumbnail", processed)
        assertTrue("Thumbnail must be < 200_000 bytes", processed!!.size < ThumbnailProcessor.MAX_JPEG_BYTES)

        val decodedOut = BitmapFactory.decodeByteArray(processed, 0, processed.size)
        assertNotNull(decodedOut)
        assertTrue("Scaled width (${decodedOut.width}) must be <= 320", decodedOut.width <= 320)
        assertTrue("Scaled height (${decodedOut.height}) must be <= 320", decodedOut.height <= 320)
        decodedOut.recycle()

        assertNull("Corrupt artwork bytes must return null safely", thumbProcessor.processThumbnailBytes(byteArrayOf(1, 2, 3, 4)))
    }

    @Test
    fun `TC-P2-19 TelegramRelayClient matches wire_contracts json across deliver-check, deliver-upload, and Own-Bot upload_document mode`() = runBlocking {
        val endpoints = wireContracts.getJSONObject("endpoints")
        val checkCases = endpoints.getJSONObject("deliver_check").getJSONObject("cases")
        val uploadCases = endpoints.getJSONObject("deliver_upload").getJSONObject("cases")

        val baseUrl = server.url("").toString().trimEnd('/')
        val client = TelegramRelayClient(
            okHttpClient = okHttpClient,
            telegramApiBaseUrl = baseUrl,
            allowInsecureLocalhostForTest = true
        )
        val checkReq = DeliverCheckRequest(
            trackKey = "1111222233334444555566667777888899990000aaaabbbbccccddddeeeeffff",
            idempotencyKey = "01234567:42:1765929600",
            title = "Midnight City",
            performer = "M83",
            durationSec = 244
        )
        val token = "dev_tok_0123456789abcdef0123456789abcdef"

        // 1. deliver-check HIT, DEDUPED, MISS, 401, 403, 429
        fun enqueueContract(caseObj: JSONObject) {
            val resp = MockResponse()
                .setResponseCode(caseObj.getInt("status"))
                .setHeader("Content-Type", "application/json")
                .setBody(caseObj.getJSONObject("response").toString())
            if (caseObj.has("response_headers")) {
                val headers = caseObj.getJSONObject("response_headers")
                val keys = headers.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    resp.setHeader(k, headers.getString(k))
                }
            }
            server.enqueue(resp)
        }

        enqueueContract(checkCases.getJSONObject("HIT"))
        val hit = client.deliverCheck(baseUrl, token, checkReq)
        assertTrue(hit is RelayDeliveryResponse.Delivered && hit.cacheHit && !hit.deduped && hit.messageId == 1001L)
        val hitReq = server.takeRequest()
        assertEquals("Bearer $token", hitReq.getHeader("Authorization"))

        enqueueContract(checkCases.getJSONObject("DEDUPED"))
        val deduped = client.deliverCheck(baseUrl, token, checkReq)
        assertTrue(deduped is RelayDeliveryResponse.Delivered && deduped.deduped)
        server.takeRequest()

        enqueueContract(checkCases.getJSONObject("MISS"))
        assertEquals(RelayDeliveryResponse.CacheMiss, client.deliverCheck(baseUrl, token, checkReq))
        server.takeRequest()

        enqueueContract(checkCases.getJSONObject("UNAUTHORIZED"))
        assertTrue(client.deliverCheck(baseUrl, token, checkReq) is RelayDeliveryResponse.Unauthorized)
        server.takeRequest()

        enqueueContract(checkCases.getJSONObject("BOT_BLOCKED"))
        assertTrue(client.deliverCheck(baseUrl, token, checkReq) is RelayDeliveryResponse.BotBlocked)
        server.takeRequest()

        enqueueContract(checkCases.getJSONObject("RATE_LIMITED"))
        val rl = client.deliverCheck(baseUrl, token, checkReq)
        assertTrue(rl is RelayDeliveryResponse.RateLimited && rl.retryAfterSec == 12L)
        server.takeRequest()

        // 2. deliver-upload DELIVERED + 413 PAYLOAD_TOO_LARGE
        val audioFile = File(tempFolder.newFolder("upload"), "track.m4a").apply {
            writeBytes(buildMinimalM4aBytes())
        }
        val meta = ResolvedTrackMetadata(
            title = "Midnight City",
            artist = "M83",
            durationSec = 244,
            source = "itunes"
        )
        val thumb = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())

        enqueueContract(uploadCases.getJSONObject("DELIVERED"))
        val uploaded = client.deliverUpload(
            relayBaseUrl = baseUrl,
            deviceToken = token,
            trackKey = checkReq.trackKey,
            idempotencyKey = checkReq.idempotencyKey,
            audioFile = audioFile,
            mimeType = "audio/mp4",
            metadata = meta,
            thumbnailJpeg = thumb
        )
        assertTrue(uploaded is RelayDeliveryResponse.Delivered && !uploaded.cacheHit && uploaded.messageId == 1002L)
        val upReq = server.takeRequest()
        assertEquals("/api/deliver-upload", upReq.path)
        assertEquals("Bearer $token", upReq.getHeader("Authorization"))
        assertEquals(checkReq.trackKey, upReq.getHeader("X-Track-Key"))
        assertEquals(checkReq.idempotencyKey, upReq.getHeader("X-Idempotency-Key"))
        assertEquals("Midnight%20City", upReq.getHeader("X-Track-Title"))
        assertEquals("M83", upReq.getHeader("X-Track-Performer"))
        assertEquals("244", upReq.getHeader("X-Track-Duration"))
        assertEquals("true", upReq.getHeader("X-Has-Thumbnail"))
        val upBody = upReq.body.readUtf8()
        assertTrue(upBody.contains("name=\"audio\""))
        assertTrue(upBody.contains("name=\"thumb\""))

        enqueueContract(uploadCases.getJSONObject("PAYLOAD_TOO_LARGE"))
        val tooLarge = client.deliverUpload(
            relayBaseUrl = baseUrl,
            deviceToken = token,
            trackKey = checkReq.trackKey,
            idempotencyKey = checkReq.idempotencyKey,
            audioFile = audioFile,
            mimeType = "audio/mp4",
            metadata = meta,
            thumbnailJpeg = null
        )
        assertTrue(tooLarge is RelayDeliveryResponse.PayloadTooLarge)
        server.takeRequest()

        // 3. Own-Bot direct mode sends upload_document and attach://thumb
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true,"result":true}"""))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"ok":true,"result":{"message_id":777,"audio":{"file_id":"OWN_FILE_1"}}}"""
            )
        )
        val ownBotRes = client.deliverDirectlyViaOwnBot(
            botToken = "12345:AAH_TEST",
            chatId = "987654321",
            audioFile = audioFile,
            mimeType = "audio/mp4",
            metadata = meta,
            thumbnailJpeg = thumb
        )
        assertTrue(ownBotRes is RelayDeliveryResponse.Delivered && ownBotRes.messageId == 777L)
        val actionReq = server.takeRequest()
        assertEquals("/bot12345:AAH_TEST/sendChatAction", actionReq.path)
        val actionJson = JSONObject(actionReq.body.readUtf8())
        assertEquals("upload_document", actionJson.getString("action"))

        val sendReq = server.takeRequest()
        assertEquals("/bot12345:AAH_TEST/sendAudio", sendReq.path)
        val sendBody = sendReq.body.readUtf8()
        assertTrue(sendBody.contains("attach://thumb"))
        assertTrue(sendBody.contains("name=\"audio\""))
        assertTrue(sendBody.contains("name=\"thumb\""))
    }

    @Test
    fun `TC-P2-20 AudioAcquisitionEngine executes Cache HIT fast-path, Cache MISS full pipeline with temp cleanup, and anti-remix NO_MATCH abstention`() = runBlocking {
        val m4aPayload = buildMinimalM4aBytes()
        val pngPayload = buildTestPngBytes(600, 600)

        var mode = "STUDIO"
        var previewUrlRequestCount = 0
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/itunes/search") -> {
                        val trackName = if (mode == "STUDIO") "Midnight City" else "Midnight City (Slowed + Reverb Remix)"
                        val json = JSONObject().put(
                            "results",
                            JSONArray().put(
                                JSONObject()
                                    .put("trackId", 500L)
                                    .put("trackName", trackName)
                                    .put("artistName", "M83")
                                    .put("trackTimeMillis", 244_000L)
                                    .put("artworkUrl100", "${server.url("/art/100x100bb.png")}")
                                    .put("previewUrl", "${server.url("/audio/midnight.m4a")}")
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
                                    .put("videoId", "vid_midnight_full")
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
                                            .put("url", "${server.url("/audio/yt_full_midnight.m4a")}")
                                            .put("mimeType", "audio/mp4; codecs=\"mp4a.40.2\"")
                                            .put("itag", 140)
                                            .put("bitrate", 128_000)
                                            .put("contentLength", m4aPayload.size.toString())
                                    )
                                )
                            )
                        MockResponse().setResponseCode(200).setBody(json.toString())
                    }

                    path.startsWith("/audio/midnight.m4a") -> {
                        previewUrlRequestCount += 1
                        MockResponse()
                            .setResponseCode(200)
                            .setHeader("Content-Type", "audio/mp4")
                            .setBody(Buffer().write(m4aPayload))
                    }

                    path.startsWith("/audio/yt_full_midnight.m4a") -> MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "audio/mp4")
                        .setBody(Buffer().write(m4aPayload))

                    path.startsWith("/art/") -> MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "image/png")
                        .setBody(Buffer().write(pngPayload))

                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val baseUrl = server.url("").toString().trimEnd('/')
        val cacheDir = tempFolder.newFolder("engine_cache")
        val innerTube = InnerTubeClient(okHttpClient = okHttpClient, musicBaseUrl = "$baseUrl/ytm", youtubeBaseUrl = "$baseUrl/yt")
        val metadataResolver = MetadataResolver(
            okHttpClient = okHttpClient,
            innerTubeClient = innerTube,
            itunesBaseUrl = "$baseUrl/itunes",
            deezerBaseUrl = "$baseUrl/deezer"
        )
        val extractor = AudioStreamExtractor(okHttpClient, innerTube)
        val remuxer = AudioRemuxer()
        val thumbProcessor = ThumbnailProcessor(okHttpClient)

        // 1. Cache HIT fast-path
        val hitSink = object : AudioDeliverySink {
            override suspend fun tryCacheFastPath(
                trackKey: String,
                idempotencyKey: String,
                title: String,
                performer: String,
                durationSec: Int?
            ): SinkResult = SinkResult.Delivered(cacheHit = true, messageId = 10L)

            override suspend fun deliverAudioFile(
                trackKey: String,
                idempotencyKey: String,
                audioFile: File,
                mimeType: String,
                metadata: ResolvedTrackMetadata,
                thumbnailJpeg: ByteArray?,
                onProgress: ((Int) -> Unit)?
            ): SinkResult = error("deliverAudioFile must not be called on cache hit")
        }
        val hitEngine = AudioAcquisitionEngine(metadataResolver, extractor, remuxer, thumbProcessor, hitSink, cacheDir)
        val hitStages = mutableListOf<AcquisitionStage>()
        val hitOutcome = hitEngine.acquireAndDeliver(
            AcquisitionRequest(1L, "Midnight City - M83", "Midnight City", "M83", "idem:1"),
            onStageChanged = { hitStages.add(it) }
        )
        assertTrue(hitOutcome is AcquisitionOutcome.Delivered && hitOutcome.cacheHit)
        assertEquals(listOf(AcquisitionStage.CheckingCache, AcquisitionStage.Completed), hitStages)

        var checks = 0
        val secondFailure = object : AudioDeliverySink by hitSink {
            override suspend fun tryCacheFastPath(
                trackKey: String, idempotencyKey: String, title: String, performer: String, durationSec: Int?
            ): SinkResult = if (++checks == 1) SinkResult.CacheMiss else SinkResult.Failed("Storage unavailable", true)
        }
        val canonicalResult = AudioAcquisitionEngine(metadataResolver, extractor, remuxer, thumbProcessor,
            secondFailure, cacheDir).acquireAndDeliver(
            AcquisitionRequest(5L, "M83 - Midnight City", "Midnight City", "", "idem:5")
        )
        assertEquals(2, checks)
        assertEquals(AcquisitionOutcome.Failed("Storage unavailable", true), canonicalResult)

        // 2. Cache MISS full pipeline with temp directory cleanup
        var uploadedThumbSize = 0
        var uploadedAudioSize = 0L
        val missSink = object : AudioDeliverySink {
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
                uploadedAudioSize = audioFile.length()
                uploadedThumbSize = thumbnailJpeg?.size ?: 0
                return SinkResult.Delivered(cacheHit = false, messageId = 20L, fileId = "FILE_20")
            }
        }
        val missEngine = AudioAcquisitionEngine(metadataResolver, extractor, remuxer, thumbProcessor, missSink, cacheDir)
        val missStages = mutableListOf<AcquisitionStage>()
        val missOutcome = missEngine.acquireAndDeliver(
            AcquisitionRequest(2L, "Midnight City - M83", "Midnight City", "M83", "idem:2"),
            onStageChanged = { missStages.add(it) }
        )
        assertTrue("Expected Delivered on cache miss, got $missOutcome", missOutcome is AcquisitionOutcome.Delivered)
        assertEquals("previewUrl must NEVER be requested (BUG-04)", 0, previewUrlRequestCount)
        assertEquals(m4aPayload.size.toLong(), uploadedAudioSize)
        assertTrue("Thumbnail JPEG should have been produced", uploadedThumbSize in 1 until 200_000)
        assertTrue(missStages.contains(AcquisitionStage.CheckingCache))
        assertTrue(missStages.contains(AcquisitionStage.SearchingMetadata))
        assertTrue(missStages.contains(AcquisitionStage.MatchingCandidate))
        assertTrue(missStages.any { it is AcquisitionStage.Downloading })
        assertTrue(missStages.contains(AcquisitionStage.Remuxing))
        assertTrue(missStages.any { it is AcquisitionStage.Uploading })
        assertEquals(AcquisitionStage.Completed, missStages.last())

        val tmpRoot = File(cacheDir, AudioAcquisitionEngine.TEMP_SUBDIR_NAME)
        val remainingTmp = tmpRoot.listFiles().orEmpty()
        assertEquals("cacheDir/catch_audio_tmp must be cleaned up in finally", 0, remainingTmp.size)

        // 3. Anti-remix NO_MATCH abstention
        mode = "REMIX_ONLY"
        val noMatchStages = mutableListOf<AcquisitionStage>()
        val noMatchOutcome = missEngine.acquireAndDeliver(
            AcquisitionRequest(3L, "Midnight City - M83", "Midnight City", "M83", "idem:3"),
            onStageChanged = { noMatchStages.add(it) }
        )
        assertTrue("Remix-only candidates must abstain with NoMatch, got $noMatchOutcome", noMatchOutcome is AcquisitionOutcome.NoMatch)
        val lastStage = noMatchStages.last()
        assertTrue(lastStage is AcquisitionStage.Failed && lastStage.noMatch && !lastStage.retryable)
    }
}
