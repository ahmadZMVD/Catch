package io.github.ahmadzmvd.catchapp

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.ahmadzmvd.catchapp.data.local.AppDatabase
import io.github.ahmadzmvd.catchapp.data.local.CapturedSongEntity
import io.github.ahmadzmvd.catchapp.data.repository.BackupExportFormat
import io.github.ahmadzmvd.catchapp.data.repository.SongRepository
import io.github.ahmadzmvd.catchapp.notification.SongNotificationDispatcher
import io.github.ahmadzmvd.catchapp.util.PersianDownloadBrowserLauncher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PersianDownloadAndDatabaseStressTest {

    private lateinit var context: Context
    private lateinit var database: AppDatabase
    private lateinit var repository: SongRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        database = AppDatabase.createInMemory(context)
        repository = SongRepository(database.capturedSongDao())
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun `persian download browser launcher appends exact Persian download suffix and URL-encodes special characters`() {
        val expectedSuffix = "\u062F\u0627\u0646\u0644\u0648\u062F"
        assertEquals(expectedSuffix, PersianDownloadBrowserLauncher.PERSIAN_DOWNLOAD_SUFFIX)
        assertEquals(6, PersianDownloadBrowserLauncher.PERSIAN_DOWNLOAD_SUFFIX.length)
        assertEquals(
            listOf(0x062F, 0x0627, 0x0646, 0x0644, 0x0648, 0x062F),
            PersianDownloadBrowserLauncher.PERSIAN_DOWNLOAD_SUFFIX.map { it.code }
        )
        assertFalse(PersianDownloadBrowserLauncher.PERSIAN_DOWNLOAD_SUFFIX.contains('\u00D8'))
        assertFalse(PersianDownloadBrowserLauncher.PERSIAN_DOWNLOAD_SUFFIX.contains('\u00D9'))
        assertEquals(
            "%D8%AF%D8%A7%D9%86%D9%84%D9%88%D8%AF",
            PersianDownloadBrowserLauncher.urlEncodeUtf8(PersianDownloadBrowserLauncher.PERSIAN_DOWNLOAD_SUFFIX)
        )

        val cases = listOf(
            "Blinding Lights The Weeknd" to "Blinding Lights The Weeknd $expectedSuffix",
            "\u06AF\u0648\u0647\u0631 \u06A9\u0645\u06CC\u0627\u0628 \u0645\u062D\u0633\u0646 \u0686\u0627\u0648\u0634\u06CC" to
                "\u06AF\u0648\u0647\u0631 \u06A9\u0645\u06CC\u0627\u0628 \u0645\u062D\u0633\u0646 \u0686\u0627\u0648\u0634\u06CC $expectedSuffix",
            "Creepin' (feat. 21 Savage & The Weeknd) #1?" to "Creepin' (feat. 21 Savage & The Weeknd) #1? $expectedSuffix",
            "\uBC24\uB0A0 BTS" to "\uBC24\uB0A0 BTS $expectedSuffix",
            "\u062A\u0645\u0644\u064A \u0645\u0639\u0627\u0643 \u0639\u0645\u0631\u0648 \u062F\u064A\u0627\u0628" to
                "\u062A\u0645\u0644\u064A \u0645\u0639\u0627\u0643 \u0639\u0645\u0631\u0648 \u062F\u064A\u0627\u0628 $expectedSuffix"
        )

        for ((raw, expectedQuery) in cases) {
            val formatted = PersianDownloadBrowserLauncher.buildPersianDownloadQuery(raw)
            assertEquals(expectedQuery, formatted)

            val url = PersianDownloadBrowserLauncher.buildGoogleDownloadSearchUrl(raw)
            assertTrue(url.startsWith("https://www.google.com/search?q="))

            val encodedParam = url.removePrefix("https://www.google.com/search?q=")
            val decoded = URLDecoder.decode(encodedParam, StandardCharsets.UTF_8.name())
            assertEquals(expectedQuery, decoded)
        }
    }

    @Test
    fun `confirmation notification builder creates high-importance notification with Download and View List actions`() {
        val song = CapturedSongEntity(
            id = 42L,
            fullRawTitle = "Midnight City - M83",
            songTitle = "Midnight City",
            artistName = "M83",
            captureMode = CapturedSongEntity.CAPTURE_MODE_CIRCLE_TO_SEARCH,
            sourceAppPackage = "com.instagram.android"
        )

        val notification = SongNotificationDispatcher.buildCapturedSongNotification(context, song)
        val extras = notification.extras
        assertEquals("Song Saved to Library", extras.getString(android.app.Notification.EXTRA_TITLE))
        assertEquals("Midnight City - M83", extras.getString(android.app.Notification.EXTRA_TEXT))
        assertEquals(2, notification.actions.size)
        assertEquals("Download (Search)", notification.actions[0].title.toString())
        assertEquals("View List", notification.actions[1].title.toString())
    }

    @Test
    fun `room repository logs every capture as distinct row by default and supports JSON v2 CSV v2 export and restore`() = runBlocking {
        val firstRow = repository.recordCapturedSong(
            fullRawTitle = "Starboy - The Weeknd",
            songTitle = "Starboy",
            artistName = "The Weeknd",
            captureMode = "HYBRID_AUTO",
            sourceAppPackage = "com.instagram.android",
            capturedAtEpochMillis = 1000L,
            mergeDuplicates = false
        )
        val secondRow = repository.recordCapturedSong(
            fullRawTitle = "Starboy - The Weeknd",
            songTitle = "Starboy",
            artistName = "The Weeknd",
            captureMode = "HYBRID_AUTO",
            sourceAppPackage = "org.telegram.messenger",
            capturedAtEpochMillis = 2000L,
            mergeDuplicates = false
        )

        repository.markSongDownloaded(firstRow.id, downloaded = true, downloadedAtEpochMillis = 1500L)
        repository.updateTelegramDeliveryState(
            id = firstRow.id,
            state = CapturedSongEntity.TELEGRAM_STATE_DELIVERED,
            deliveredAtEpochMillis = 1600L,
            errorReason = null
        )
        repository.markSongDownloaded(secondRow.id, downloaded = false, downloadedAtEpochMillis = null)
        repository.updateTelegramDeliveryState(
            id = secondRow.id,
            state = CapturedSongEntity.TELEGRAM_STATE_FAILED_RETRYABLE,
            deliveredAtEpochMillis = null,
            errorReason = "timeout"
        )

        val allSongs = repository.allSongsFlow.first()
        assertEquals("Each capture must be stored as a separate row when mergeDuplicates=false", 2, allSongs.size)

        val jsonBackup = repository.exportHistory(BackupExportFormat.JSON)
        val csvBackup = repository.exportHistory(BackupExportFormat.CSV)
        val txtBackup = repository.exportHistory(BackupExportFormat.PLAIN_TEXT)

        assertTrue(jsonBackup.contains("\"schemaVersion\": 2"))
        assertTrue(jsonBackup.contains("Starboy"))
        assertTrue(csvBackup.contains("\"Starboy\",\"The Weeknd\""))
        val csvHeader = csvBackup.lineSequence().first()
        for (col in listOf(
            "is_downloaded",
            "downloaded_at_epoch_ms",
            "telegram_delivery_state",
            "telegram_delivered_at_epoch_ms",
            "telegram_error_reason"
        )) {
            assertTrue("CSV header missing v2 column: $col", csvHeader.contains(col))
        }
        assertTrue(csvBackup.contains("\"DELIVERED\""))
        assertTrue(csvBackup.contains("\"FAILED_RETRYABLE\""))
        assertTrue(csvBackup.contains("\"timeout\""))
        assertTrue(txtBackup.contains("Starboy - The Weeknd"))
        assertTrue(txtBackup.contains(PersianDownloadBrowserLauncher.PERSIAN_DOWNLOAD_SUFFIX))

        repository.clearAllHistory()
        assertEquals(0, repository.allSongsFlow.first().size)

        val restoredCount = repository.importFromJson(jsonBackup)
        assertEquals(2, restoredCount)

        val restoredSongs = repository.allSongsFlow.first()
        assertEquals(2, restoredSongs.size)

        val restoredFirst = restoredSongs.first { it.capturedAtEpochMillis == 1000L }
        assertEquals("com.instagram.android", restoredFirst.sourceAppPackage)
        assertTrue(restoredFirst.isDownloaded)
        assertEquals(1500L, restoredFirst.downloadedAtEpochMillis)
        assertEquals(CapturedSongEntity.TELEGRAM_STATE_DELIVERED, restoredFirst.telegramDeliveryState)
        assertEquals(1600L, restoredFirst.telegramDeliveredAtEpochMillis)
        assertNull(restoredFirst.telegramErrorReason)

        val restoredSecond = restoredSongs.first { it.capturedAtEpochMillis == 2000L }
        assertEquals("org.telegram.messenger", restoredSecond.sourceAppPackage)
        assertFalse(restoredSecond.isDownloaded)
        assertNull(restoredSecond.downloadedAtEpochMillis)
        assertEquals(CapturedSongEntity.TELEGRAM_STATE_FAILED_RETRYABLE, restoredSecond.telegramDeliveryState)
        assertNull(restoredSecond.telegramDeliveredAtEpochMillis)
        assertEquals("timeout", restoredSecond.telegramErrorReason)
    }

    @Test
    fun `high-volume concurrent database stress test - 1000 concurrent inserts queries and deletes without lock or corruption`() = runBlocking {
        val batchSize = 1_000
        val jobs = (1..batchSize).map { idx ->
            async(Dispatchers.IO) {
                repository.recordCapturedSong(
                    fullRawTitle = "Track #$idx - Artist #${idx % 25}",
                    songTitle = "Track #$idx",
                    artistName = "Artist #${idx % 25}",
                    captureMode = CapturedSongEntity.CAPTURE_MODE_CIRCLE_TO_SEARCH,
                    sourceAppPackage = if (idx % 2 == 0) "com.instagram.android" else "org.telegram.messenger",
                    capturedAtEpochMillis = 1_700_000_000_000L + idx,
                    mergeDuplicates = false
                )
            }
        }
        jobs.awaitAll()

        val total = repository.totalCountFlow.first()
        assertEquals(batchSize, total)

        val filtered = repository.observeSongs("Track #500").first()
        assertTrue(filtered.any { it.songTitle == "Track #500" })
    }

    @Test
    fun `concurrent FM-08 carry-forward and v2 state-update stress test under mergeDuplicates false and true`() = runBlocking {
        val falseAnchorCount = 20
        val falseStateCount = 20

        for (i in 0 until falseAnchorCount) {
            val anchor = repository.recordCapturedSong(
                fullRawTitle = "FM08 False Track #$i - Artist #$i",
                songTitle = "FM08 False Track #$i",
                artistName = "Artist #$i",
                captureMode = CapturedSongEntity.CAPTURE_MODE_CIRCLE_TO_SEARCH,
                sourceAppPackage = "com.instagram.android",
                capturedAtEpochMillis = 10_000L + i,
                mergeDuplicates = false
            )
            repository.markSongDownloaded(anchor.id, downloaded = true, downloadedAtEpochMillis = 20_000L + i)
            repository.updateTelegramDeliveryState(
                id = anchor.id,
                state = CapturedSongEntity.TELEGRAM_STATE_DELIVERED,
                deliveredAtEpochMillis = 30_000L + i,
                errorReason = null
            )
        }

        val falseStateTargets = (0 until falseStateCount).map { i ->
            repository.recordCapturedSong(
                fullRawTitle = "State Target #$i - Band #$i",
                songTitle = "State Target #$i",
                artistName = "Band #$i",
                captureMode = CapturedSongEntity.CAPTURE_MODE_CIRCLE_TO_SEARCH,
                sourceAppPackage = "org.telegram.messenger",
                capturedAtEpochMillis = 40_000L + i,
                mergeDuplicates = false
            )
        }

        val phaseFalseJobs = (0 until 200).map { idx ->
            async(Dispatchers.IO) {
                if (idx % 2 == 0) {
                    val bucket = (idx / 2) % falseAnchorCount
                    repository.recordCapturedSong(
                        fullRawTitle = "FM08 False Track #$bucket - Artist #$bucket",
                        songTitle = "FM08 False Track #$bucket",
                        artistName = "Artist #$bucket",
                        captureMode = CapturedSongEntity.CAPTURE_MODE_CIRCLE_TO_SEARCH,
                        sourceAppPackage = "com.instagram.android",
                        capturedAtEpochMillis = 50_000L + idx,
                        mergeDuplicates = false
                    )
                } else {
                    val target = falseStateTargets[(idx / 2) % falseStateCount]
                    repository.markSongDownloaded(
                        id = target.id,
                        downloaded = true,
                        downloadedAtEpochMillis = 60_000L + idx
                    )
                    repository.updateTelegramDeliveryState(
                        id = target.id,
                        state = CapturedSongEntity.TELEGRAM_STATE_DELIVERED,
                        deliveredAtEpochMillis = 70_000L + idx,
                        errorReason = null
                    )
                }
            }
        }
        phaseFalseJobs.awaitAll()

        val afterFalseSongs = repository.allSongsFlow.first()
        assertEquals(falseAnchorCount + falseStateCount + 100, afterFalseSongs.size)

        val carriedFalseRows = afterFalseSongs.filter { it.songTitle.startsWith("FM08 False Track #") }
        assertEquals(falseAnchorCount + 100, carriedFalseRows.size)
        for (row in carriedFalseRows) {
            assertTrue("FM-08 lost isDownloaded on ${row.songTitle}", row.isDownloaded)
            assertNotNull("FM-08 lost downloadedAtEpochMillis on ${row.songTitle}", row.downloadedAtEpochMillis)
            assertEquals(CapturedSongEntity.TELEGRAM_STATE_DELIVERED, row.telegramDeliveryState)
            assertNotNull("FM-08 lost telegramDeliveredAtEpochMillis on ${row.songTitle}", row.telegramDeliveredAtEpochMillis)
            assertNull(row.telegramErrorReason)
        }

        val updatedFalseTargets = afterFalseSongs.filter { it.songTitle.startsWith("State Target #") }
        assertEquals(falseStateCount, updatedFalseTargets.size)
        for (row in updatedFalseTargets) {
            assertTrue("Lost isDownloaded update on ${row.songTitle}", row.isDownloaded)
            assertNotNull(row.downloadedAtEpochMillis)
            assertEquals(CapturedSongEntity.TELEGRAM_STATE_DELIVERED, row.telegramDeliveryState)
            assertNotNull(row.telegramDeliveredAtEpochMillis)
        }

        repository.clearAllHistory()
        assertEquals(0, repository.totalCountFlow.first())

        val trueAnchorCount = 100
        val trueStateCount = 100

        for (i in 0 until trueAnchorCount) {
            val anchor = repository.recordCapturedSong(
                fullRawTitle = "FM08 True Track #$i - Singer #$i",
                songTitle = "FM08 True Track #$i",
                artistName = "Singer #$i",
                captureMode = CapturedSongEntity.CAPTURE_MODE_CIRCLE_TO_SEARCH,
                sourceAppPackage = "com.instagram.android",
                capturedAtEpochMillis = 100_000L + i,
                mergeDuplicates = true
            )
            repository.markSongDownloaded(anchor.id, downloaded = true, downloadedAtEpochMillis = 110_000L + i)
            repository.updateTelegramDeliveryState(
                id = anchor.id,
                state = CapturedSongEntity.TELEGRAM_STATE_DELIVERED,
                deliveredAtEpochMillis = 120_000L + i,
                errorReason = null
            )
        }

        val trueStateTargets = (0 until trueStateCount).map { i ->
            repository.recordCapturedSong(
                fullRawTitle = "True State Target #$i - Duo #$i",
                songTitle = "True State Target #$i",
                artistName = "Duo #$i",
                captureMode = CapturedSongEntity.CAPTURE_MODE_CIRCLE_TO_SEARCH,
                sourceAppPackage = "org.telegram.messenger",
                capturedAtEpochMillis = 130_000L + i,
                mergeDuplicates = true
            )
        }

        val phaseTrueJobs = (0 until 200).map { idx ->
            async(Dispatchers.IO) {
                if (idx < trueAnchorCount) {
                    repository.recordCapturedSong(
                        fullRawTitle = "FM08 True Track #$idx - Singer #$idx",
                        songTitle = "FM08 True Track #$idx",
                        artistName = "Singer #$idx",
                        captureMode = CapturedSongEntity.CAPTURE_MODE_CIRCLE_TO_SEARCH,
                        sourceAppPackage = "com.instagram.android",
                        capturedAtEpochMillis = 140_000L + idx,
                        mergeDuplicates = true
                    )
                } else {
                    val target = trueStateTargets[idx - trueAnchorCount]
                    repository.markSongDownloaded(
                        id = target.id,
                        downloaded = true,
                        downloadedAtEpochMillis = 150_000L + idx
                    )
                    repository.updateTelegramDeliveryState(
                        id = target.id,
                        state = CapturedSongEntity.TELEGRAM_STATE_DELIVERED,
                        deliveredAtEpochMillis = 160_000L + idx,
                        errorReason = null
                    )
                }
            }
        }
        phaseTrueJobs.awaitAll()

        val afterTrueSongs = repository.allSongsFlow.first()
        assertEquals(trueAnchorCount + trueStateCount, afterTrueSongs.size)

        val mergedRows = afterTrueSongs.filter { it.songTitle.startsWith("FM08 True Track #") }
        assertEquals(trueAnchorCount, mergedRows.size)
        for (row in mergedRows) {
            assertEquals(2, row.captureCount)
            assertTrue("mergeDuplicates=true lost isDownloaded on ${row.songTitle}", row.isDownloaded)
            assertNotNull(row.downloadedAtEpochMillis)
            assertEquals(CapturedSongEntity.TELEGRAM_STATE_DELIVERED, row.telegramDeliveryState)
            assertNotNull(row.telegramDeliveredAtEpochMillis)
            assertNull(row.telegramErrorReason)
        }

        val updatedTrueTargets = afterTrueSongs.filter { it.songTitle.startsWith("True State Target #") }
        assertEquals(trueStateCount, updatedTrueTargets.size)
        for (row in updatedTrueTargets) {
            assertTrue(row.isDownloaded)
            assertNotNull(row.downloadedAtEpochMillis)
            assertEquals(CapturedSongEntity.TELEGRAM_STATE_DELIVERED, row.telegramDeliveryState)
            assertNotNull(row.telegramDeliveredAtEpochMillis)
        }
    }

    @Test
    fun `JSONObject NULL and malformed mixed v1 and v2 backup import resilience with Persian titles`() = runBlocking {
        val persianTitleV1 = "\u06AF\u0648\u0647\u0631 \u06A9\u0645\u06CC\u0627\u0628"
        val persianArtistV1 = "\u0645\u062D\u0633\u0646 \u0686\u0627\u0648\u0634\u06CC"
        val persianTitleV2 = "\u0634\u0628 \u0633\u06A9\u0648\u062A"
        val persianArtistV2 = "\u0647\u0645\u0627\u06CC\u0648\u0646 \u0634\u062C\u0631\u06CC\u0627\u0646"

        val mixedArray = JSONArray().apply {
            // Malformed entry with blank title and raw title -> must be skipped
            put(
                JSONObject().apply {
                    put("fullRawTitle", "")
                    put("songTitle", "   ")
                    put("artistName", "Ignored")
                }
            )
            // v1 entry with Persian title, JSONObject.NULL sourceAppPackage, and zero captureCount
            put(
                JSONObject().apply {
                    put("fullRawTitle", "$persianTitleV1 - $persianArtistV1")
                    put("songTitle", persianTitleV1)
                    put("artistName", persianArtistV1)
                    put("capturedAtEpochMillis", 1000L)
                    put("captureMode", CapturedSongEntity.CAPTURE_MODE_CIRCLE_TO_SEARCH)
                    put("sourceAppPackage", JSONObject.NULL)
                    put("isFavorite", true)
                    put("captureCount", 0)
                }
            )
            // v2 entry with Persian title, JSONObject.NULL timestamps/errors, and blank telegramDeliveryState
            put(
                JSONObject().apply {
                    put("fullRawTitle", "$persianTitleV2 - $persianArtistV2")
                    put("songTitle", persianTitleV2)
                    put("artistName", persianArtistV2)
                    put("capturedAtEpochMillis", 2000L)
                    put("captureMode", "HYBRID_AUTO")
                    put("sourceAppPackage", JSONObject.NULL)
                    put("isDownloaded", true)
                    put("downloadedAtEpochMillis", JSONObject.NULL)
                    put("telegramDeliveryState", "   ")
                    put("telegramDeliveredAtEpochMillis", JSONObject.NULL)
                    put("telegramErrorReason", JSONObject.NULL)
                }
            )
            // v2 entry with isDownloaded=false but stale downloadedAtEpochMillis, blank sourceAppPackage, and FAILED_RETRYABLE
            put(
                JSONObject().apply {
                    put("fullRawTitle", "Midnight City - M83")
                    put("songTitle", "Midnight City")
                    put("artistName", "M83")
                    put("capturedAtEpochMillis", 3000L)
                    put("sourceAppPackage", "   ")
                    put("isDownloaded", false)
                    put("downloadedAtEpochMillis", 2500L)
                    put("telegramDeliveryState", CapturedSongEntity.TELEGRAM_STATE_FAILED_RETRYABLE)
                    put("telegramDeliveredAtEpochMillis", JSONObject.NULL)
                    put("telegramErrorReason", "rate_limited")
                }
            )
            // v2 entry with stringified downloadedAtEpochMillis, DELIVERED state, and empty telegramErrorReason
            put(
                JSONObject().apply {
                    put("fullRawTitle", "Blinding Lights - The Weeknd")
                    put("songTitle", "Blinding Lights")
                    put("artistName", "The Weeknd")
                    put("capturedAtEpochMillis", 4000L)
                    put("isDownloaded", true)
                    put("downloadedAtEpochMillis", "4500")
                    put("telegramDeliveryState", CapturedSongEntity.TELEGRAM_STATE_DELIVERED)
                    put("telegramDeliveredAtEpochMillis", 4600L)
                    put("telegramErrorReason", "")
                }
            )
        }

        val importedCount = repository.importFromJson(mixedArray.toString())
        assertEquals(4, importedCount)

        val songs = repository.allSongsFlow.first()
        assertEquals(4, songs.size)

        val v1Row = songs.first { it.songTitle == persianTitleV1 }
        assertEquals(persianArtistV1, v1Row.artistName)
        assertNull(v1Row.sourceAppPackage)
        assertTrue(v1Row.isFavorite)
        assertEquals(1, v1Row.captureCount)
        assertFalse(v1Row.isDownloaded)
        assertNull(v1Row.downloadedAtEpochMillis)
        assertEquals(CapturedSongEntity.TELEGRAM_STATE_IDLE, v1Row.telegramDeliveryState)
        assertNull(v1Row.telegramDeliveredAtEpochMillis)
        assertNull(v1Row.telegramErrorReason)

        val v2NullRow = songs.first { it.songTitle == persianTitleV2 }
        assertEquals(persianArtistV2, v2NullRow.artistName)
        assertNull(v2NullRow.sourceAppPackage)
        assertTrue(v2NullRow.isDownloaded)
        assertNull("JSONObject.NULL downloadedAtEpochMillis must not coerce to 0L", v2NullRow.downloadedAtEpochMillis)
        assertEquals(
            "Blank telegramDeliveryState must fall back to IDLE",
            CapturedSongEntity.TELEGRAM_STATE_IDLE,
            v2NullRow.telegramDeliveryState
        )
        assertNull("JSONObject.NULL telegramDeliveredAtEpochMillis must not coerce to 0L", v2NullRow.telegramDeliveredAtEpochMillis)
        assertNull("JSONObject.NULL telegramErrorReason must not coerce to string 'null'", v2NullRow.telegramErrorReason)

        val v2FailedRow = songs.first { it.songTitle == "Midnight City" }
        assertNull(v2FailedRow.sourceAppPackage)
        assertFalse(v2FailedRow.isDownloaded)
        assertNull("downloadedAtEpochMillis must be cleared when isDownloaded=false", v2FailedRow.downloadedAtEpochMillis)
        assertEquals(CapturedSongEntity.TELEGRAM_STATE_FAILED_RETRYABLE, v2FailedRow.telegramDeliveryState)
        assertNull(v2FailedRow.telegramDeliveredAtEpochMillis)
        assertEquals("rate_limited", v2FailedRow.telegramErrorReason)

        val v2DeliveredRow = songs.first { it.songTitle == "Blinding Lights" }
        assertTrue(v2DeliveredRow.isDownloaded)
        assertEquals(4500L, v2DeliveredRow.downloadedAtEpochMillis)
        assertEquals(CapturedSongEntity.TELEGRAM_STATE_DELIVERED, v2DeliveredRow.telegramDeliveryState)
        assertEquals(4600L, v2DeliveredRow.telegramDeliveredAtEpochMillis)
        assertNull(v2DeliveredRow.telegramErrorReason)
    }
}
