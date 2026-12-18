package io.github.ahmadzmvd.catchapp

import android.app.Application
import android.content.Context
import android.os.Environment
import android.provider.MediaStore.Audio.Media
import io.github.ahmadzmvd.catchapp.data.local.CapturedSongEntity
import io.github.ahmadzmvd.catchapp.music.LocalAudioStorageAdapter
import io.github.ahmadzmvd.catchapp.music.LocalMediaStoreSink
import io.github.ahmadzmvd.catchapp.music.SinkResult
import io.github.ahmadzmvd.catchapp.music.TrackMatcher
import io.github.ahmadzmvd.catchapp.telegram.ResolvedTrackMetadata
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class Phase3LocalMediaStoreAndUnifiedDownloadTest {
    @get:Rule val temp = TemporaryFolder()
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val metadata = ResolvedTrackMetadata("A/B", "Band", source = "fixture")
    private val key = TrackMatcher.buildCanonicalTrackKey("Band", "A/B")
    private val bytes = "ID3".toByteArray() + ByteArray(180_000) { it.toByte() }
    private val input by lazy { temp.newFile().apply { writeBytes(bytes) } }

    private fun install() = Robolectric.buildContentProvider(AudioRows::class.java).create("media").get()
    private suspend fun save(
        sink: LocalMediaStoreSink,
        track: String = key,
        mime: String = "audio/mpeg",
        progress: ((Int) -> Unit)? = null
    ) = sink.deliverAudioFile(track, "job", input, mime, metadata, null, progress)

    @Test
    @Config(application = CatchApplication::class)
    fun localWorkerCommitsOnlyLocalColumnsAfterReadableHit() = runBlocking {
        install()
        val catch = app as CatchApplication
        val repo = catch.songRepository
        val id = repo.insertSongDirect(CapturedSongEntity(0, "A/B", "A/B", "Band",
            telegramDeliveryState = CapturedSongEntity.TELEGRAM_STATE_DELIVERED, telegramDeliveredAtEpochMillis = 374L))
        assertEquals(SinkResult.Delivered(false), save(catch.localAudio))
        val worker = androidx.work.testing.TestListenableWorkerBuilder<io.github.ahmadzmvd.catchapp.music.LocalDownloadWorker>(app)
            .setInputData(androidx.work.workDataOf("song_id" to id)).build()
        val result = worker.doWork()
        assertTrue(result is androidx.work.ListenableWorker.Result.Success)
        val saved = requireNotNull(repo.getSongById(id))
        assertTrue(saved.isDownloaded)
        assertNotNull(saved.downloadedAtEpochMillis)
        assertEquals(374L, saved.telegramDeliveredAtEpochMillis)
        assertEquals(CapturedSongEntity.TELEGRAM_STATE_DELIVERED, saved.telegramDeliveryState)
    }

    @Test fun progressIsMappedOnlyOncePerDestination() {
        for (local in listOf(false, true)) {
            val download = (0..100).map {
                io.github.ahmadzmvd.catchapp.music.workerProgress(
                    io.github.ahmadzmvd.catchapp.music.AcquisitionStage.Downloading(it), local)!!.getInt("pct", -1)
            }
            val deliver = (0..100).map {
                io.github.ahmadzmvd.catchapp.music.workerProgress(
                    io.github.ahmadzmvd.catchapp.music.AcquisitionStage.Uploading(it), local)!!.getInt("pct", -1)
            }
            assertEquals(if (local) 35 else 40, download.first())
            assertEquals(if (local) 78 else 70, download.last())
            assertEquals(if (local) 85 else 80, deliver.first())
            assertEquals(98, deliver.last())
            assertEquals((download + deliver).sorted(), download + deliver)
        }
    }

    @Test fun changedMetadataSurvivesRestartAndStaleMarksCannotCreateHits() = runBlocking {
        val rows = install()
        val sink = LocalMediaStoreSink(app).forTrack("Original", "Original", "Band")
        val progress = mutableListOf<Int>()
        assertEquals(SinkResult.Delivered(false), save(sink, progress = { progress.add(it) }))
        val row = rows.rows.values.single()
        assertEquals("Music/Catch/", row.values.getAsString(Media.RELATIVE_PATH))
        assertTrue(row.values.getAsString(Media.DISPLAY_NAME).endsWith(".mp3"))
        assertEquals("audio/mpeg", row.values.getAsString(Media.MIME_TYPE))
        assertFalse(row.values.containsKey(Media.IS_MUSIC))
        assertFalse(row.values.containsKey(Media.DURATION))
        assertEquals(0, row.values.getAsInteger(Media.IS_PENDING))
        assertArrayEquals(bytes, row.file.readBytes())
        assertEquals(listOf(1, 0), rows.transitions)
        assertEquals(100, progress.last())
        assertTrue(progress.size > 1 && progress.zipWithNext().all { it.first <= it.second })
        val reopened = LocalMediaStoreSink(app)
        val captured = CapturedSongEntity(1, "Original", "Original", "Band")
        val history = listOf(captured, captured.copy(id = 2, songTitle = "A/B")) +
            (3L..1003L).map { captured.copy(id = it, songTitle = "Other $it", isDownloaded = true) }
        val before = rows.queries
        assertEquals(setOf(1L, 2L), reopened.savedIds(history))
        assertEquals(before + 1, rows.queries)
        assertTrue(reopened.isSaved("Original", "Original", "Band"))
        assertFalse(reopened.isSaved("Original (Live)", "Original", "Band"))
        row.values.put(Media.IS_PENDING, 1)
        assertFalse(reopened.isSaved("Original", "Original", "Band"))
        row.values.put(Media.IS_PENDING, 0)
        row.values.put(Media.RELATIVE_PATH, "Music/Other/")
        assertFalse(reopened.isSaved("Original", "Original", "Band"))
        row.values.put(Media.RELATIVE_PATH, "Music/Catch/")
        rows.denyReads = true
        assertFalse(reopened.isSaved("Original", "Original", "Band"))
        rows.denyReads = false
        row.file.writeBytes(ByteArray(0))
        assertFalse(reopened.isSaved("Original", "Original", "Band"))
        assertTrue(row.file.delete())
        assertEquals(emptySet<Long>(), reopened.savedIds(history))
    }

    @Test fun interruptedWritesAreRecoveredWithoutTouchingPublishedOrUnownedRows() = runBlocking {
        val rows = install()
        val sink = LocalMediaStoreSink(app)
        val foreign = rows.seed("foreign.mp3", pending = true)
        assertTrue(save(sink) is SinkResult.Delivered)
        rows.denyDeletes = true
        rows.failPublish = true
        assertTrue(save(sink, "another") is SinkResult.Failed)
        assertEquals(3, rows.rows.size)
        rows.denyDeletes = false
        LocalMediaStoreSink(app).recoverPending()
        assertEquals(2, rows.rows.size)
        assertTrue(rows.rows.containsValue(foreign))
        assertTrue(sink.isSaved("A/B", "A/B", "Band"))
        assertArrayEquals(bytes, rows.rows.values.single { it !== foreign }.file.readBytes())
    }

    @Test fun copyCancellationAndShortCopiesRollBackBeforePublication() = runBlocking {
        val rows = install()
        val sink = LocalMediaStoreSink(app)
        try {
            save(sink, progress = { throw CancellationException("stop") })
            fail("lost cancellation")
        } catch (e: CancellationException) {
            assertEquals("stop", e.message)
        }
        assertTrue(rows.rows.isEmpty())
        rows.truncateOnValidation = true
        assertTrue(save(sink) is SinkResult.Failed)
        assertTrue(rows.rows.isEmpty())
        rows.truncateOnValidation = false
        rows.failPublish = true
        assertTrue(save(sink) is SinkResult.Failed)
        assertTrue(rows.rows.isEmpty())
        assertFalse(rows.transitions.contains(0))
    }

    @Test fun rejectsMimeOrContainerMismatchAndRetainsDistinctSanitizationCollisions() = runBlocking {
        val rows = install()
        val sink = LocalMediaStoreSink(app)
        assertTrue(save(sink, mime = "audio/mp4") is SinkResult.Failed)
        input.writeBytes(byteArrayOf(0x1a, 0x45, -33, -93))
        assertTrue(save(sink) is SinkResult.Failed)
        assertTrue(rows.rows.isEmpty())
        input.writeBytes("\u0000\u0000\u0000\u0018ftypM4A ".toByteArray() + ByteArray(600))
        assertTrue(save(sink, mime = "audio/mp4") is SinkResult.Delivered)
        assertTrue(save(sink, "other canonical track", "audio/mp4") is SinkResult.Delivered)
        val names = rows.rows.values.map { it.values.getAsString(Media.DISPLAY_NAME) }
        assertEquals(2, names.distinct().size)
        assertTrue(names.all { it.endsWith(".m4a") && '/' !in it })
    }

    @Test fun concurrentCanonicalWritesAcrossSinksPublishOnce() = runBlocking {
        val rows = install()
        val calls = (1..12).map { async(Dispatchers.Default) { save(LocalMediaStoreSink(app)) } }.awaitAll()
        assertEquals(12, calls.filterIsInstance<SinkResult.Delivered>().size)
        assertEquals(1, calls.count { it is SinkResult.Delivered && !it.cacheHit })
        assertEquals(1, rows.rows.size)
        assertEquals(listOf(1, 0), rows.transitions)
    }

    @Test fun api28UsesAppSpecificMusicAndNeverOverwritesAnotherFile() = runBlocking {
        val sink = LocalMediaStoreSink(LocalAudioStorageAdapter(app, 28))
        val folder = File(app.getExternalFilesDir(Environment.DIRECTORY_MUSIC), "Catch")
        assertTrue(save(sink) is SinkResult.Delivered)
        val file = folder.listFiles()!!.single()
        assertArrayEquals(bytes, file.readBytes())
        file.writeBytes(ByteArray(0))
        assertTrue(save(sink) is SinkResult.Delivered)
        assertEquals(0L, file.length())
        assertEquals(2, folder.listFiles()!!.size)
        assertTrue(sink.isSaved("A/B", "A/B", "Band"))
        assertFalse(folder.listFiles()!!.any { it.name.endsWith(".part") })
    }
}
