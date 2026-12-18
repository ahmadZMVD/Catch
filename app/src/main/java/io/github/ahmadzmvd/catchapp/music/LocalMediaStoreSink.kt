package io.github.ahmadzmvd.catchapp.music

import android.content.Context
import io.github.ahmadzmvd.catchapp.data.local.CapturedSongEntity
import io.github.ahmadzmvd.catchapp.telegram.ResolvedTrackMetadata
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.text.Normalizer

internal enum class LocalAudioFormat(val extension: String, val mime: String) {
    M4A("m4a", "audio/mp4"),
    MP3("mp3", "audio/mpeg");

    companion object {
        fun detect(input: InputStream): LocalAudioFormat? {
            val header = ByteArray(12)
            var count = 0
            while (count < header.size) {
                val n = input.read(header, count, header.size - count)
                if (n <= 0) return null
                count += n
            }
            return when {
                String(header, 4, 4, Charsets.US_ASCII) == "ftyp" -> M4A
                String(header, 0, 3, Charsets.US_ASCII) == "ID3" -> MP3
                header[0] == (-1).toByte() && header[1].toInt() and 0xe6 == 0xe2 -> MP3
                else -> null
            }
        }
    }
}

class LocalMediaStoreSink(
    private val storage: LocalAudioStorageAdapter,
    private val queryKey: String? = null
) : AudioDeliverySink {
    constructor(context: Context) : this(LocalAudioStorageAdapter(context))

    fun forTrack(fullRawTitle: String, songTitle: String, artistName: String) =
        LocalMediaStoreSink(storage, keyFor(fullRawTitle, songTitle, artistName))

    suspend fun recoverPending() = withContext(Dispatchers.IO) { storage.recover() }

    suspend fun isSaved(fullRawTitle: String, songTitle: String, artistName: String): Boolean =
        withContext(Dispatchers.IO) {
            lookup(listOf(keyFor(fullRawTitle, songTitle, artistName))).isNotEmpty()
        }

    suspend fun savedIds(songs: List<CapturedSongEntity>): Set<Long> = withContext(Dispatchers.IO) {
        val keys = songs.associate { it.id to keyFor(it.fullRawTitle, it.songTitle, it.artistName) }
        val verified = lookup(keys.values)
        keys.filterValues { it in verified }.keys
    }

    private fun lookup(keys: Collection<String>): Set<String> {
        val candidates = keys.associateWith { token(storage.alias(it)) }
        return try {
            val found = storage.available(candidates.values.toSet())
            candidates.filterValues { it in found }.keys
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptySet()
        }
    }

    override suspend fun tryCacheFastPath(
        trackKey: String,
        idempotencyKey: String,
        title: String,
        performer: String,
        durationSec: Int?
    ): SinkResult = access {
        val key = storage.alias(trackKey)
        if (storage.available(setOf(token(key))).isEmpty()) return@access SinkResult.CacheMiss
        storage.remember(queryKey, key)
        SinkResult.Delivered(cacheHit = true, deduped = true)
    }

    override suspend fun deliverAudioFile(
        trackKey: String,
        idempotencyKey: String,
        audioFile: File,
        mimeType: String,
        metadata: ResolvedTrackMetadata,
        thumbnailJpeg: ByteArray?,
        onProgress: ((Int) -> Unit)?
    ): SinkResult = access {
        val length = audioFile.length()
        val format = audioFile.inputStream().use { LocalAudioFormat.detect(it) }
        if (format == null || !format.mime.equals(mimeType.substringBefore(';').trim(), true)) {
            return@access SinkResult.Failed("Unsupported audio container or MIME type", false)
        }
        val name = fileName(metadata.artist, metadata.title, trackKey, format.extension)
        locks[trackKey.hashCode() and (locks.size - 1)].withLock {
            currentCoroutineContext().ensureActive()
            val found = storage.available(setOf(token(trackKey))).isNotEmpty()
            // A durable alias alone never proves availability. Persist before the publication boundary.
            storage.remember(queryKey, trackKey)
            if (found) return@withLock SinkResult.Delivered(cacheHit = true, deduped = true)
            storage.publish(name, format, length) { output ->
                audioFile.inputStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    var copied = 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        copied += n
                        onProgress?.invoke((copied * 100 / length).coerceAtMost(99).toInt())
                    }
                    if (copied != length) throw IOException("Audio size changed during transfer")
                }
            }
            onProgress?.invoke(100)
            SinkResult.Delivered(cacheHit = false)
        }
    }

    private suspend fun access(block: suspend () -> SinkResult): SinkResult = withContext(Dispatchers.IO) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (_: SecurityException) {
            SinkResult.Failed("Storage access denied", false)
        } catch (_: Exception) {
            SinkResult.Failed("Storage unavailable or write failed", true)
        }
    }

    companion object {
        private val locks = Array(64) { Mutex() }
        private val unsafe = Regex("""[\p{Cc}\p{Cs}\p{Z}<>:"/\\|?*\u202A-\u202E\u2066-\u2069]+|\.{2,}""")
        private val separators = Regex("""(?:\s*[-_]\s*){2,}""")
        private val whitespace = Regex("""\s+""")
        private val reserved = Regex("""(?i)(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(?:\..*)?""")

        private fun keyFor(raw: String, song: String, artist: String): String {
            val title = song.ifBlank { raw }.trim()
            val tags = TrackMatcher.extractVariantTags(raw).ifEmpty { TrackMatcher.extractVariantTags(title) }
            return TrackMatcher.buildCanonicalTrackKey(artist.trim(), title, tags)
        }

        private fun token(key: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray())
            val hex = "0123456789abcdef"
            return buildString {
                for (i in 0 until 12) {
                    append(hex[(digest[i].toInt() and 255) ushr 4])
                    append(hex[digest[i].toInt() and 15])
                }
            }
        }

        internal fun fileName(artist: String, title: String, trackKey: String, extension: String): String {
            require(extension == "mp3" || extension == "m4a")
            fun clean(raw: String): String {
                val normalized = Normalizer.normalize(raw, Normalizer.Form.NFC)
                val safe = unsafe.replace(normalized, " ").replace(separators, "-")
                    .replace(whitespace, " ").trim(' ', '.', '-', '_')
                return if (reserved.matches(safe)) "_$safe" else safe
            }
            val base = listOf(clean(artist), clean(title)).filter { it.isNotBlank() }.joinToString(" - ")
            val suffix = " - " + token(trackKey)
            val prefix = StringBuilder()
            var bytes = 0
            while (prefix.length < base.length) {
                val point = base.codePointAt(prefix.length)
                val width = Character.charCount(point)
                bytes += when {
                    point < 0x80 -> 1
                    point < 0x800 -> 2
                    point < 0x10000 -> 3
                    else -> 4
                }
                if (prefix.length + width + suffix.length > 120 || bytes + suffix.length > 220) break
                prefix.appendCodePoint(point)
            }
            return prefix.toString().trimEnd(' ', '.', '-', '_').ifEmpty { "Track" } + suffix + "." + extension
        }
    }
}
