package io.github.ahmadzmvd.catchapp.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Abstraction for authenticated symmetric encryption of local credentials.
 * Production code uses [AndroidKeyStoreCipher]; unit tests inject a JCE AES-GCM implementation.
 */
interface SecretCipher {
    fun encrypt(plaintext: String): String
    fun decrypt(ciphertextBase64: String): String
}

/**
 * Android Keystore backed AES-256-GCM cipher.
 * Stores key material inside hardware/OS Keystore under [keyAlias] and formats payloads as
 * `Base64.NO_WRAP(12-byte random IV || ciphertext || 16-byte GCM auth tag)`.
 */
class AndroidKeyStoreCipher(
    private val keyAlias: String = DEFAULT_KEY_ALIAS
) : SecretCipher {

    override fun encrypt(plaintext: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
        val iv = cipher.iv
        require(iv != null && iv.size == GCM_IV_LENGTH_BYTES) {
            "Unexpected AES-GCM IV length: ${iv?.size ?: -1}"
        }
        val encrypted = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(iv.size + encrypted.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(encrypted, 0, combined, iv.size, encrypted.size)
        return Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    override fun decrypt(ciphertextBase64: String): String {
        val combined = Base64.decode(ciphertextBase64, Base64.NO_WRAP)
        require(combined.size > GCM_IV_LENGTH_BYTES + GCM_TAG_LENGTH_BYTES) {
            "Encrypted payload too short"
        }
        val iv = combined.copyOfRange(0, GCM_IV_LENGTH_BYTES)
        val ciphertext = combined.copyOfRange(GCM_IV_LENGTH_BYTES, combined.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        val spec = GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateSecretKey(), spec)
        val plaintextBytes = cipher.doFinal(ciphertext)
        return String(plaintextBytes, Charsets.UTF_8)
    }

    private fun getOrCreateSecretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE_PROVIDER).apply {
            load(null)
        }
        val existing = keyStore.getKey(keyAlias, null) as? SecretKey
        if (existing != null) {
            return existing
        }

        val keyGenerator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            ANDROID_KEYSTORE_PROVIDER
        )
        val keySpec = KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(AES_KEY_SIZE_BITS)
            .setRandomizedEncryptionRequired(true)
            .build()
        keyGenerator.init(keySpec)
        return keyGenerator.generateKey()
    }

    companion object {
        const val DEFAULT_KEY_ALIAS = "catch_telegram_aes_gcm_v1"
        private const val ANDROID_KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val AES_KEY_SIZE_BITS = 256
        const val GCM_IV_LENGTH_BYTES = 12
        const val GCM_TAG_LENGTH_BITS = 128
        const val GCM_TAG_LENGTH_BYTES = 16
    }
}

/**
 * Stores Telegram relay and optional custom bot credentials inside Jetpack DataStore
 * wrapped with AES-256-GCM via [SecretCipher].
 */
class EncryptedSecretStore(
    private val dataStore: DataStore<Preferences>,
    private val cipher: SecretCipher = AndroidKeyStoreCipher()
) {

    val hasCustomBotTokenFlow: Flow<Boolean> = dataStore.data
        .catch { exception ->
            if (exception is IOException) {
                emit(emptyPreferences())
            } else {
                throw exception
            }
        }
        .map { prefs -> !prefs[KEY_CUSTOM_BOT_TOKEN].isNullOrBlank() }

    suspend fun hasCustomBotToken(): Boolean = hasCustomBotTokenFlow.first()

    suspend fun saveDeviceToken(token: String) {
        saveEncrypted(KEY_DEVICE_TOKEN, token)
    }

    suspend fun getDeviceToken(): String? {
        return readDecrypted(KEY_DEVICE_TOKEN)
    }

    suspend fun clearDeviceToken() {
        dataStore.edit { it.remove(KEY_DEVICE_TOKEN) }
    }

    suspend fun saveCustomBotToken(token: String) {
        saveEncrypted(KEY_CUSTOM_BOT_TOKEN, token)
    }

    suspend fun getCustomBotToken(): String? {
        return readDecrypted(KEY_CUSTOM_BOT_TOKEN)
    }

    suspend fun clearCustomBotToken() {
        dataStore.edit { it.remove(KEY_CUSTOM_BOT_TOKEN) }
    }

    suspend fun clearAllSecrets() {
        dataStore.edit { prefs ->
            prefs.remove(KEY_DEVICE_TOKEN)
            prefs.remove(KEY_CUSTOM_BOT_TOKEN)
        }
    }

    private suspend fun saveEncrypted(key: Preferences.Key<String>, plaintext: String) {
        val trimmed = plaintext.trim()
        if (trimmed.isEmpty()) {
            dataStore.edit { it.remove(key) }
            return
        }
        val encrypted = cipher.encrypt(trimmed)
        dataStore.edit { it[key] = encrypted }
    }

    private suspend fun readDecrypted(key: Preferences.Key<String>): String? {
        val prefs = dataStore.data
            .catch { exception ->
                if (exception is IOException) {
                    emit(emptyPreferences())
                } else {
                    throw exception
                }
            }
            .first()
        val encoded = prefs[key]?.takeIf { it.isNotBlank() } ?: return null
        return try {
            cipher.decrypt(encoded).takeIf { it.isNotBlank() }
        } catch (_: AEADBadTagException) {
            null
        } catch (_: GeneralSecurityException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    companion object {
        val KEY_DEVICE_TOKEN = stringPreferencesKey("enc_telegram_device_token_v1")
        val KEY_CUSTOM_BOT_TOKEN = stringPreferencesKey("enc_telegram_custom_bot_token_v1")
    }
}
