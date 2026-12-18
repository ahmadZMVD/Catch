package io.github.ahmadzmvd.catchapp.music

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.MediaStore.Audio.Media
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.UUID

/** Called on the sink's IO dispatcher. Only a private, journaled staging name can be reclaimed. */
class LocalAudioStorageAdapter(
    context: Context,
    private val sdk: Int = Build.VERSION.SDK_INT
) {
    private val app = context.applicationContext
    private val resolver get() = app.contentResolver
    private val journal by lazy { app.getSharedPreferences("local_audio_v1", Context.MODE_PRIVATE) }
    private val scoped get() = sdk >= 29
    private val collection get() = Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    private val directory get() = File(
        app.getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: throw IOException("Music unavailable"),
        "Catch"
    )

    internal fun alias(key: String): String = journal.getString("alias.$key", null) ?: key

    internal fun remember(queryKey: String?, canonicalKey: String) {
        if (queryKey != null && queryKey != canonicalKey && alias(queryKey) != canonicalKey) {
            if (!journal.edit().putString("alias.$queryKey", canonicalKey).commit()) {
                throw IOException("Could not record local track identity")
            }
        }
    }

    /** Return only matching, readable, already published files. One collection query per batch. */
    internal fun available(tokens: Set<String>): Set<String> {
        if (tokens.isEmpty()) return emptySet()
        val found = mutableSetOf<String>()
        fun inspect(name: String, open: () -> InputStream?) {
            val match = SUFFIX.find(name) ?: return
            val token = match.groupValues[1]
            if (token !in tokens || token in found) return
            try {
                val format = open()?.use { LocalAudioFormat.detect(it) }
                if (format?.extension == match.groupValues[2]) found.add(token)
            } catch (_: IOException) {
                // A missing or unreadable file does not verify a historical mark.
            } catch (_: SecurityException) {
                // Access may be revoked between query and open.
            }
        }
        if (!scoped) {
            directory.listFiles()?.forEach { file ->
                if (file.isFile && file.length() > 0L) inspect(file.name) { file.inputStream() }
            }
        } else {
            val projection = arrayOf(Media._ID, Media.DISPLAY_NAME, Media.SIZE, Media.IS_PENDING, Media.RELATIVE_PATH)
            val rows = resolver.query(
                collection, projection, "${Media.RELATIVE_PATH} = ? AND ${Media.IS_PENDING} = 0",
                arrayOf(PATH), null
            ) ?: throw IOException("Cannot query saved audio")
            rows.use {
                while (it.moveToNext()) {
                    if (it.getLong(2) <= 0L || it.getInt(3) != 0 || it.getString(4) != PATH) continue
                    inspect(it.getString(1) ?: continue) {
                        resolver.openInputStream(ContentUris.withAppendedId(collection, it.getLong(0)))
                    }
                }
            }
        }
        return found
    }

    internal suspend fun publish(
        name: String,
        format: LocalAudioFormat,
        expectedBytes: Long,
        write: suspend (OutputStream) -> Unit
    ) {
        val staging = if (scoped) "catch-${UUID.randomUUID()}.${format.extension}"
            else "catch-${UUID.randomUUID()}.part"
        // Record before insert, including the narrow crash window before the provider returns an ID.
        synchronized(active) {
            if (!journal.edit().putBoolean("pending.$staging", scoped).commit()) {
                throw IOException("Cannot record pending write")
            }
            active.add(staging)
        }
        var published = false
        try {
            if (scoped) {
                val values = ContentValues().apply {
                    put(Media.DISPLAY_NAME, staging)
                    put(Media.MIME_TYPE, format.mime)
                    put(Media.RELATIVE_PATH, PATH)
                    put(Media.IS_PENDING, 1)
                }
                val uri = resolver.insert(collection, values) ?: throw IOException("Insert failed")
                val output = resolver.openOutputStream(uri, "w") ?: throw IOException("Open failed")
                output.use { write(it) }
                val stored = resolver.openFileDescriptor(uri, "r")?.use { it.statSize }
                if (stored != expectedBytes) throw IOException("Incomplete MediaStore write")
                currentCoroutineContext().ensureActive()
                val finish = ContentValues().apply {
                    put(Media.DISPLAY_NAME, name)
                    put(Media.IS_PENDING, 0)
                }
                if (resolver.update(uri, finish, null, null) != 1) throw IOException("Publish failed")
            } else {
                val folder = directory
                if (!folder.isDirectory && !folder.mkdirs() && !folder.isDirectory) {
                    throw IOException("Music directory unavailable")
                }
                val source = File(folder, staging)
                source.outputStream().use { write(it) }
                if (source.length() != expectedBytes) throw IOException("Incomplete file")
                currentCoroutineContext().ensureActive()
                var target = File(folder, name)
                var number = 1
                while (target.exists()) {
                    target = File(folder, name.substringBeforeLast('.') + " (${number++})." + format.extension)
                }
                Files.move(source.toPath(), target.toPath())
            }
            published = true
        } finally {
            withContext(NonCancellable) {
                try {
                    finishOperation(staging, scoped, published)
                } finally {
                    synchronized(active) { active.remove(staging) }
                }
            }
        }
    }

    internal fun recover() {
        synchronized(active) {
            for ((key, value) in journal.all) {
                if (!key.startsWith("pending.") || value !is Boolean) continue
                val name = key.removePrefix("pending.")
                if (name !in active && STAGING.matches(name)) finishOperation(name, value, false)
            }
        }
    }

    private fun finishOperation(name: String, shared: Boolean, published: Boolean) {
        try {
            if (!published) {
                if (shared) {
                    if (!scoped || !deletePending(name)) return
                } else {
                    val file = File(directory, name)
                    if (file.exists() && !file.delete()) return
                }
            }
            journal.edit().remove("pending.$name").commit()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Retain the journal record when the provider or volume is temporarily unavailable.
        }
    }

    @Suppress("DEPRECATION")
    private fun deletePending(name: String): Boolean {
        val pending = MediaStore.setIncludePending(collection)
        val projection = arrayOf(Media._ID, Media.DISPLAY_NAME, Media.IS_PENDING, Media.RELATIVE_PATH)
        val rows = resolver.query(
            pending, projection,
            "${Media.RELATIVE_PATH} = ? AND ${Media.IS_PENDING} = 1 AND ${Media.DISPLAY_NAME} = ?",
            arrayOf(PATH, name), null
        ) ?: return false
        val owned = mutableListOf<Uri>()
        rows.use {
            while (it.moveToNext()) {
                if (it.getString(1) == name && it.getInt(2) == 1 && it.getString(3) == PATH) {
                    owned.add(ContentUris.withAppendedId(collection, it.getLong(0)))
                }
            }
        }
        return owned.all {
            resolver.delete(it, "${Media.IS_PENDING} = 1 AND ${Media.DISPLAY_NAME} = ?", arrayOf(name)) == 1
        }
    }

    private companion object {
        const val PATH = "Music/Catch/"
        val STAGING = Regex("catch-[0-9a-f-]{36}\\.(mp3|m4a|part)")
        val SUFFIX = Regex(" - ([0-9a-f]{24})(?: \\([0-9]+\\))?\\.(mp3|m4a)$")
        val active = mutableSetOf<String>()
    }
}
