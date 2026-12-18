package io.github.ahmadzmvd.catchapp.music

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer

sealed class RemuxResult {
    data class Success(
        val outputFile: File,
        val mimeType: String,
        val remuxed: Boolean
    ) : RemuxResult()

    data class Failed(
        val reason: String,
        val retryable: Boolean = false
    ) : RemuxResult()
}

/**
 * Injectable container remuxing backend. Production uses Android's zero-dependency
 * [PlatformMediaMuxerBackend] (`MediaExtractor` + `MediaMuxer`).
 */
interface RemuxBackend {
    fun remuxAacToM4a(inputFile: File, outputFile: File): Boolean
}

/**
 * Android platform remuxer extracting the `audio/mp4a-latm` (AAC) elementary
 * track into a clean `.m4a` (`MUXER_OUTPUT_MPEG_4`) container with guaranteed resource cleanup.
 */
class PlatformMediaMuxerBackend : RemuxBackend {

    override fun remuxAacToM4a(inputFile: File, outputFile: File): Boolean {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var muxerStarted = false

        try {
            extractor.setDataSource(inputFile.absolutePath)
            var aacTrackIndex = -1
            var aacFormat: MediaFormat? = null
            var sawUnsupportedAudio = false

            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty().lowercase()
                if (mime == AAC_MIME_TYPE) {
                    aacTrackIndex = i
                    aacFormat = format
                    break
                }
                if (mime == OPUS_MIME_TYPE || mime == VORBIS_MIME_TYPE) {
                    sawUnsupportedAudio = true
                }
            }

            if (aacTrackIndex < 0 || aacFormat == null) {
                if (sawUnsupportedAudio) {
                    return false
                }
                return false
            }

            extractor.selectTrack(aacTrackIndex)
            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val dstTrackIndex = muxer.addTrack(aacFormat)
            muxer.start()
            muxerStarted = true

            val buffer = ByteBuffer.allocate(MUXER_BUFFER_BYTES)
            val bufferInfo = MediaCodec.BufferInfo()
            var wroteSample = false

            while (true) {
                buffer.clear()
                val sampleSize = extractor.readSampleData(buffer, 0)
                if (sampleSize < 0) break

                bufferInfo.offset = 0
                bufferInfo.size = sampleSize
                bufferInfo.presentationTimeUs = extractor.sampleTime.coerceAtLeast(0L)
                bufferInfo.flags = extractor.sampleFlags

                muxer.writeSampleData(dstTrackIndex, buffer, bufferInfo)
                wroteSample = true
                extractor.advance()
            }

            if (!wroteSample) {
                return false
            }

            // Flush moov atom cleanly inside try before checking finalized output length
            muxer.stop()
            muxerStarted = false

            return outputFile.exists() && outputFile.length() > 0L
        } catch (_: Throwable) {
            return false
        } finally {
            try {
                if (muxer != null) {
                    if (muxerStarted) {
                        muxer.stop()
                    }
                    muxer.release()
                }
            } catch (_: Throwable) {
                // Ignore teardown error
            }
            try {
                extractor.release()
            } catch (_: Throwable) {
                // Ignore teardown error
            }
        }
    }

    companion object {
        const val AAC_MIME_TYPE = "audio/mp4a-latm"
        private const val OPUS_MIME_TYPE = "audio/opus"
        private const val VORBIS_MIME_TYPE = "audio/vorbis"
        const val MUXER_BUFFER_BYTES = 256 * 1024
    }
}

/**
 * Prepares downloaded audio into a Telegram Bot API compliant `.mp3` or `.m4a` file.
 * Uses pure-Kotlin header fast-path for clean `.mp3` and audio-only `.m4a` files, rejects
 * Opus/Vorbis/WebM cleanly, and delegates video-wrapped MP4 streams to [RemuxBackend].
 */
class AudioRemuxer(
    private val backend: RemuxBackend = PlatformMediaMuxerBackend()
) {

    fun prepareTelegramAudio(
        inputFile: File,
        declaredMimeType: String?,
        outputDir: File
    ): RemuxResult {
        if (!inputFile.exists() || inputFile.length() <= 0L) {
            return RemuxResult.Failed("Input audio file is missing or empty", retryable = false)
        }

        val lowerMime = declaredMimeType.orEmpty().lowercase()
        val header = readHeaderBytes(inputFile, 16)

        if (isUnsupportedCodecOrContainer(lowerMime, header)) {
            return RemuxResult.Failed(
                reason = "Unsupported Opus/WebM/Vorbis stream for Telegram M4A/MP3 audio",
                retryable = false
            )
        }

        // Fast-path 1: MP3 (ID3 header or MPEG frame sync)
        if (isMp3Header(header) || lowerMime.contains("audio/mpeg")) {
            val outMp3 = if (inputFile.extension.equals("mp3", ignoreCase = true)) {
                inputFile
            } else {
                File(outputDir, "deliver_track.mp3").also { target ->
                    inputFile.copyTo(target, overwrite = true)
                }
            }
            return RemuxResult.Success(
                outputFile = outMp3,
                mimeType = "audio/mpeg",
                remuxed = false
            )
        }

        // Fast-path 2: Audio-only ISO BMFF / M4A container (`ftyp` box and non-video MIME)
        val isVideoWrapped = lowerMime.startsWith("video/")
        if (!isVideoWrapped && isIsoBmffM4aHeader(header)) {
            val outM4a = if (inputFile.extension.equals("m4a", ignoreCase = true)) {
                inputFile
            } else {
                File(outputDir, "deliver_track.m4a").also { target ->
                    inputFile.copyTo(target, overwrite = true)
                }
            }
            return RemuxResult.Success(
                outputFile = outM4a,
                mimeType = "audio/mp4",
                remuxed = false
            )
        }

        // Remux via PlatformMediaMuxerBackend (e.g., video/mp4 itag 18 -> audio-only .m4a)
        outputDir.mkdirs()
        val outputFile = File(outputDir, "remuxed_track.m4a")
        if (outputFile.exists()) {
            outputFile.delete()
        }

        val ok = try {
            backend.remuxAacToM4a(inputFile, outputFile)
        } catch (_: Throwable) {
            if (outputFile.exists()) {
                outputFile.delete()
            }
            false
        }
        if (!ok || !outputFile.exists() || outputFile.length() <= 0L) {
            if (outputFile.exists()) {
                outputFile.delete()
            }
            return RemuxResult.Failed(
                reason = "Failed to remux AAC audio track into M4A container",
                retryable = false
            )
        }

        return RemuxResult.Success(
            outputFile = outputFile,
            mimeType = "audio/mp4",
            remuxed = true
        )
    }

    private fun readHeaderBytes(file: File, maxLen: Int): ByteArray {
        val buf = ByteArray(maxLen)
        val read = try {
            FileInputStream(file).use { it.read(buf) }
        } catch (_: Exception) {
            return ByteArray(0)
        }
        return if (read <= 0) ByteArray(0) else buf.copyOf(read)
    }

    internal fun isMp3Header(header: ByteArray): Boolean {
        if (header.size >= 3 &&
            header[0] == 0x49.toByte() &&
            header[1] == 0x44.toByte() &&
            header[2] == 0x33.toByte()
        ) {
            return true
        }
        if (header.size >= 2) {
            val b0 = header[0].toInt() and 0xFF
            val b1 = header[1].toInt() and 0xFF
            if (b0 == 0xFF && (b1 and 0xE0) == 0xE0) {
                return true
            }
        }
        return false
    }

    internal fun isIsoBmffM4aHeader(header: ByteArray): Boolean {
        if (header.size < 12) return false
        return header[4] == 'f'.code.toByte() &&
            header[5] == 't'.code.toByte() &&
            header[6] == 'y'.code.toByte() &&
            header[7] == 'p'.code.toByte()
    }

    private fun isUnsupportedCodecOrContainer(lowerMime: String, header: ByteArray): Boolean {
        if (lowerMime.contains("opus") ||
            lowerMime.contains("vorbis") ||
            lowerMime.contains("webm") ||
            lowerMime.contains("ogg")
        ) {
            return true
        }
        // EBML / WebM magic: 1A 45 DF A3
        if (header.size >= 4 &&
            header[0] == 0x1A.toByte() &&
            header[1] == 0x45.toByte() &&
            header[2] == 0xDF.toByte() &&
            header[3] == 0xA3.toByte()
        ) {
            return true
        }
        // OggS magic: 4F 67 67 53
        if (header.size >= 4 &&
            header[0] == 0x4F.toByte() &&
            header[1] == 0x67.toByte() &&
            header[2] == 0x67.toByte() &&
            header[3] == 0x53.toByte()
        ) {
            return true
        }
        return false
    }
}
