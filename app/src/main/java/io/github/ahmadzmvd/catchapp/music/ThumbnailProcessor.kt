package io.github.ahmadzmvd.catchapp.music

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Downloads and prepares Telegram Bot API compliant JPEG album art thumbnails:
 * - Bounded `<= 2 MB` download with `3s` timeout.
 * - Proportional downscale to `<= 320x320` px.
 * - JPEG compression stepping quality `85 -> 70 -> 55 -> 40` until `< 200_000` bytes.
 * - Fails safely to `null` on missing, unreachable, oversized, or corrupt artwork.
 */
class ThumbnailProcessor(
    private val okHttpClient: OkHttpClient,
    private val fetchTimeoutMs: Long = DEFAULT_FETCH_TIMEOUT_MS
) {

    suspend fun fetchAndProcessThumbnail(artworkUrl: String?): ByteArray? = withContext(Dispatchers.IO) {
        val url = artworkUrl?.trim().orEmpty()
        if (url.isEmpty()) return@withContext null

        val rawBytes = downloadBounded(url) ?: return@withContext null
        processThumbnailBytes(rawBytes)
    }

    fun processThumbnailBytes(rawBytes: ByteArray): ByteArray? {
        if (rawBytes.isEmpty() || rawBytes.size > MAX_DOWNLOAD_BYTES) {
            return null
        }
        if (!hasSupportedImageMagic(rawBytes)) {
            return null
        }

        var decoded: Bitmap? = null
        var scaled: Bitmap? = null
        return try {
            decoded = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size) ?: return null
            val srcW = decoded.width
            val srcH = decoded.height
            if (srcW <= 0 || srcH <= 0) {
                return null
            }

            val targetBitmap = if (srcW > MAX_DIMENSION_PX || srcH > MAX_DIMENSION_PX) {
                val scale = MAX_DIMENSION_PX.toFloat() / max(srcW, srcH).toFloat()
                val dstW = (srcW * scale).roundToInt().coerceIn(1, MAX_DIMENSION_PX)
                val dstH = (srcH * scale).roundToInt().coerceIn(1, MAX_DIMENSION_PX)
                scaled = Bitmap.createScaledBitmap(decoded, dstW, dstH, true)
                scaled
            } else {
                decoded
            }

            compressUnderBudget(targetBitmap)
        } catch (_: Throwable) {
            null
        } finally {
            if (scaled != null && scaled !== decoded && !scaled.isRecycled) {
                scaled.recycle()
            }
            if (decoded != null && !decoded.isRecycled) {
                decoded.recycle()
            }
        }
    }

    private fun hasSupportedImageMagic(bytes: ByteArray): Boolean {
        if (bytes.size < 4) return false
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        val b2 = bytes[2].toInt() and 0xFF
        val b3 = bytes[3].toInt() and 0xFF
        // JPEG: FF D8 FF
        if (b0 == 0xFF && b1 == 0xD8 && b2 == 0xFF) return true
        // PNG: 89 50 4E 47
        if (b0 == 0x89 && b1 == 0x50 && b2 == 0x4E && b3 == 0x47) return true
        // WebP: RIFF....WEBP
        if (bytes.size >= 12 &&
            b0 == 0x52 && b1 == 0x49 && b2 == 0x46 && b3 == 0x46 &&
            bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte()
        ) return true
        // GIF8
        if (b0 == 0x47 && b1 == 0x49 && b2 == 0x46 && b3 == 0x38) return true
        // BMP: BM
        if (b0 == 0x42 && b1 == 0x4D) return true
        return false
    }

    private fun compressUnderBudget(bitmap: Bitmap): ByteArray? {
        for (quality in QUALITY_STEPS) {
            val out = ByteArrayOutputStream()
            val ok = bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
            if (!ok) continue
            val bytes = out.toByteArray()
            if (bytes.isNotEmpty() && bytes.size < MAX_JPEG_BYTES) {
                return bytes
            }
        }
        return null
    }

    private fun downloadBounded(url: String): ByteArray? {
        val client = okHttpClient.newBuilder()
            .callTimeout(fetchTimeoutMs, TimeUnit.MILLISECONDS)
            .build()

        val request = Request.Builder()
            .url(url)
            .get()
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val body = response.body ?: return null
                val declaredLen = body.contentLength()
                if (declaredLen > MAX_DOWNLOAD_BYTES) return null

                val out = ByteArrayOutputStream()
                val buf = ByteArray(8 * 1024)
                var total = 0
                body.byteStream().use { input ->
                    while (true) {
                        val read = input.read(buf)
                        if (read < 0) break
                        total += read
                        if (total > MAX_DOWNLOAD_BYTES) return null
                        out.write(buf, 0, read)
                    }
                }
                if (total <= 0) null else out.toByteArray()
            }
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    companion object {
        const val MAX_DOWNLOAD_BYTES = 2 * 1024 * 1024
        const val MAX_DIMENSION_PX = 320
        const val MAX_JPEG_BYTES = 200_000
        const val DEFAULT_FETCH_TIMEOUT_MS = 3_000L
        val QUALITY_STEPS = intArrayOf(85, 70, 55, 40)
    }
}
