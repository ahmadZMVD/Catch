package io.github.ahmadzmvd.catchapp

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import io.github.ahmadzmvd.catchapp.data.local.AppDatabase
import io.github.ahmadzmvd.catchapp.data.local.CapturedSongEntity
import io.github.ahmadzmvd.catchapp.data.repository.BackupExportFormat
import io.github.ahmadzmvd.catchapp.data.repository.SongRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Migration1To2Test {

    private lateinit var context: Context
    private var openedDb: AppDatabase? = null

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        AppDatabase.setTestInstance(null)
        context.deleteDatabase(TEST_DB_NAME)
        context.deleteDatabase(APP_DB_NAME)
    }

    @After
    fun tearDown() {
        openedDb?.close()
        openedDb = null
        AppDatabase.setTestInstance(null)
        context.deleteDatabase(TEST_DB_NAME)
        context.deleteDatabase(APP_DB_NAME)
    }

    private fun seedV1Database(
        dbName: String = TEST_DB_NAME,
        seedBlock: (SupportSQLiteDatabase) -> Unit = ::insertDefaultV1Rows
    ) {
        val config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(dbName)
            .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                        "CREATE TABLE IF NOT EXISTS `captured_songs` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `fullRawTitle` TEXT NOT NULL, `songTitle` TEXT NOT NULL, `artistName` TEXT NOT NULL, `capturedAtEpochMillis` INTEGER NOT NULL, `captureMode` TEXT NOT NULL, `sourceAppPackage` TEXT, `isFavorite` INTEGER NOT NULL, `captureCount` INTEGER NOT NULL)"
                    )
                    db.execSQL(
                        "CREATE INDEX IF NOT EXISTS `index_captured_songs_capturedAtEpochMillis` ON `captured_songs` (`capturedAtEpochMillis`)"
                    )
                    db.execSQL(
                        "CREATE INDEX IF NOT EXISTS `index_captured_songs_songTitle_artistName` ON `captured_songs` (`songTitle`, `artistName`)"
                    )
                }

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            })
            .build()

        val helper = FrameworkSQLiteOpenHelperFactory().create(config)
        try {
            val db = helper.writableDatabase
            seedBlock(db)
        } finally {
            helper.close()
        }
    }

    private fun insertDefaultV1Rows(db: SupportSQLiteDatabase) {
        val insertSql =
            "INSERT INTO `captured_songs` (`id`, `fullRawTitle`, `songTitle`, `artistName`, `capturedAtEpochMillis`, `captureMode`, `sourceAppPackage`, `isFavorite`, `captureCount`) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)"
        db.execSQL(
            insertSql,
            arrayOf<Any?>(
                1L,
                "Blinding Lights - The Weeknd",
                "Blinding Lights",
                "The Weeknd",
                1_700_000_001_000L,
                CapturedSongEntity.CAPTURE_MODE_CIRCLE_TO_SEARCH,
                "com.instagram.android",
                1,
                3
            )
        )
        db.execSQL(
            insertSql,
            arrayOf<Any?>(
                2L,
                PERSIAN_RAW_TITLE,
                PERSIAN_SONG_TITLE,
                PERSIAN_ARTIST_NAME,
                1_700_000_002_000L,
                CapturedSongEntity.CAPTURE_MODE_CIRCLE_TO_SEARCH,
                null,
                0,
                1
            )
        )
    }

    private fun openMigratedTestDb(dbName: String = TEST_DB_NAME): AppDatabase {
        return Room.databaseBuilder(context, AppDatabase::class.java, dbName)
            .addMigrations(AppDatabase.MIGRATION_1_2)
            .allowMainThreadQueries()
            .build()
            .also { openedDb = it }
    }

    @Test
    fun `TC-01 migrates v1 rows with v2 defaults`() = runBlocking {
        seedV1Database()
        val db = openMigratedTestDb()
        val songs = db.capturedSongDao().getAllSongsSnapshot()

        assertEquals(2, songs.size)

        val persianRow = songs.first { it.id == 2L }
        assertEquals(PERSIAN_RAW_TITLE, persianRow.fullRawTitle)
        assertEquals(PERSIAN_SONG_TITLE, persianRow.songTitle)
        assertEquals(PERSIAN_ARTIST_NAME, persianRow.artistName)
        assertEquals(1_700_000_002_000L, persianRow.capturedAtEpochMillis)
        assertEquals(CapturedSongEntity.CAPTURE_MODE_CIRCLE_TO_SEARCH, persianRow.captureMode)
        assertNull(persianRow.sourceAppPackage)
        assertFalse(persianRow.isFavorite)
        assertEquals(1, persianRow.captureCount)
        assertFalse(persianRow.isDownloaded)
        assertNull(persianRow.downloadedAtEpochMillis)
        assertEquals(CapturedSongEntity.TELEGRAM_STATE_IDLE, persianRow.telegramDeliveryState)
        assertNull(persianRow.telegramDeliveredAtEpochMillis)
        assertNull(persianRow.telegramErrorReason)

        val englishRow = songs.first { it.id == 1L }
        assertEquals("Blinding Lights - The Weeknd", englishRow.fullRawTitle)
        assertEquals("Blinding Lights", englishRow.songTitle)
        assertEquals("The Weeknd", englishRow.artistName)
        assertEquals(1_700_000_001_000L, englishRow.capturedAtEpochMillis)
        assertEquals(CapturedSongEntity.CAPTURE_MODE_CIRCLE_TO_SEARCH, englishRow.captureMode)
        assertEquals("com.instagram.android", englishRow.sourceAppPackage)
        assertTrue(englishRow.isFavorite)
        assertEquals(3, englishRow.captureCount)
        assertFalse(englishRow.isDownloaded)
        assertNull(englishRow.downloadedAtEpochMillis)
        assertEquals(CapturedSongEntity.TELEGRAM_STATE_IDLE, englishRow.telegramDeliveryState)
        assertNull(englishRow.telegramDeliveredAtEpochMillis)
        assertNull(englishRow.telegramErrorReason)
    }

    @Test
    fun `TC-02 preserves indices and sets user_version 2`() = runBlocking {
        seedV1Database()
        val db = openMigratedTestDb()
        val songs = db.capturedSongDao().getAllSongsSnapshot()
        assertEquals(2, songs.size)

        val sqliteDb = db.openHelper.writableDatabase
        sqliteDb.query("PRAGMA user_version").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(2, cursor.getInt(0))
        }

        val indexNames = mutableSetOf<String>()
        sqliteDb.query("PRAGMA index_list('captured_songs')").use { cursor ->
            val nameIdx = cursor.getColumnIndexOrThrow("name")
            while (cursor.moveToNext()) {
                indexNames.add(cursor.getString(nameIdx))
            }
        }
        assertTrue(indexNames.contains("index_captured_songs_capturedAtEpochMillis"))
        assertTrue(indexNames.contains("index_captured_songs_songTitle_artistName"))
    }

    @Test
    fun `TC-03 getInstance opens migrated v2 DB safely`() = runBlocking(Dispatchers.IO) {
        seedV1Database(dbName = APP_DB_NAME)

        val db = AppDatabase.getInstance(context).also { openedDb = it }
        val songs = db.capturedSongDao().getAllSongsSnapshot()
        assertEquals(2, songs.size)

        val englishRow = songs.first { it.id == 1L }
        assertEquals("Blinding Lights", englishRow.songTitle)
        assertTrue(englishRow.isFavorite)
        assertEquals(3, englishRow.captureCount)
        assertFalse(englishRow.isDownloaded)
        assertEquals(CapturedSongEntity.TELEGRAM_STATE_IDLE, englishRow.telegramDeliveryState)

        val persianRow = songs.first { it.id == 2L }
        assertEquals(PERSIAN_RAW_TITLE, persianRow.fullRawTitle)
        assertNull(persianRow.sourceAppPackage)
        assertFalse(persianRow.isDownloaded)

        db.openHelper.writableDatabase.query("PRAGMA user_version").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(2, cursor.getInt(0))
        }
    }

    @Test
    fun `TC-04 findLatestByTitleAndArtist id DESC tie`() = runBlocking {
        seedV1Database(seedBlock = {})
        val db = openMigratedTestDb()
        val dao = db.capturedSongDao()

        val firstId = dao.insertSong(
            CapturedSongEntity(
                fullRawTitle = "Starboy - The Weeknd",
                songTitle = "Starboy",
                artistName = "The Weeknd",
                capturedAtEpochMillis = 5_000L,
                captureMode = "MODE_FIRST"
            )
        )
        val secondId = dao.insertSong(
            CapturedSongEntity(
                fullRawTitle = "Starboy - The Weeknd (Second)",
                songTitle = "  starboy ",
                artistName = " the weeknd  ",
                capturedAtEpochMillis = 5_000L,
                captureMode = "MODE_SECOND"
            )
        )
        assertTrue(secondId > firstId)

        val latest = dao.findLatestByTitleAndArtist("  STARBOY ", " The Weeknd ")
        assertNotNull(latest)
        assertEquals(secondId, latest?.id)
        assertEquals("MODE_SECOND", latest?.captureMode)
    }

    @Test
    fun `TC-05 updateDownloaded and telegram 8 states`() = runBlocking {
        seedV1Database()
        val db = openMigratedTestDb()
        val dao = db.capturedSongDao()

        dao.updateDownloadedState(id = 1L, isDownloaded = true, downloadedAtEpochMillis = 9_999L)
        var row = dao.getAllSongsSnapshot().first { it.id == 1L }
        assertTrue(row.isDownloaded)
        assertEquals(9_999L, row.downloadedAtEpochMillis)
        assertTrue(row.isFavorite)
        assertEquals(3, row.captureCount)
        assertEquals(CapturedSongEntity.TELEGRAM_STATE_IDLE, row.telegramDeliveryState)

        dao.updateDownloadedState(id = 1L, isDownloaded = false, downloadedAtEpochMillis = null)
        row = dao.getAllSongsSnapshot().first { it.id == 1L }
        assertFalse(row.isDownloaded)
        assertNull(row.downloadedAtEpochMillis)

        val allStates = listOf(
            CapturedSongEntity.TELEGRAM_STATE_IDLE,
            CapturedSongEntity.TELEGRAM_STATE_QUEUED,
            CapturedSongEntity.TELEGRAM_STATE_RESOLVING,
            CapturedSongEntity.TELEGRAM_STATE_UPLOADING,
            CapturedSongEntity.TELEGRAM_STATE_DELIVERED,
            CapturedSongEntity.TELEGRAM_STATE_NO_MATCH,
            CapturedSongEntity.TELEGRAM_STATE_FAILED_RETRYABLE,
            CapturedSongEntity.TELEGRAM_STATE_AUTH_REQUIRED
        )
        assertEquals(8, allStates.distinct().size)

        for (state in allStates) {
            val expectedDeliveredAt = if (state == CapturedSongEntity.TELEGRAM_STATE_DELIVERED) 12_345L else null
            val expectedError = when (state) {
                CapturedSongEntity.TELEGRAM_STATE_NO_MATCH,
                CapturedSongEntity.TELEGRAM_STATE_FAILED_RETRYABLE,
                CapturedSongEntity.TELEGRAM_STATE_AUTH_REQUIRED -> "reason_$state"
                else -> null
            }

            dao.updateTelegramDeliveryState(
                id = 1L,
                state = state,
                deliveredAtEpochMillis = expectedDeliveredAt,
                errorReason = expectedError
            )
            val updated = dao.getAllSongsSnapshot().first { it.id == 1L }
            assertEquals(state, updated.telegramDeliveryState)
            assertEquals(expectedDeliveredAt, updated.telegramDeliveredAtEpochMillis)
            assertEquals(expectedError, updated.telegramErrorReason)
        }
    }

    @Test
    fun `TC-06 FM-08 preserves under mergeDuplicates true`() = runBlocking {
        seedV1Database()
        val db = openMigratedTestDb()
        val dao = db.capturedSongDao()
        val repository = SongRepository(dao)

        repository.markSongDownloaded(id = 1L, downloaded = true, downloadedAtEpochMillis = 8_000L)
        repository.updateTelegramDeliveryState(
            id = 1L,
            state = CapturedSongEntity.TELEGRAM_STATE_DELIVERED,
            deliveredAtEpochMillis = 8_500L,
            errorReason = null
        )

        val updated = repository.recordCapturedSong(
            fullRawTitle = "Blinding Lights - The Weeknd",
            songTitle = "Blinding Lights",
            artistName = "The Weeknd",
            captureMode = CapturedSongEntity.CAPTURE_MODE_CIRCLE_TO_SEARCH,
            sourceAppPackage = "com.spotify.music",
            capturedAtEpochMillis = 1_700_000_010_000L,
            mergeDuplicates = true
        )

        assertEquals(1L, updated.id)
        assertEquals(4, updated.captureCount)
        assertTrue(updated.isFavorite)
        assertTrue(updated.isDownloaded)
        assertEquals(8_000L, updated.downloadedAtEpochMillis)
        assertEquals(CapturedSongEntity.TELEGRAM_STATE_DELIVERED, updated.telegramDeliveryState)
        assertEquals(8_500L, updated.telegramDeliveredAtEpochMillis)
        assertNull(updated.telegramErrorReason)

        val snapshot = dao.getAllSongsSnapshot()
        assertEquals(2, snapshot.size)
        val persisted = snapshot.first { it.id == 1L }
        assertEquals(updated, persisted)
    }

    @Test
    fun `TC-07 FM-08 carries and resets under merge false`() = runBlocking {
        seedV1Database()
        val db = openMigratedTestDb()
        val dao = db.capturedSongDao()
        val repository = SongRepository(dao)

        repository.markSongDownloaded(id = 1L, downloaded = true, downloadedAtEpochMillis = 8_000L)
        repository.updateTelegramDeliveryState(
            id = 1L,
            state = CapturedSongEntity.TELEGRAM_STATE_DELIVERED,
            deliveredAtEpochMillis = 8_500L,
            errorReason = null
        )
        repository.updateTelegramDeliveryState(
            id = 2L,
            state = CapturedSongEntity.TELEGRAM_STATE_FAILED_RETRYABLE,
            deliveredAtEpochMillis = null,
            errorReason = "timeout"
        )

        val newEnglish = repository.recordCapturedSong(
            fullRawTitle = "Blinding Lights - The Weeknd",
            songTitle = "Blinding Lights",
            artistName = "The Weeknd",
            captureMode = CapturedSongEntity.CAPTURE_MODE_CIRCLE_TO_SEARCH,
            sourceAppPackage = "com.instagram.android",
            capturedAtEpochMillis = 1_700_000_010_000L,
            mergeDuplicates = false
        )

        assertNotEquals(1L, newEnglish.id)
        assertFalse(newEnglish.isFavorite)
        assertEquals(1, newEnglish.captureCount)
        assertTrue(newEnglish.isDownloaded)
        assertEquals(8_000L, newEnglish.downloadedAtEpochMillis)
        assertEquals(CapturedSongEntity.TELEGRAM_STATE_DELIVERED, newEnglish.telegramDeliveryState)
        assertEquals(8_500L, newEnglish.telegramDeliveredAtEpochMillis)
        assertNull(newEnglish.telegramErrorReason)

        val newPersian = repository.recordCapturedSong(
            fullRawTitle = PERSIAN_RAW_TITLE,
            songTitle = PERSIAN_SONG_TITLE,
            artistName = PERSIAN_ARTIST_NAME,
            captureMode = CapturedSongEntity.CAPTURE_MODE_CIRCLE_TO_SEARCH,
            sourceAppPackage = null,
            capturedAtEpochMillis = 1_700_000_020_000L,
            mergeDuplicates = false
        )

        assertNotEquals(2L, newPersian.id)
        assertFalse(newPersian.isDownloaded)
        assertNull(newPersian.downloadedAtEpochMillis)
        assertEquals(CapturedSongEntity.TELEGRAM_STATE_IDLE, newPersian.telegramDeliveryState)
        assertNull(newPersian.telegramDeliveredAtEpochMillis)
        assertNull(newPersian.telegramErrorReason)

        val allSongs = dao.getAllSongsSnapshot()
        assertEquals(4, allSongs.size)
        assertEquals(newEnglish, allSongs.first { it.id == newEnglish.id })
        assertEquals(newPersian, allSongs.first { it.id == newPersian.id })
    }

    @Test
    fun `TC-08 importFromJson v1 compat and v2 null`() = runBlocking {
        seedV1Database(seedBlock = {})
        val db = openMigratedTestDb()
        val dao = db.capturedSongDao()
        val repository = SongRepository(dao)

        val v1Payload = JSONObject().apply {
            put("schemaVersion", 1)
            put("exportedAtEpochMillis", 1_700_000_000_000L)
            put("count", 2)
            put(
                "songs",
                JSONArray().apply {
                    put(
                        JSONObject().apply {
                            put("id", 10L)
                            put("fullRawTitle", "Blinding Lights - The Weeknd")
                            put("songTitle", "Blinding Lights")
                            put("artistName", "The Weeknd")
                            put("capturedAtEpochMillis", 1_700_000_001_000L)
                            put("captureMode", CapturedSongEntity.CAPTURE_MODE_CIRCLE_TO_SEARCH)
                            put("sourceAppPackage", "com.instagram.android")
                            put("isFavorite", true)
                            put("captureCount", 3)
                        }
                    )
                    put(
                        JSONObject().apply {
                            put("id", 11L)
                            put("fullRawTitle", PERSIAN_RAW_TITLE)
                            put("songTitle", PERSIAN_SONG_TITLE)
                            put("artistName", PERSIAN_ARTIST_NAME)
                            put("capturedAtEpochMillis", 1_700_000_002_000L)
                            put("captureMode", CapturedSongEntity.CAPTURE_MODE_CIRCLE_TO_SEARCH)
                            put("sourceAppPackage", JSONObject.NULL)
                            put("isFavorite", false)
                            put("captureCount", 1)
                        }
                    )
                }
            )
        }.toString()

        val v1Imported = repository.importFromJson(v1Payload)
        assertEquals(2, v1Imported)

        val v1Restored = dao.getAllSongsSnapshot()
        assertEquals(2, v1Restored.size)
        for (song in v1Restored) {
            assertFalse(song.isDownloaded)
            assertNull(song.downloadedAtEpochMillis)
            assertEquals(CapturedSongEntity.TELEGRAM_STATE_IDLE, song.telegramDeliveryState)
            assertNull(song.telegramDeliveredAtEpochMillis)
            assertNull(song.telegramErrorReason)
        }
        val v1Persian = v1Restored.first { it.songTitle == PERSIAN_SONG_TITLE }
        assertNull(v1Persian.sourceAppPackage)

        repository.clearAllHistory()
        assertEquals(0, dao.getAllSongsSnapshot().size)

        repository.insertSongDirect(
            CapturedSongEntity(
                fullRawTitle = "Blinding Lights - The Weeknd",
                songTitle = "Blinding Lights",
                artistName = "The Weeknd",
                capturedAtEpochMillis = 1_700_000_010_000L,
                captureMode = CapturedSongEntity.CAPTURE_MODE_CIRCLE_TO_SEARCH,
                sourceAppPackage = "com.instagram.android",
                isFavorite = true,
                captureCount = 4,
                isDownloaded = true,
                downloadedAtEpochMillis = 555_000L,
                telegramDeliveryState = CapturedSongEntity.TELEGRAM_STATE_DELIVERED,
                telegramDeliveredAtEpochMillis = 666_000L,
                telegramErrorReason = null
            )
        )
        repository.insertSongDirect(
            CapturedSongEntity(
                fullRawTitle = PERSIAN_RAW_TITLE,
                songTitle = PERSIAN_SONG_TITLE,
                artistName = PERSIAN_ARTIST_NAME,
                capturedAtEpochMillis = 1_700_000_020_000L,
                captureMode = CapturedSongEntity.CAPTURE_MODE_CIRCLE_TO_SEARCH,
                sourceAppPackage = null,
                isFavorite = false,
                captureCount = 1,
                isDownloaded = false,
                downloadedAtEpochMillis = null,
                telegramDeliveryState = CapturedSongEntity.TELEGRAM_STATE_FAILED_RETRYABLE,
                telegramDeliveredAtEpochMillis = null,
                telegramErrorReason = "timeout"
            )
        )

        val exportedJson = repository.exportHistory(BackupExportFormat.JSON)
        val exportedRoot = JSONObject(exportedJson)
        assertEquals(2, exportedRoot.getInt("schemaVersion"))
        val exportedSongs = exportedRoot.getJSONArray("songs")
        assertEquals(2, exportedSongs.length())

        val firstExported = exportedSongs.getJSONObject(0)
        assertTrue(firstExported.isNull("sourceAppPackage"))
        assertTrue(firstExported.isNull("downloadedAtEpochMillis"))
        assertTrue(firstExported.isNull("telegramDeliveredAtEpochMillis"))
        assertEquals("timeout", firstExported.getString("telegramErrorReason"))

        val secondExported = exportedSongs.getJSONObject(1)
        assertTrue(secondExported.getBoolean("isDownloaded"))
        assertEquals(555_000L, secondExported.getLong("downloadedAtEpochMillis"))
        assertEquals(CapturedSongEntity.TELEGRAM_STATE_DELIVERED, secondExported.getString("telegramDeliveryState"))
        assertEquals(666_000L, secondExported.getLong("telegramDeliveredAtEpochMillis"))
        assertTrue(secondExported.isNull("telegramErrorReason"))

        repository.clearAllHistory()
        val v2Imported = repository.importFromJson(exportedJson)
        assertEquals(2, v2Imported)

        val v2Restored = dao.getAllSongsSnapshot()
        assertEquals(2, v2Restored.size)

        val restoredEnglish = v2Restored.first { it.songTitle == "Blinding Lights" }
        assertEquals("com.instagram.android", restoredEnglish.sourceAppPackage)
        assertTrue(restoredEnglish.isFavorite)
        assertEquals(4, restoredEnglish.captureCount)
        assertTrue(restoredEnglish.isDownloaded)
        assertEquals(555_000L, restoredEnglish.downloadedAtEpochMillis)
        assertEquals(CapturedSongEntity.TELEGRAM_STATE_DELIVERED, restoredEnglish.telegramDeliveryState)
        assertEquals(666_000L, restoredEnglish.telegramDeliveredAtEpochMillis)
        assertNull(restoredEnglish.telegramErrorReason)

        val restoredPersian = v2Restored.first { it.songTitle == PERSIAN_SONG_TITLE }
        assertNull(restoredPersian.sourceAppPackage)
        assertFalse(restoredPersian.isFavorite)
        assertEquals(1, restoredPersian.captureCount)
        assertFalse(restoredPersian.isDownloaded)
        assertNull(restoredPersian.downloadedAtEpochMillis)
        assertEquals(CapturedSongEntity.TELEGRAM_STATE_FAILED_RETRYABLE, restoredPersian.telegramDeliveryState)
        assertNull(restoredPersian.telegramDeliveredAtEpochMillis)
        assertEquals("timeout", restoredPersian.telegramErrorReason)
    }

    private companion object {
        const val TEST_DB_NAME = "m12.db"
        const val APP_DB_NAME = "catch_song_library.db"
        const val PERSIAN_SONG_TITLE = "\u06AF\u0648\u0647\u0631 \u06A9\u0645\u06CC\u0627\u0628"
        const val PERSIAN_ARTIST_NAME = "\u0645\u062D\u0633\u0646 \u0686\u0627\u0648\u0634\u06CC"
        const val PERSIAN_RAW_TITLE = "$PERSIAN_SONG_TITLE - $PERSIAN_ARTIST_NAME"
    }
}
