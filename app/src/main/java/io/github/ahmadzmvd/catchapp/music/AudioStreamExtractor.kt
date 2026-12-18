package io.github.ahmadzmvd.catchapp.music

import io.github.ahmadzmvd.catchapp.util.executeCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlin.coroutines.coroutineContext

sealed class StreamDownloadResult {
    data class Success(
        val file: File,
        val mimeType: String,
        val byteCount: Long,
        val sourceProfile: String
    ) : StreamDownloadResult()

    data class PayloadTooLarge(
        val reason: String = AudioStreamExtractor.OVERSIZED_TRACK_ERROR
    ) : StreamDownloadResult()

    data class Failed(
        val reason: String,
        val retryable: Boolean = true
    ) : StreamDownloadResult()
}

/**
 * Resolves and downloads the best playable AAC-in-MP4/M4A or MP3 audio stream while strictly
 * enforcing the pre-upload `< 48 MiB` (`50_331_648L` bytes) Bot API headroom guard both before
 * and during streaming download.
 */
class AudioStreamExtractor(
    private val okHttpClient: OkHttpClient,
    private val innerTubeClient: InnerTubeClient,
    private val secondarySources: List<SecondaryAudioSource> = emptyList(),
    private val maxAudioBytes: Long = MAX_TELEGRAM_AUDIO_BYTES
) {

    fun selectPreferredStreams(candidates: List<AudioStreamCandidate>): List<AudioStreamCandidate> {
        return candidates
            .filter { it.url.isNotBlank() }
            .sortedWith(
                compareBy<AudioStreamCandidate> { streamPriorityBucket(it) }
                    .thenByDescending { it.bitrateBps }
            )
    }

    private fun streamPriorityBucket(candidate: AudioStreamCandidate): Int {
        val knownOversized = candidate.contentLengthBytes != null && candidate.contentLengthBytes > maxAudioBytes
        val lower = candidate.mimeType.lowercase()
        val isPureAudioMp4 = lower.startsWith("audio/mp4") ||
            candidate.itag == AudioStreamCandidate.ITAG_M4A_128 ||
            candidate.itag == AudioStreamCandidate.ITAG_M4A_48
        val isProgressiveAac = candidate.itag == AudioStreamCandidate.ITAG_MP4_360P_AAC
        val isMp3 = candidate.isMp3

        return when {
            !knownOversized && isPureAudioMp4 -> 0
            !knownOversized && isMp3 -> 1
            !knownOversized && isProgressiveAac -> 2
            !knownOversized -> 3
            isPureAudioMp4 -> 4
            isMp3 -> 5
            isProgressiveAac -> 6
            else -> 7
        }
    }

    suspend fun downloadBestStream(
        videoId: String?,
        query: String,
        title: String,
        artist: String,
        fallbackDirectStreams: List<AudioStreamCandidate> = emptyList(),
        outputDir: File,
        onProgress: ((Int) -> Unit)? = null
    ): StreamDownloadResult = withContext(Dispatchers.IO) {
        outputDir.mkdirs()

        val collected = mutableListOf<AudioStreamCandidate>()
        if (!videoId.isNullOrBlank()) {
            collected.addAll(innerTubeClient.resolvePlayerStreams(videoId))
        }
        if (collected.isEmpty()) {
            for (source in secondarySources) {
                try {
                    collected.addAll(source.resolveAudioStreams(query, title, artist))
                } catch (_: Exception) {
                    // Continue to next source
                }
            }
        }
        collected.addAll(fallbackDirectStreams)

        val ordered = selectPreferredStreams(collected)
        if (ordered.isEmpty()) {
            return@withContext StreamDownloadResult.Failed(
                reason = "No playable audio streams found",
                retryable = true
            )
        }

        var sawOversized = false
        var lastError = "Failed to download audio stream"

        for ((index, candidate) in ordered.withIndex()) {
            coroutineContext.ensureActive()

            if (candidate.contentLengthBytes != null && candidate.contentLengthBytes > maxAudioBytes) {
                sawOversized = true
                continue
            }

            val ext = when {
                candidate.isMp3 -> "mp3"
                candidate.isAacMp4 -> "m4a"
                else -> "bin"
            }
            val tempFile = File(outputDir, "raw_stream_${index}.$ext")
            var keepFile = false

            val effectiveUserAgent = candidate.userAgent.ifBlank {
                InnerTubeClientProfile.entries
                    .firstOrNull { it.name == candidate.sourceProfile }
                    ?.userAgent
                    ?: InnerTubeClientProfile.WEB_REMIX.userAgent
            }

            try {
                val request = Request.Builder()
                    .url(candidate.url)
                    .get()
                    .header("User-Agent", effectiveUserAgent)
                    .build()

                val outcome: StreamDownloadResult.Success? = okHttpClient.executeCancellable(request) { response ->
                    if (!response.isSuccessful) {
                        lastError = "Stream HTTP ${response.code}"
                        return@executeCancellable null
                    }

                    val body = response.body
                    if (body == null) {
                        lastError = "Empty stream body"
                        return@executeCancellable null
                    }

                    val headerLen = response.header("Content-Length")?.trim()?.toLongOrNull()
                        ?: body.contentLength()
                    if (headerLen > maxAudioBytes) {
                        sawOversized = true
                        return@executeCancellable null
                    }

                    var runningBytes = 0L
                    var exceededDuringDownload = false
                    var lastReportedPct = -1
                    val buffer = ByteArray(16 * 1024)

                    body.byteStream().use { input ->
                        FileOutputStream(tempFile).use { output ->
                            while (true) {
                                coroutineContext.ensureActive()
                                val read = input.read(buffer)
                                if (read < 0) break
                                runningBytes += read.toLong()
                                if (runningBytes > maxAudioBytes) {
                                    sawOversized = true
                                    exceededDuringDownload = true
                                    break
                                }
                                output.write(buffer, 0, read)
                                if (headerLen > 0L && onProgress != null) {
                                    val pct = ((runningBytes * 100L) / headerLen).toInt().coerceIn(0, 100)
                                    if (pct != lastReportedPct) {
                                        lastReportedPct = pct
                                        onProgress(pct)
                                    }
                                }
                            }
                            if (!exceededDuringDownload) {
                                output.flush()
                            }
                        }
                    }

                    if (exceededDuringDownload) {
                        return@executeCancellable null
                    }

                    if (runningBytes <= 0L) {
                        lastError = "Downloaded stream was empty"
                        return@executeCancellable null
                    }

                    val resolvedMime = candidate.mimeType.ifBlank {
                        response.header("Content-Type").orEmpty()
                    }
                    StreamDownloadResult.Success(
                        file = tempFile,
                        mimeType = resolvedMime,
                        byteCount = runningBytes,
                        sourceProfile = candidate.sourceProfile
                    )
                }

                if (outcome != null) {
                    keepFile = true
                    return@withContext outcome
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                coroutineContext.ensureActive()
                lastError = e.message ?: "Stream download IO error"
            } finally {
                if (!keepFile && tempFile.exists()) {
                    tempFile.delete()
                }
            }
        }

        if (sawOversized) {
            StreamDownloadResult.PayloadTooLarge(OVERSIZED_TRACK_ERROR)
        } else {
            StreamDownloadResult.Failed(reason = lastError, retryable = true)
        }
    }

    companion object {
        const val MAX_TELEGRAM_AUDIO_BYTES: Long = 50_331_648L
        const val OVERSIZED_TRACK_ERROR: String = "Track exceeds Telegram 50 MB Bot API limit"
    }
}
