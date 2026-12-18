package io.github.ahmadzmvd.catchapp.data.preferences

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import java.io.IOException
import java.net.URI
import java.util.Locale

val Context.catchSongDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "catch_song_preferences"
)

enum class AppThemeMode(val storageKey: String, val displayLabel: String) {
    LIGHT_BONE("LIGHT_BONE", "Bone Light"),
    DARK_OBSIDIAN("DARK_OBSIDIAN", "Obsidian Dark"),
    SYSTEM_AUTO("SYSTEM_AUTO", "System");

    companion object {
        fun fromKey(key: String?): AppThemeMode {
            return entries.firstOrNull { it.storageKey == key } ?: LIGHT_BONE
        }
    }
}

data class UserPreferencesState(
    val themeMode: AppThemeMode = AppThemeMode.LIGHT_BONE,
    val mergeDuplicateCaptures: Boolean = false,
    val treeDebuggerEnabled: Boolean = false,
    val activeWindowTimeoutSeconds: Int = 18,
    val isTileAddedToQuickSettings: Boolean = false,
    val hasVisitedAccessibilitySettings: Boolean = false,
    val hasVisitedAppInfo: Boolean = false,
    val telegramRelayBaseUrl: String = "",
    val telegramBotUsername: String = "",
    val telegramPaired: Boolean = false,
    val telegramUseOwnBot: Boolean = false,
    val telegramCustomChatId: String = ""
) {
    val hasVisitedAppInfoSettings: Boolean
        get() = hasVisitedAppInfo
}

class UserPreferencesRepository(private val dataStore: DataStore<Preferences>) {

    private object Keys {
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val MERGE_DUPLICATES = booleanPreferencesKey("merge_duplicate_captures")
        val TREE_DEBUGGER_ENABLED = booleanPreferencesKey("tree_debugger_enabled")
        val TIMEOUT_SECONDS = intPreferencesKey("active_window_timeout_seconds")
        val TILE_ADDED = booleanPreferencesKey("is_tile_added")
        val VISITED_ACCESSIBILITY = booleanPreferencesKey("has_visited_accessibility")
        val VISITED_APP_INFO = booleanPreferencesKey("has_visited_app_info")
        val TELEGRAM_RELAY_BASE_URL = stringPreferencesKey("telegram_relay_base_url")
        val TELEGRAM_BOT_USERNAME = stringPreferencesKey("telegram_bot_username")
        val TELEGRAM_PAIRED = booleanPreferencesKey("telegram_paired")
        val TELEGRAM_USE_OWN_BOT = booleanPreferencesKey("telegram_use_own_bot")
        val TELEGRAM_CUSTOM_CHAT_ID = stringPreferencesKey("telegram_custom_chat_id")
    }

    val preferencesFlow: Flow<UserPreferencesState> = dataStore.data
        .catch { exception ->
            if (exception is IOException) {
                emit(emptyPreferences())
            } else {
                throw exception
            }
        }
        .map { prefs ->
            UserPreferencesState(
                themeMode = AppThemeMode.fromKey(prefs[Keys.THEME_MODE]),
                mergeDuplicateCaptures = prefs[Keys.MERGE_DUPLICATES] ?: false,
                treeDebuggerEnabled = prefs[Keys.TREE_DEBUGGER_ENABLED] ?: false,
                activeWindowTimeoutSeconds = (prefs[Keys.TIMEOUT_SECONDS] ?: 18).coerceIn(8, 30),
                isTileAddedToQuickSettings = prefs[Keys.TILE_ADDED] ?: false,
                hasVisitedAccessibilitySettings = prefs[Keys.VISITED_ACCESSIBILITY] ?: false,
                hasVisitedAppInfo = prefs[Keys.VISITED_APP_INFO] ?: false,
                telegramRelayBaseUrl = prefs[Keys.TELEGRAM_RELAY_BASE_URL] ?: "",
                telegramBotUsername = prefs[Keys.TELEGRAM_BOT_USERNAME] ?: "",
                telegramPaired = prefs[Keys.TELEGRAM_PAIRED] ?: false,
                telegramUseOwnBot = prefs[Keys.TELEGRAM_USE_OWN_BOT] ?: false,
                telegramCustomChatId = prefs[Keys.TELEGRAM_CUSTOM_CHAT_ID] ?: ""
            )
        }

    suspend fun setThemeMode(mode: AppThemeMode) {
        dataStore.edit { it[Keys.THEME_MODE] = mode.storageKey }
    }

    suspend fun setMergeDuplicateCaptures(merge: Boolean) {
        dataStore.edit { it[Keys.MERGE_DUPLICATES] = merge }
    }

    suspend fun setTreeDebuggerEnabled(enabled: Boolean) {
        dataStore.edit { it[Keys.TREE_DEBUGGER_ENABLED] = enabled }
    }

    suspend fun setActiveWindowTimeoutSeconds(seconds: Int) {
        dataStore.edit { it[Keys.TIMEOUT_SECONDS] = seconds.coerceIn(8, 30) }
    }

    suspend fun setTileAddedToQuickSettings(added: Boolean) {
        dataStore.edit { it[Keys.TILE_ADDED] = added }
    }

    suspend fun setHasVisitedAccessibilitySettings(visited: Boolean) {
        dataStore.edit { it[Keys.VISITED_ACCESSIBILITY] = visited }
    }

    suspend fun setHasVisitedAppInfo(visited: Boolean) {
        dataStore.edit { it[Keys.VISITED_APP_INFO] = visited }
    }

    suspend fun setHasVisitedAppInfoSettings(visited: Boolean) = setHasVisitedAppInfo(visited)

    suspend fun setTelegramRelayBaseUrl(
        rawUrl: String,
        allowInsecureLocalhostForTest: Boolean = false
    ) {
        val normalized = normalizeRelayBaseUrl(
            rawUrl = rawUrl,
            allowInsecureLocalhostForTest = allowInsecureLocalhostForTest
        )
        dataStore.edit { it[Keys.TELEGRAM_RELAY_BASE_URL] = normalized }
    }

    suspend fun setTelegramBotUsername(rawUsername: String) {
        val normalized = normalizeBotUsername(rawUsername)
        dataStore.edit { it[Keys.TELEGRAM_BOT_USERNAME] = normalized }
    }

    suspend fun setTelegramPaired(paired: Boolean) {
        dataStore.edit { it[Keys.TELEGRAM_PAIRED] = paired }
    }

    suspend fun setTelegramUseOwnBot(useOwnBot: Boolean) {
        dataStore.edit { it[Keys.TELEGRAM_USE_OWN_BOT] = useOwnBot }
    }

    suspend fun setTelegramCustomChatId(rawChatId: String) {
        val normalized = normalizeCustomChatId(rawChatId)
        dataStore.edit { it[Keys.TELEGRAM_CUSTOM_CHAT_ID] = normalized }
    }

    companion object {
        private val BOT_USERNAME_REGEX = Regex("^[A-Za-z0-9_]{3,64}$")
        private val CHAT_ID_REGEX = Regex("^-?[0-9]{1,20}$")

        /**
         * Normalizes and validates a Telegram relay base URL.
         * Trims whitespace and trailing slashes, and enforces `https://` in production.
         * Plain `http://127.0.0.1` or `http://localhost` is allowed only when
         * [allowInsecureLocalhostForTest] is true.
         */
        fun normalizeRelayBaseUrl(
            rawUrl: String,
            allowInsecureLocalhostForTest: Boolean = false
        ): String {
            val trimmed = rawUrl.trim().trimEnd('/')
            if (trimmed.isEmpty()) {
                return ""
            }
            val parsed = try {
                URI(trimmed)
            } catch (e: Exception) {
                throw IllegalArgumentException("Invalid relay URL: $trimmed", e)
            }
            val scheme = parsed.scheme?.lowercase(Locale.ROOT)
                ?: throw IllegalArgumentException("Relay URL must include https:// scheme")
            val host = parsed.host?.lowercase(Locale.ROOT)
                ?: throw IllegalArgumentException("Relay URL must include a valid host")
            if (host.isBlank()) {
                throw IllegalArgumentException("Relay URL host must not be blank")
            }

            when (scheme) {
                "https" -> Unit
                "http" -> {
                    val isLocalhost = host == "127.0.0.1" || host == "localhost"
                    if (!allowInsecureLocalhostForTest || !isLocalhost) {
                        throw IllegalArgumentException("Relay URL must use https://")
                    }
                }
                else -> throw IllegalArgumentException("Unsupported relay URL scheme: $scheme")
            }

            return trimmed
        }

        /**
         * Strips whitespace and any leading `@` characters from a Telegram bot username.
         */
        fun normalizeBotUsername(rawUsername: String): String {
            val cleaned = rawUsername.trim().trimStart('@').trim()
            if (cleaned.isEmpty()) {
                return ""
            }
            require(BOT_USERNAME_REGEX.matches(cleaned)) {
                "Invalid Telegram bot username: $cleaned"
            }
            return cleaned
        }

        /**
         * Trims and validates an optional Telegram numeric chat ID.
         */
        fun normalizeCustomChatId(rawChatId: String): String {
            val cleaned = rawChatId.trim()
            if (cleaned.isEmpty()) {
                return ""
            }
            require(CHAT_ID_REGEX.matches(cleaned)) {
                "Invalid Telegram chat ID: $cleaned"
            }
            return cleaned
        }
    }
}
