package io.github.ahmadzmvd.catchapp

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import io.github.ahmadzmvd.catchapp.data.preferences.UserPreferencesRepository
import io.github.ahmadzmvd.catchapp.security.EncryptedSecretStore
import io.github.ahmadzmvd.catchapp.security.SecretCipher
import io.github.ahmadzmvd.catchapp.telegram.DeliverCheckRequest
import io.github.ahmadzmvd.catchapp.telegram.PairingOutcome
import io.github.ahmadzmvd.catchapp.telegram.RelayDeliveryResponse
import io.github.ahmadzmvd.catchapp.telegram.ResolvedTrackMetadata
import io.github.ahmadzmvd.catchapp.telegram.TelegramPairingManager
import io.github.ahmadzmvd.catchapp.telegram.TelegramRelayClient
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TelegramRelayContractTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var okHttpClient: OkHttpClient
    private lateinit var dataStore: InMemoryPreferencesDataStore
    private lateinit var prefsRepository: UserPreferencesRepository
    private lateinit var secretStore: EncryptedSecretStore
    private lateinit var pairingManager: TelegramPairingManager
    private lateinit var relayClient: TelegramRelayClient
    private lateinit var wireContracts: JSONObject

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
        server = MockWebServer()
        server.start()
        okHttpClient = OkHttpClient.Builder().build()
        dataStore = InMemoryPreferencesDataStore()
        prefsRepository = UserPreferencesRepository(dataStore)
        secretStore = EncryptedSecretStore(
            dataStore = dataStore,
            cipher = object : SecretCipher {
                override fun encrypt(plaintext: String): String = "ENC:$plaintext"
                override fun decrypt(ciphertextBase64: String): String = ciphertextBase64.removePrefix("ENC:")
            }
        )
        pairingManager = TelegramPairingManager(
            okHttpClient = okHttpClient,
            secretStore = secretStore,
            preferencesRepository = prefsRepository,
            pollIntervalsMs = listOf(10L),
            allowInsecureLocalhostForTest = true
        )
        relayClient = TelegramRelayClient(
            okHttpClient = okHttpClient,
            allowInsecureLocalhostForTest = true
        )

        val stream = checkNotNull(
            javaClass.classLoader?.getResourceAsStream("wire_contracts.json")
        ) { "Missing wire_contracts.json resource" }
        wireContracts = JSONObject(stream.bufferedReader(Charsets.UTF_8).use { it.readText() })
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun enqueueCase(caseObj: JSONObject) {
        val resp = MockResponse()
            .setResponseCode(caseObj.getInt("status"))
            .setHeader("Content-Type", "application/json")
            .setBody(caseObj.getJSONObject("response").toString())
        if (caseObj.has("response_headers")) {
            val headers = caseObj.getJSONObject("response_headers")
            val keys = headers.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                resp.setHeader(key, headers.getString(key))
            }
        }
        server.enqueue(resp)
    }

    private fun buildMinimalM4aFile(): File {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0, 0, 0, 24))
        out.write("ftypM4A ".toByteArray(Charsets.US_ASCII))
        out.write(byteArrayOf(0, 0, 0, 0))
        out.write("M4A isom".toByteArray(Charsets.US_ASCII))
        return File(tempFolder.newFolder("contract_audio"), "midnight.m4a").apply {
            writeBytes(out.toByteArray())
        }
    }

    @Test
    fun `TC-P2-36 Android client exercises every canonical wire_contracts json endpoint and case with zero schema drift`() {
        runBlocking {
        val baseUrl = server.url("").toString().trimEnd('/')
        val endpoints = wireContracts.getJSONObject("endpoints")

        // 1. GET /health
        val healthEp = endpoints.getJSONObject("health")
        val healthOk = healthEp.getJSONObject("cases").getJSONObject("OK")
        enqueueCase(healthOk)
        val health = pairingManager.checkHealth(baseUrl)
        assertTrue(health.ok)
        assertEquals("catch-telegram-relay", health.service)
        assertEquals("ok", health.d1)
        assertEquals("2.0.0", health.version)
        val healthReq = server.takeRequest()
        assertEquals(healthEp.getString("method"), healthReq.method)
        assertEquals(healthEp.getString("path"), healthReq.path)

        // 2. POST /api/pair/init
        val pairInitEp = endpoints.getJSONObject("pair_init")
        enqueueCase(pairInitEp.getJSONObject("cases").getJSONObject("CREATED"))
        val session = pairingManager.startPairing(baseUrl, "CatchMusicBot")
        val initReq = server.takeRequest()
        assertEquals(pairInitEp.getString("method"), initReq.method)
        assertEquals(pairInitEp.getString("path"), initReq.path)
        val initJson = JSONObject(initReq.body.readUtf8())
        assertTrue(initJson.has("nonce_hash"))
        assertTrue(initJson.has("poll_secret_hash"))

        // 3. GET /api/pair/poll (PENDING -> PAIRED, EXPIRED 410, INVALID_SECRET 401)
        val pairPollEp = endpoints.getJSONObject("pair_poll")
        val pollCases = pairPollEp.getJSONObject("cases")
        enqueueCase(pollCases.getJSONObject("PENDING"))
        enqueueCase(pollCases.getJSONObject("PAIRED"))
        val pairedOutcome = pairingManager.pollForToken(baseUrl, session, maxWaitMs = 2_000L)
        assertTrue(pairedOutcome is PairingOutcome.Paired)
        val expectedToken = pollCases.getJSONObject("PAIRED").getJSONObject("response").getString("device_token")
        assertEquals(expectedToken, (pairedOutcome as PairingOutcome.Paired).deviceToken)
        val pollReq1 = server.takeRequest()
        assertEquals(pairPollEp.getString("method"), pollReq1.method)
        assertTrue(pollReq1.path!!.startsWith(pairPollEp.getString("path")))
        assertEquals(session.nonce, pollReq1.requestUrl?.queryParameter("nonce"))
        assertEquals(session.pollSecret, pollReq1.requestUrl?.queryParameter("secret"))
        server.takeRequest()

        enqueueCase(pollCases.getJSONObject("EXPIRED"))
        assertEquals(PairingOutcome.Expired, pairingManager.pollForToken(baseUrl, session, maxWaitMs = 2_000L))
        server.takeRequest()

        enqueueCase(pollCases.getJSONObject("INVALID_SECRET"))
        val invalidSecret = pairingManager.pollForToken(baseUrl, session, maxWaitMs = 2_000L)
        assertTrue(invalidSecret is PairingOutcome.Failed && invalidSecret.errorCode == "INVALID_SECRET" && invalidSecret.httpStatus == 401)
        server.takeRequest()

        // 4. POST /api/deliver-check (HIT, DEDUPED, MISS, UNAUTHORIZED, BOT_BLOCKED, RATE_LIMITED)
        val checkEp = endpoints.getJSONObject("deliver_check")
        val sampleCheck = checkEp.getJSONObject("sample_request")
        val checkPayload = DeliverCheckRequest(
            trackKey = sampleCheck.getString("track_key"),
            idempotencyKey = sampleCheck.getString("idempotency_key"),
            title = sampleCheck.getString("title"),
            performer = sampleCheck.getString("performer"),
            durationSec = sampleCheck.getInt("duration_sec")
        )
        val checkCases = checkEp.getJSONObject("cases")

        enqueueCase(checkCases.getJSONObject("HIT"))
        val hit = relayClient.deliverCheck(baseUrl, expectedToken, checkPayload)
        assertTrue(hit is RelayDeliveryResponse.Delivered && hit.cacheHit && !hit.deduped && hit.messageId == 1001L)
        val hitReq = server.takeRequest()
        assertEquals(checkEp.getString("method"), hitReq.method)
        assertEquals(checkEp.getString("path"), hitReq.path)
        assertEquals("Bearer $expectedToken", hitReq.getHeader("Authorization"))

        enqueueCase(checkCases.getJSONObject("DEDUPED"))
        val checkDedup = relayClient.deliverCheck(baseUrl, expectedToken, checkPayload)
        assertTrue(checkDedup is RelayDeliveryResponse.Delivered && checkDedup.deduped && !checkDedup.cacheHit)
        server.takeRequest()

        enqueueCase(checkCases.getJSONObject("MISS"))
        assertEquals(RelayDeliveryResponse.CacheMiss, relayClient.deliverCheck(baseUrl, expectedToken, checkPayload))
        server.takeRequest()

        enqueueCase(checkCases.getJSONObject("UNAUTHORIZED"))
        assertTrue(relayClient.deliverCheck(baseUrl, expectedToken, checkPayload) is RelayDeliveryResponse.Unauthorized)
        server.takeRequest()

        enqueueCase(checkCases.getJSONObject("BOT_BLOCKED"))
        assertTrue(relayClient.deliverCheck(baseUrl, expectedToken, checkPayload) is RelayDeliveryResponse.BotBlocked)
        server.takeRequest()

        enqueueCase(checkCases.getJSONObject("RATE_LIMITED"))
        val checkRl = relayClient.deliverCheck(baseUrl, expectedToken, checkPayload)
        assertTrue(checkRl is RelayDeliveryResponse.RateLimited && checkRl.retryAfterSec == 12L)
        server.takeRequest()

        // 5. POST /api/deliver-upload (DELIVERED, DEDUPED, PAYLOAD_TOO_LARGE, BOT_BLOCKED, RATE_LIMITED)
        val uploadEp = endpoints.getJSONObject("deliver_upload")
        val uploadHeaders = uploadEp.getJSONObject("request_headers")
        val uploadCases = uploadEp.getJSONObject("cases")
        val audioFile = buildMinimalM4aFile()
        val thumbBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())
        val meta = ResolvedTrackMetadata(
            title = "Midnight City",
            artist = "M83",
            durationSec = 244,
            source = "itunes"
        )

        enqueueCase(uploadCases.getJSONObject("DELIVERED"))
        val upDelivered = relayClient.deliverUpload(
            relayBaseUrl = baseUrl,
            deviceToken = expectedToken,
            trackKey = uploadHeaders.getString("X-Track-Key"),
            idempotencyKey = uploadHeaders.getString("X-Idempotency-Key"),
            audioFile = audioFile,
            mimeType = "audio/mp4",
            metadata = meta,
            thumbnailJpeg = thumbBytes
        )
        assertTrue(upDelivered is RelayDeliveryResponse.Delivered && !upDelivered.cacheHit && !upDelivered.deduped && upDelivered.messageId == 1002L)
        val upReq = server.takeRequest()
        assertEquals(uploadEp.getString("method"), upReq.method)
        assertEquals(uploadEp.getString("path"), upReq.path)
        assertEquals(uploadHeaders.getString("Authorization"), upReq.getHeader("Authorization"))
        assertEquals(uploadHeaders.getString("X-Track-Key"), upReq.getHeader("X-Track-Key"))
        assertEquals(uploadHeaders.getString("X-Idempotency-Key"), upReq.getHeader("X-Idempotency-Key"))
        assertEquals(uploadHeaders.getString("X-Track-Title"), upReq.getHeader("X-Track-Title"))
        assertEquals(uploadHeaders.getString("X-Track-Performer"), upReq.getHeader("X-Track-Performer"))
        assertEquals(uploadHeaders.getString("X-Track-Duration"), upReq.getHeader("X-Track-Duration"))
        assertEquals(uploadHeaders.getString("X-Has-Thumbnail"), upReq.getHeader("X-Has-Thumbnail"))
        val upBody = upReq.body.readUtf8()
        val expectedParts = uploadEp.getJSONArray("multipart_parts")
        for (i in 0 until expectedParts.length()) {
            val partName = expectedParts.getString(i)
            assertTrue("Missing multipart part $partName", upBody.contains("name=\"$partName\""))
        }

        enqueueCase(uploadCases.getJSONObject("DEDUPED"))
        val upDedup = relayClient.deliverUpload(
            relayBaseUrl = baseUrl,
            deviceToken = expectedToken,
            trackKey = uploadHeaders.getString("X-Track-Key"),
            idempotencyKey = uploadHeaders.getString("X-Idempotency-Key"),
            audioFile = audioFile,
            mimeType = "audio/mp4",
            metadata = meta,
            thumbnailJpeg = null
        )
        assertTrue(upDedup is RelayDeliveryResponse.Delivered && upDedup.deduped)
        assertFalse((upDedup as RelayDeliveryResponse.Delivered).cacheHit)
        server.takeRequest()

        enqueueCase(uploadCases.getJSONObject("PAYLOAD_TOO_LARGE"))
        val upTooLarge = relayClient.deliverUpload(
            relayBaseUrl = baseUrl,
            deviceToken = expectedToken,
            trackKey = uploadHeaders.getString("X-Track-Key"),
            idempotencyKey = uploadHeaders.getString("X-Idempotency-Key"),
            audioFile = audioFile,
            mimeType = "audio/mp4",
            metadata = meta,
            thumbnailJpeg = null
        )
        assertTrue(upTooLarge is RelayDeliveryResponse.PayloadTooLarge && upTooLarge.maxUploadBytes == 50_331_648L)
        server.takeRequest()

        enqueueCase(uploadCases.getJSONObject("BOT_BLOCKED"))
        assertTrue(
            relayClient.deliverUpload(
                relayBaseUrl = baseUrl,
                deviceToken = expectedToken,
                trackKey = uploadHeaders.getString("X-Track-Key"),
                idempotencyKey = uploadHeaders.getString("X-Idempotency-Key"),
                audioFile = audioFile,
                mimeType = "audio/mp4",
                metadata = meta,
                thumbnailJpeg = null
            ) is RelayDeliveryResponse.BotBlocked
        )
        server.takeRequest()

        enqueueCase(uploadCases.getJSONObject("RATE_LIMITED"))
        val upRl = relayClient.deliverUpload(
            relayBaseUrl = baseUrl,
            deviceToken = expectedToken,
            trackKey = uploadHeaders.getString("X-Track-Key"),
            idempotencyKey = uploadHeaders.getString("X-Idempotency-Key"),
            audioFile = audioFile,
            mimeType = "audio/mp4",
            metadata = meta,
            thumbnailJpeg = null
        )
        assertTrue(upRl is RelayDeliveryResponse.RateLimited && upRl.retryAfterSec == 15L)
        server.takeRequest()
        }
    }
}
