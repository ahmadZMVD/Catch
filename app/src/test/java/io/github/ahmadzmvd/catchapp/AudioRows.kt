package io.github.ahmadzmvd.catchapp

import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore.Audio.Media
import java.io.File
import java.io.FileNotFoundException

/** Filesystem-backed provider. Supports the scoped-storage operations used by the real adapter. */
class AudioRows : ContentProvider() {
    data class Row(val values: ContentValues, val file: File)
    val rows = mutableMapOf<Long, Row>()
    val transitions = mutableListOf<Int>()
    var failPublish = false
    var denyDeletes = false
    var denyReads = false
    var truncateOnValidation = false
    var queries = 0
    private var nextId = 0L

    fun seed(name: String, pending: Boolean): Row {
        val values = ContentValues().apply {
            put(Media.DISPLAY_NAME, name)
            put(Media.IS_PENDING, if (pending) 1 else 0)
            put(Media.RELATIVE_PATH, "Music/Catch/")
        }
        return add(values)
    }

    private fun add(values: ContentValues): Row {
        val file = File.createTempFile("row", ".tmp", requireNotNull(context).cacheDir)
        return Row(ContentValues(values), file).also { rows[++nextId] = it }
    }

    override fun onCreate() = true
    override fun getType(uri: Uri) = "audio/mpeg"

    override fun insert(uri: Uri, values: ContentValues?): Uri {
        check(uri.path == "/external_primary/audio/media")
        transitions.add(requireNotNull(values).getAsInteger(Media.IS_PENDING))
        add(values)
        return ContentUris.withAppendedId(uri, nextId)
    }

    override fun query(
        uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?
    ): MatrixCursor {
        queries++
        val columns = requireNotNull(projection)
        val cursor = MatrixCursor(columns)
        val requested = uri.lastPathSegment?.toLongOrNull()
        for ((id, row) in rows) {
            if (requested != null && requested != id) continue
            if (selection?.contains(Media.RELATIVE_PATH) == true &&
                row.values.getAsString(Media.RELATIVE_PATH) != selectionArgs?.first()) continue
            if (selection?.contains(Media.DISPLAY_NAME) == true &&
                row.values.getAsString(Media.DISPLAY_NAME) != selectionArgs?.last()) continue
            val pending = row.values.getAsInteger(Media.IS_PENDING)
            if (selection?.contains("is_pending = 0") == true && pending != 0) continue
            if (selection?.contains("is_pending = 1") == true && pending != 1) continue
            cursor.addRow(columns.map {
                when (it) {
                    Media._ID -> id
                    Media.SIZE -> row.file.length()
                    else -> row.values[it]
                }
            }.toTypedArray())
        }
        return cursor
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val row = rows[ContentUris.parseId(uri)] ?: throw FileNotFoundException()
        if (mode == "r") {
            if (denyReads) throw FileNotFoundException()
            if (truncateOnValidation) row.file.writeBytes(byteArrayOf(1))
        }
        return ParcelFileDescriptor.open(row.file, ParcelFileDescriptor.parseMode(mode))
    }

    override fun update(
        uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?
    ): Int {
        if (failPublish) return 0
        val row = rows[ContentUris.parseId(uri)] ?: return 0
        row.values.putAll(requireNotNull(values))
        transitions.add(row.values.getAsInteger(Media.IS_PENDING))
        return 1
    }

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
        if (denyDeletes) throw SecurityException("fixture denied delete")
        val row = rows[ContentUris.parseId(uri)] ?: return 0
        if (selection != null && row.values.getAsInteger(Media.IS_PENDING) != 1) return 0
        row.file.delete()
        rows.remove(ContentUris.parseId(uri))
        return 1
    }

    fun reset() {
        rows.values.forEach { it.file.delete() }
        rows.clear()
        transitions.clear()
        failPublish = false
        denyDeletes = false
        denyReads = false
        truncateOnValidation = false
    }
}
