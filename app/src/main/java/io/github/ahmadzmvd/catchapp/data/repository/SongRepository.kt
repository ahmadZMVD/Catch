package io.github.ahmadzmvd.catchapp.data.repository

import io.github.ahmadzmvd.catchapp.data.local.CapturedSongDao
import io.github.ahmadzmvd.catchapp.data.local.CapturedSongEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class BackupExportFormat(val label: String, val extension: String) {
    JSON("JSON Archive", "json"),
    CSV("CSV Spreadsheet", "csv"),
    PLAIN_TEXT("Plain Text List", "txt")
}

class SongRepository(private val dao: CapturedSongDao) {

    val allSongsFlow: Flow<List<CapturedSongEntity>> = dao.observeAllSongs()
    val totalCountFlow: Flow<Int> = dao.observeTotalCount()

    fun observeSongs(searchQuery: String): Flow<List<CapturedSongEntity>> {
        val trimmed = searchQuery.trim()
        return if (trimmed.isEmpty()) {
            dao.observeAllSongs()
        } else {
            dao.observeFilteredSongs(trimmed)
        }
    }

    /**
     * Records a newly captured song into Room.
     * By default (mergeDuplicates = false), every recognition event is stored as a distinct row
     * in chronological order while carrying forward prior download/delivered state (FM-08).
     * If mergeDuplicates = true, increments captureCount and updates timestamp on the latest match.
     */
    suspend fun recordCapturedSong(
        fullRawTitle: String,
        songTitle: String,
        artistName: String,
        captureMode: String,
        sourceAppPackage: String?,
        capturedAtEpochMillis: Long = System.currentTimeMillis(),
        mergeDuplicates: Boolean = false
    ): CapturedSongEntity = withContext(Dispatchers.IO) {
        val cleanRaw = fullRawTitle.trim().ifEmpty {
            listOf(songTitle.trim(), artistName.trim()).filter { it.isNotEmpty() }.joinToString(" - ")
        }
        val cleanTitle = songTitle.trim().ifEmpty { cleanRaw }
        val cleanArtist = artistName.trim()

        val prior = dao.findLatestByTitleAndArtist(cleanTitle, cleanArtist)
        if (mergeDuplicates && prior != null) {
            dao.mergeDuplicateCapture(
                id = prior.id,
                fullRawTitle = cleanRaw,
                capturedAtEpochMillis = capturedAtEpochMillis,
                captureMode = captureMode,
                sourceAppPackage = sourceAppPackage
            )
            return@withContext dao.getSongById(prior.id) ?: prior.copy(
                fullRawTitle = cleanRaw,
                capturedAtEpochMillis = capturedAtEpochMillis,
                captureMode = captureMode,
                sourceAppPackage = sourceAppPackage ?: prior.sourceAppPackage,
                captureCount = prior.captureCount + 1
            )
        }

        val carriedDownloaded = prior?.isDownloaded == true
        val carriedDelivered = prior?.telegramDeliveryState == CapturedSongEntity.TELEGRAM_STATE_DELIVERED

        val entity = CapturedSongEntity(
            fullRawTitle = cleanRaw,
            songTitle = cleanTitle,
            artistName = cleanArtist,
            capturedAtEpochMillis = capturedAtEpochMillis,
            captureMode = captureMode,
            sourceAppPackage = sourceAppPackage,
            isFavorite = false,
            captureCount = 1,
            isDownloaded = carriedDownloaded,
            downloadedAtEpochMillis = if (carriedDownloaded) prior?.downloadedAtEpochMillis else null,
            telegramDeliveryState = if (carriedDelivered) {
                CapturedSongEntity.TELEGRAM_STATE_DELIVERED
            } else {
                CapturedSongEntity.TELEGRAM_STATE_IDLE
            },
            telegramDeliveredAtEpochMillis = if (carriedDelivered) prior?.telegramDeliveredAtEpochMillis else null,
            telegramErrorReason = null
        )
        val generatedId = dao.insertSong(entity)
        entity.copy(id = generatedId)
    }

    suspend fun getSongById(id: Long): CapturedSongEntity? = withContext(Dispatchers.IO) {
        dao.getSongById(id)
    }

    suspend fun insertSongDirect(song: CapturedSongEntity): Long = withContext(Dispatchers.IO) {
        dao.insertSong(song)
    }

    suspend fun toggleFavorite(song: CapturedSongEntity) = withContext(Dispatchers.IO) {
        dao.updateFavoriteState(song.id, !song.isFavorite)
    }

    suspend fun markSongDownloaded(
        id: Long,
        downloaded: Boolean,
        downloadedAtEpochMillis: Long? = if (downloaded) System.currentTimeMillis() else null
    ) = withContext(Dispatchers.IO) {
        dao.updateDownloadedState(
            id = id,
            isDownloaded = downloaded,
            downloadedAtEpochMillis = if (downloaded) (downloadedAtEpochMillis ?: System.currentTimeMillis()) else null
        )
    }

    suspend fun toggleSongDownloaded(song: CapturedSongEntity) {
        markSongDownloaded(song.id, !song.isDownloaded)
    }

    suspend fun updateTelegramDeliveryState(
        id: Long,
        state: String,
        deliveredAtEpochMillis: Long? = null,
        errorReason: String? = null
    ) = withContext(Dispatchers.IO) {
        dao.updateTelegramDeliveryState(
            id = id,
            state = state,
            deliveredAtEpochMillis = deliveredAtEpochMillis,
            errorReason = errorReason
        )
    }

    suspend fun deleteSong(song: CapturedSongEntity) = withContext(Dispatchers.IO) {
        dao.deleteSong(song)
    }

    suspend fun deleteSongById(id: Long) = withContext(Dispatchers.IO) {
        dao.deleteSongById(id)
    }

    suspend fun clearAllHistory() = withContext(Dispatchers.IO) {
        dao.deleteAllSongs()
    }

    suspend fun exportHistory(format: BackupExportFormat): String = withContext(Dispatchers.IO) {
        val songs = dao.getAllSongsSnapshot()
        when (format) {
            BackupExportFormat.JSON -> exportToJson(songs)
            BackupExportFormat.CSV -> exportToCsv(songs)
            BackupExportFormat.PLAIN_TEXT -> exportToPlainText(songs)
        }
    }

    private fun exportToJson(songs: List<CapturedSongEntity>): String {
        val root = JSONObject()
        root.put("schemaVersion", 2)
        root.put("exportedAtEpochMillis", System.currentTimeMillis())
        root.put("count", songs.size)
        val array = JSONArray()
        for (song in songs) {
            val item = JSONObject().apply {
                put("id", song.id)
                put("fullRawTitle", song.fullRawTitle)
                put("songTitle", song.songTitle)
                put("artistName", song.artistName)
                put("capturedAtEpochMillis", song.capturedAtEpochMillis)
                put("captureMode", song.captureMode)
                put("sourceAppPackage", song.sourceAppPackage ?: JSONObject.NULL)
                put("isFavorite", song.isFavorite)
                put("captureCount", song.captureCount)
                put("isDownloaded", song.isDownloaded)
                put("downloadedAtEpochMillis", song.downloadedAtEpochMillis ?: JSONObject.NULL)
                put("telegramDeliveryState", song.telegramDeliveryState)
                put("telegramDeliveredAtEpochMillis", song.telegramDeliveredAtEpochMillis ?: JSONObject.NULL)
                put("telegramErrorReason", song.telegramErrorReason ?: JSONObject.NULL)
            }
            array.put(item)
        }
        root.put("songs", array)
        return root.toString(2)
    }

    private fun exportToCsv(songs: List<CapturedSongEntity>): String {
        val sb = StringBuilder()
        sb.appendLine("id,song_title,artist_name,full_raw_title,captured_at_epoch_ms,capture_mode,source_app,is_favorite,capture_count,is_downloaded,downloaded_at_epoch_ms,telegram_delivery_state,telegram_delivered_at_epoch_ms,telegram_error_reason")
        for (song in songs) {
            sb.append(song.id).append(',')
                .append(escapeCsv(song.songTitle)).append(',')
                .append(escapeCsv(song.artistName)).append(',')
                .append(escapeCsv(song.fullRawTitle)).append(',')
                .append(song.capturedAtEpochMillis).append(',')
                .append(escapeCsv(song.captureMode)).append(',')
                .append(escapeCsv(song.sourceAppPackage ?: "")).append(',')
                .append(song.isFavorite).append(',')
                .append(song.captureCount).append(',')
                .append(song.isDownloaded).append(',')
                .append(song.downloadedAtEpochMillis?.toString() ?: "").append(',')
                .append(escapeCsv(song.telegramDeliveryState)).append(',')
                .append(song.telegramDeliveredAtEpochMillis?.toString() ?: "").append(',')
                .append(escapeCsv(song.telegramErrorReason ?: ""))
                .appendLine()
        }
        return sb.toString()
    }

    private fun exportToPlainText(songs: List<CapturedSongEntity>): String {
        val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        val sb = StringBuilder()
        sb.appendLine("Catch: Captured Library (${songs.size} tracks)")
        sb.appendLine("--------------------------------------------")
        for ((index, song) in songs.withIndex()) {
            val dateStr = dateFormat.format(Date(song.capturedAtEpochMillis))
            val artistPart = if (song.artistName.isNotBlank()) " - ${song.artistName}" else ""
            sb.appendLine("${index + 1}. ${song.displayTitle}$artistPart [$dateStr] (${song.searchQueryBase} \u062F\u0627\u0646\u0644\u0648\u062F)")
        }
        return sb.toString()
    }

    suspend fun importFromJson(jsonPayload: String): Int = withContext(Dispatchers.IO) {
        val trimmed = jsonPayload.trim()
        if (trimmed.isEmpty()) return@withContext 0
        val array = if (trimmed.startsWith("[")) {
            JSONArray(trimmed)
        } else {
            val root = JSONObject(trimmed)
            root.optJSONArray("songs") ?: JSONArray()
        }
        val toInsert = mutableListOf<CapturedSongEntity>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val rawTitle = obj.optNullableString("fullRawTitle") ?: ""
            val songTitle = obj.optNullableString("songTitle") ?: rawTitle
            if (rawTitle.isEmpty() && songTitle.isEmpty()) continue
            val artistName = obj.optNullableString("artistName") ?: ""
            val sourcePkg = obj.optNullableString("sourceAppPackage")
            val isDownloaded = !obj.isNull("isDownloaded") && obj.optBoolean("isDownloaded", false)
            val downloadedAt = if (isDownloaded) obj.optNullableLong("downloadedAtEpochMillis") else null
            val telegramState = obj.optNullableString("telegramDeliveryState")
                ?: CapturedSongEntity.TELEGRAM_STATE_IDLE
            val telegramDeliveredAt = obj.optNullableLong("telegramDeliveredAtEpochMillis")
            val telegramError = obj.optNullableString("telegramErrorReason")
            toInsert.add(
                CapturedSongEntity(
                    id = 0L,
                    fullRawTitle = rawTitle.ifEmpty { songTitle },
                    songTitle = songTitle.ifEmpty { rawTitle },
                    artistName = artistName,
                    capturedAtEpochMillis = obj.optNullableLong("capturedAtEpochMillis")
                        ?: System.currentTimeMillis(),
                    captureMode = obj.optNullableString("captureMode")
                        ?: CapturedSongEntity.CAPTURE_MODE_CIRCLE_TO_SEARCH,
                    sourceAppPackage = sourcePkg,
                    isFavorite = !obj.isNull("isFavorite") && obj.optBoolean("isFavorite", false),
                    captureCount = obj.optInt("captureCount", 1).coerceAtLeast(1),
                    isDownloaded = isDownloaded,
                    downloadedAtEpochMillis = downloadedAt,
                    telegramDeliveryState = telegramState,
                    telegramDeliveredAtEpochMillis = telegramDeliveredAt,
                    telegramErrorReason = telegramError
                )
            )
        }
        if (toInsert.isNotEmpty()) {
            dao.insertSongs(toInsert)
        }
        toInsert.size
    }

    private fun JSONObject.optNullableLong(key: String): Long? =
        if (!has(key) || isNull(key)) {
            null
        } else {
            (opt(key) as? Number)?.toLong() ?: optString(key).trim().toLongOrNull()
        }

    private fun JSONObject.optNullableString(key: String): String? =
        if (has(key) && !isNull(key)) {
            optString(key).trim().takeIf { it.isNotEmpty() }
        } else {
            null
        }

    private fun escapeCsv(value: String): String {
        val escaped = value.replace("\"", "\"\"")
        return "\"$escaped\""
    }
}
