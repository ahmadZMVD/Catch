package io.github.ahmadzmvd.catchapp.data.local

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "captured_songs",
    indices = [
        Index(value = ["capturedAtEpochMillis"]),
        Index(value = ["songTitle", "artistName"])
    ]
)
data class CapturedSongEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    val fullRawTitle: String,
    val songTitle: String,
    val artistName: String,
    val capturedAtEpochMillis: Long = System.currentTimeMillis(),
    val captureMode: String = CAPTURE_MODE_CIRCLE_TO_SEARCH,
    val sourceAppPackage: String? = null,
    val isFavorite: Boolean = false,
    val captureCount: Int = 1,
    @ColumnInfo(defaultValue = "0")
    val isDownloaded: Boolean = false,
    val downloadedAtEpochMillis: Long? = null,
    @ColumnInfo(defaultValue = "'IDLE'")
    val telegramDeliveryState: String = TELEGRAM_STATE_IDLE,
    val telegramDeliveredAtEpochMillis: Long? = null,
    val telegramErrorReason: String? = null
) {
    val displayTitle: String
        get() = songTitle.ifBlank { fullRawTitle }

    val displayArtist: String
        get() = artistName.ifBlank { "Identified via Circle to Search" }

    val searchQueryBase: String
        get() = when {
            songTitle.isNotBlank() && artistName.isNotBlank() -> "$songTitle $artistName".trim()
            else -> fullRawTitle.trim()
        }

    companion object {
        const val CAPTURE_MODE_CIRCLE_TO_SEARCH = "CIRCLE_TO_SEARCH_INTERNAL"
        const val TELEGRAM_STATE_IDLE = "IDLE"
        const val TELEGRAM_STATE_QUEUED = "QUEUED"
        const val TELEGRAM_STATE_RESOLVING = "RESOLVING"
        const val TELEGRAM_STATE_UPLOADING = "UPLOADING"
        const val TELEGRAM_STATE_DELIVERED = "DELIVERED"
        const val TELEGRAM_STATE_NO_MATCH = "NO_MATCH"
        const val TELEGRAM_STATE_FAILED_RETRYABLE = "FAILED_RETRYABLE"
        const val TELEGRAM_STATE_AUTH_REQUIRED = "AUTH_REQUIRED"
    }
}
