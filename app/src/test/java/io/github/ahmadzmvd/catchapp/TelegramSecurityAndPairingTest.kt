package io.github.ahmadzmvd.catchapp

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import io.github.ahmadzmvd.catchapp.data.preferences.UserPreferencesRepository
import io.github.ahmadzmvd.catchapp.security.EncryptedSecretStore
import io.github.ahmadzmvd.catchapp.security.SecretCipher
import io.github.ahmadzmvd.catchapp.telegram.PairingOutcome
import io.github.ahmadzmvd.catchapp.telegram.TelegramPairingManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TelegramSecurityAndPairingTest {

    private lateinit var dataStore: InMemoryPreferencesDataStore
    private lateinit var prefsRepository: UserPreferencesRepository
    private lateinit var cipher: JceAesGcmSecretCipher
    private lateinit var secretStore: EncryptedSecretStore
    private lateinit var mockWebServer: MockWebServer
    private lateinit var okHttpClient: OkHttpClient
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

    /**
     * Real JCE AES-256-GCM SecretCipher matching AndroidKeyStoreCipher's wire format:
     * Base64(12-byte random IV || ciphertext || 16-byte GCM authentication tag).
     */
    private class JceAesGcmSecretCipher(
        private val secretKey: SecretKey = generateAes256Key(),
        private val random: SecureRandom = SecureRandom()
    ) : SecretCipher {

        override fun encrypt(plaintext: String): String {
            val iv = ByteArray(12)
            random.nextBytes(iv)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, secretKey, GCMParameterSpec(128, iv))
            val encrypted = c.doFinal(plaintext.toByteArray(Charsets.UTF_8))
            val combined = ByteArray(iv.size + encrypted.size)
            System.arraycopy(iv, 0, combined, 0, iv.size)
            System.arraycopy(encrypted, 0, combined, iv.size, encrypted.size)
            return Base64.getEncoder().encodeToString(combined)
        }

        override fun decrypt(ciphertextBase64: String): String {
            val combined = Base64.getDecoder().decode(ciphertextBase64)
            require(combined.size > 28) { "Ciphertext too short" }
            val iv = combined.copyOfRange(0, 12)
            val body = combined.copyOfRange(12, combined.size)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, iv))
            return String(c.doFinal(body), Charsets.UTF_8)
        }

        companion object {
            fun generateAes256Key(): SecretKey {
                val kg = KeyGenerator.getInstance("AES")
                kg.init(256)
                return kg.generateKey()
            }
        }
    }

    @Before
    fun setUp() {
        dataStore = InMemoryPreferencesDataStore()
        prefsRepository = UserPreferencesRepository(dataStore)
        cipher = JceAesGcmSecretCipher()
        secretStore = EncryptedSecretStore(dataStore, cipher)
        mockWebServer = MockWebServer()
        mockWebServer.start()
        okHttpClient = OkHttpClient.Builder().build()

        val contractStream = checkNotNull(
            javaClass.classLoader?.getResourceAsStream("wire_contracts.json")
        ) { "Missing test resource wire_contracts.json" }
        wireContracts = JSONObject(contractStream.bufferedReader(Charsets.UTF_8).use { it.readText() })
    }

    @After
    fun tearDown() {
        mockWebServer.shutdown()
    }

    @Test
    fun `TC-P2-04 EncryptedSecretStore encrypts with AES-256-GCM, uses random IVs, and round-trips cleanly`() = runBlocking {
        val deviceToken = "dev_tok_0123456789abcdef0123456789abcdef"
        val customBotToken = "123456789:AAH_test_custom_bot_token_value"

        secretStore.saveDeviceToken(deviceToken)
        val rawEnc1 = dataStore.data.first()[EncryptedSecretStore.KEY_DEVICE_TOKEN]
        assertTrue("Encrypted value must be persisted", !rawEnc1.isNullOrBlank())
        assertNotEquals("Stored value must not be plaintext", deviceToken, rawEnc1)
        assertFalse("Stored value must not contain plaintext substring", rawEnc1!!.contains(deviceToken))

        // Re-saving same plaintext must generate a fresh random 12-byte IV -> distinct ciphertext
        secretStore.saveDeviceToken(deviceToken)
        val rawEnc2 = dataStore.data.first()[EncryptedSecretStore.KEY_DEVICE_TOKEN]
        assertNotEquals("AES-GCM must produce distinct ciphertext per write", rawEnc1, rawEnc2)

        assertEquals(deviceToken, secretStore.getDeviceToken())

        secretStore.saveCustomBotToken(customBotToken)
        val rawCustomEnc = dataStore.data.first()[EncryptedSecretStore.KEY_CUSTOM_BOT_TOKEN]
        assertTrue(!rawCustomEnc.isNullOrBlank())
        assertFalse(rawCustomEnc!!.contains(customBotToken))
        assertEquals(customBotToken, secretStore.getCustomBotToken())

        secretStore.clearDeviceToken()
        assertNull(secretStore.getDeviceToken())
        assertEquals(customBotToken, secretStore.getCustomBotToken())

        secretStore.clearAllSecrets()
        assertNull(secretStore.getCustomBotToken())
    }

    @Test
    fun `TC-P2-05 EncryptedSecretStore safely returns null on tampered tag, malformed data, or invalidated key`() = runBlocking {
        val token = "dev_tok_sensitive_secret_token_999"
        secretStore.saveDeviceToken(token)
        val originalEncoded = dataStore.data.first()[EncryptedSecretStore.KEY_DEVICE_TOKEN]!!

        // 1. Flip a byte inside the GCM ciphertext/tag -> AEADBadTagException caught -> null
        val bytes = Base64.getDecoder().decode(originalEncoded)
        bytes[bytes.lastIndex] = (bytes[bytes.lastIndex].toInt() xor 0xFF).toByte()
        val tampered = Base64.getEncoder().encodeToString(bytes)
        dataStore.edit { it[EncryptedSecretStore.KEY_DEVICE_TOKEN] = tampered }
        assertNull("Tampered GCM tag must fail closed to null", secretStore.getDeviceToken())

        // 2. Truncated payload -> IllegalArgumentException caught -> null
        val truncated = Base64.getEncoder().encodeToString(ByteArray(10))
        dataStore.edit { it[EncryptedSecretStore.KEY_DEVICE_TOKEN] = truncated }
        assertNull("Truncated ciphertext must fail closed to null", secretStore.getDeviceToken())

        // 3. Invalid Base64 string -> IllegalArgumentException caught -> null
        dataStore.edit { it[EncryptedSecretStore.KEY_DEVICE_TOKEN] = "!!!not-base64!!!" }
        assertNull("Malformed Base64 must fail closed to null", secretStore.getDeviceToken())

        // 4. Different AES key (simulated Keystore reset/invalidation) -> null
        secretStore.saveDeviceToken(token)
        val storeWithRotatedKey = EncryptedSecretStore(dataStore, JceAesGcmSecretCipher())
        assertNull("Rotated/invalidated key must fail closed to null", storeWithRotatedKey.getDeviceToken())
    }

    @Test
    fun `TC-P2-06 UserPreferencesRepository persists Telegram config and enforces HTTPS and username normalization`() = runBlocking {
        prefsRepository.setTelegramRelayBaseUrl("  https://relay.catchmusic.app///  ")
        prefsRepository.setTelegramBotUsername("  @@CatchMusicBot  ")
        prefsRepository.setTelegramPaired(true)
        prefsRepository.setTelegramUseOwnBot(true)
        prefsRepository.setTelegramCustomChatId("  -1001234567890  ")

        val state = prefsRepository.preferencesFlow.first()
        assertEquals("https://relay.catchmusic.app", state.telegramRelayBaseUrl)
        assertEquals("CatchMusicBot", state.telegramBotUsername)
        assertTrue(state.telegramPaired)
        assertTrue(state.telegramUseOwnBot)
        assertEquals("-1001234567890", state.telegramCustomChatId)

        // Production mode rejects plain HTTP including localhost
        var rejectedProdHttp = false
        try {
            UserPreferencesRepository.normalizeRelayBaseUrl("http://relay.catchmusic.app", allowInsecureLocalhostForTest = false)
        } catch (_: IllegalArgumentException) {
            rejectedProdHttp = true
        }
        assertTrue("Non-HTTPS relay URL must be rejected in production", rejectedProdHttp)

        var rejectedProdLocalhost = false
        try {
            UserPreferencesRepository.normalizeRelayBaseUrl("http://127.0.0.1:8787", allowInsecureLocalhostForTest = false)
        } catch (_: IllegalArgumentException) {
            rejectedProdLocalhost = true
        }
        assertTrue("HTTP localhost must be rejected unless test flag is enabled", rejectedProdLocalhost)

        // Test flag allows localhost/127.0.0.1 only, still rejects remote HTTP
        assertEquals(
            "http://127.0.0.1:8787",
            UserPreferencesRepository.normalizeRelayBaseUrl("http://127.0.0.1:8787/", allowInsecureLocalhostForTest = true)
        )
        assertEquals(
            "http://localhost:8787",
            UserPreferencesRepository.normalizeRelayBaseUrl("http://localhost:8787/", allowInsecureLocalhostForTest = true)
        )
        var rejectedRemoteHttpInTest = false
        try {
            UserPreferencesRepository.normalizeRelayBaseUrl("http://example.com", allowInsecureLocalhostForTest = true)
        } catch (_: IllegalArgumentException) {
            rejectedRemoteHttpInTest = true
        }
        assertTrue("Remote HTTP must still be rejected even with localhost test flag", rejectedRemoteHttpInTest)
    }

    @Test
    fun `TC-P2-07 TelegramPairingManager startPairing sends only SHA-256 hashes and enforces Telegram deep-link constraints`() = runBlocking {
        val pairInitCase = wireContracts
            .getJSONObject("endpoints")
            .getJSONObject("pair_init")
            .getJSONObject("cases")
            .getJSONObject("CREATED")

        mockWebServer.enqueue(
            MockResponse()
                .setResponseCode(pairInitCase.getInt("status"))
                .setHeader("Content-Type", "application/json")
                .setBody(pairInitCase.getJSONObject("response").toString())
        )

        val manager = TelegramPairingManager(
            okHttpClient = okHttpClient,
            secretStore = secretStore,
            preferencesRepository = prefsRepository,
            clockMillis = { 1_765_929_600_000L },
            pollIntervalsMs = listOf(10L, 15L, 20L),
            allowInsecureLocalhostForTest = true
        )

        val baseUrl = mockWebServer.url("").toString().trimEnd('/')
        val session = manager.startPairing(baseUrl, "@CatchMusicBot")

        val recorded = mockWebServer.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/api/pair/init", recorded.path)

        val sentBody = recorded.body.readUtf8()
        val sentJson = JSONObject(sentBody)
        assertEquals(2, sentJson.length())
        assertEquals(session.nonceHash, sentJson.getString("nonce_hash"))
        assertEquals(session.pollSecretHash, sentJson.getString("poll_secret_hash"))

        // Verify raw secrets never leave the device in /api/pair/init
        assertFalse("Raw nonce must never be sent in /api/pair/init", sentBody.contains(session.nonce))
        assertFalse("Raw pollSecret must never be sent in /api/pair/init", sentBody.contains(session.pollSecret))

        val hex64 = Regex("^[0-9a-f]{64}$")
        assertTrue(hex64.matches(session.nonceHash))
        assertTrue(hex64.matches(session.pollSecretHash))
        assertEquals(32, session.nonce.length)
        assertEquals(43, session.pollSecret.length)
        assertEquals(TelegramPairingManager.sha256Hex(session.nonce), session.nonceHash)
        assertEquals(TelegramPairingManager.sha256Hex(session.pollSecret), session.pollSecretHash)

        // Verify deep-link format and Telegram 64-char start payload rule
        assertTrue(session.deepLinkUrl.startsWith("https://t.me/CatchMusicBot?start=pair_"))
        val startParam = session.deepLinkUrl.substringAfter("?start=")
        assertEquals("pair_${session.nonce}", startParam)
        assertTrue(startParam.length <= 64)
        assertTrue(Regex("^[A-Za-z0-9_-]+$").matches(startParam))
        assertEquals(1_765_929_600L + 300L, session.expiresAtEpochSec)

        // Verify toString() redacts sensitive fields
        val redacted = session.toString()
        assertFalse(redacted.contains(session.nonce))
        assertFalse(redacted.contains(session.pollSecret))
        assertFalse(redacted.contains(session.deepLinkUrl))
    }

    @Test
    fun `TC-P2-08 TelegramPairingManager pollForToken handles PENDING to PAIRED, EXPIRED 410, INVALID_SECRET 401, and cancellation`() = runBlocking {
        val endpoints = wireContracts.getJSONObject("endpoints")
        val pairInitCreated = endpoints.getJSONObject("pair_init").getJSONObject("cases").getJSONObject("CREATED")
        val pollCases = endpoints.getJSONObject("pair_poll").getJSONObject("cases")
        val pendingCase = pollCases.getJSONObject("PENDING")
        val pairedCase = pollCases.getJSONObject("PAIRED")
        val expiredCase = pollCases.getJSONObject("EXPIRED")
        val invalidSecretCase = pollCases.getJSONObject("INVALID_SECRET")

        val baseUrl = mockWebServer.url("").toString().trimEnd('/')
        val manager = TelegramPairingManager(
            okHttpClient = okHttpClient,
            secretStore = secretStore,
            preferencesRepository = prefsRepository,
            pollIntervalsMs = listOf(10L, 15L, 20L),
            allowInsecureLocalhostForTest = true
        )

        // Case A: PENDING -> PENDING -> PAIRED
        mockWebServer.enqueue(
            MockResponse()
                .setResponseCode(pairInitCreated.getInt("status"))
                .setBody(pairInitCreated.getJSONObject("response").toString())
        )
        mockWebServer.enqueue(
            MockResponse()
                .setResponseCode(pendingCase.getInt("status"))
                .setBody(pendingCase.getJSONObject("response").toString())
        )
        mockWebServer.enqueue(
            MockResponse()
                .setResponseCode(pendingCase.getInt("status"))
                .setBody(pendingCase.getJSONObject("response").toString())
        )
        mockWebServer.enqueue(
            MockResponse()
                .setResponseCode(pairedCase.getInt("status"))
                .setBody(pairedCase.getJSONObject("response").toString())
        )

        val sessionA = manager.startPairing(baseUrl, "CatchMusicBot")
        val outcomeA = manager.pollForToken(baseUrl, sessionA, maxWaitMs = 5_000L)

        val expectedToken = pairedCase.getJSONObject("response").getString("device_token")
        assertTrue("Expected Paired outcome, got $outcomeA", outcomeA is PairingOutcome.Paired)
        val paired = outcomeA as PairingOutcome.Paired
        assertEquals(expectedToken, paired.deviceToken)
        assertFalse("Paired.toString() must redact token", paired.toString().contains(expectedToken))
        assertEquals(expectedToken, secretStore.getDeviceToken())
        assertTrue(prefsRepository.preferencesFlow.first().telegramPaired)

        // Drain init + 3 poll requests and check query params on poll
        mockWebServer.takeRequest()
        val pollReq = mockWebServer.takeRequest()
        assertEquals("GET", pollReq.method)
        assertEquals(sessionA.nonce, pollReq.requestUrl?.queryParameter("nonce"))
        assertEquals(sessionA.pollSecret, pollReq.requestUrl?.queryParameter("secret"))
        mockWebServer.takeRequest()
        mockWebServer.takeRequest()

        // Case B: 410 EXPIRED
        secretStore.clearDeviceToken()
        prefsRepository.setTelegramPaired(false)
        mockWebServer.enqueue(
            MockResponse()
                .setResponseCode(expiredCase.getInt("status"))
                .setBody(expiredCase.getJSONObject("response").toString())
        )
        val outcomeB = manager.pollForToken(baseUrl, sessionA, maxWaitMs = 5_000L)
        assertEquals(PairingOutcome.Expired, outcomeB)
        assertNull(secretStore.getDeviceToken())
        assertFalse(prefsRepository.preferencesFlow.first().telegramPaired)
        mockWebServer.takeRequest()

        // Case C: 401 INVALID_SECRET
        mockWebServer.enqueue(
            MockResponse()
                .setResponseCode(invalidSecretCase.getInt("status"))
                .setBody(invalidSecretCase.getJSONObject("response").toString())
        )
        val outcomeC = manager.pollForToken(baseUrl, sessionA, maxWaitMs = 5_000L)
        assertTrue("Expected Failed outcome on 401", outcomeC is PairingOutcome.Failed)
        val failed = outcomeC as PairingOutcome.Failed
        assertEquals("INVALID_SECRET", failed.errorCode)
        assertEquals(401, failed.httpStatus)
        mockWebServer.takeRequest()

        // Case D: Coroutine cancellation stops polling cleanly
        repeat(10) {
            mockWebServer.enqueue(
                MockResponse()
                    .setResponseCode(pendingCase.getInt("status"))
                    .setBody(pendingCase.getJSONObject("response").toString())
            )
        }
        val slowManager = TelegramPairingManager(
            okHttpClient = okHttpClient,
            secretStore = secretStore,
            preferencesRepository = prefsRepository,
            pollIntervalsMs = listOf(500L),
            allowInsecureLocalhostForTest = true
        )
        val pollJob = async {
            slowManager.pollForToken(baseUrl, sessionA, maxWaitMs = 30_000L)
        }
        delay(60L)
        pollJob.cancel()
        var cancelled = false
        try {
            pollJob.await()
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue("pollForToken must honor coroutine cancellation", cancelled)
    }
}
