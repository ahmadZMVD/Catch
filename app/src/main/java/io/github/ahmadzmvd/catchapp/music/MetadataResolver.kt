package io.github.ahmadzmvd.catchapp.music

import io.github.ahmadzmvd.catchapp.telegram.ResolvedTrackMetadata
import io.github.ahmadzmvd.catchapp.util.executeCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException

/**
 * Parallel zero-key metadata resolver querying Apple iTunes Search and Deezer Public Search
 * concurrently with a bounded 3-second per-source timeout, cascading to YouTube Music
 * InnerTube (`WEB_REMIX`) for Persian-script queries or empty Tier-1 results.
 */
class MetadataResolver(
    private val okHttpClient: OkHttpClient,
    private val innerTubeClient: InnerTubeClient = InnerTubeClient(okHttpClient),
    private val itunesBaseUrl: String = DEFAULT_ITUNES_BASE_URL,
    private val deezerBaseUrl: String = DEFAULT_DEEZER_BASE_URL,
    private val perSourceTimeoutMs: Long = DEFAULT_SOURCE_TIMEOUT_MS
) {

    suspend fun resolveCandidates(
        songTitle: String,
        artistName: String,
        rawTitle: String = ""
    ): List<ResolvedTrackMetadata> = coroutineScope {
        val query = buildQuery(songTitle, artistName, rawTitle)
        if (query.isEmpty()) return@coroutineScope emptyList()

        val itunesDeferred = async(Dispatchers.IO) {
            withTimeoutOrNull(perSourceTimeoutMs) {
                queryItunes(query)
            }.orEmpty()
        }

        val deezerDeferred = async(Dispatchers.IO) {
            withTimeoutOrNull(perSourceTimeoutMs) {
                queryDeezer(query)
            }.orEmpty()
        }

        val tier1 = mutableListOf<ResolvedTrackMetadata>()
        tier1.addAll(itunesDeferred.await())
        tier1.addAll(deezerDeferred.await())

        val hasPersianScript = PERSIAN_SCRIPT_REGEX.containsMatchIn(query)
        if (hasPersianScript || tier1.isEmpty()) {
            val ytResults = searchYouTubeMusic(query)
            tier1.addAll(ytResults)
        }

        tier1
    }

    suspend fun searchYouTubeMusic(query: String): List<ResolvedTrackMetadata> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()
        return withTimeoutOrNull(perSourceTimeoutMs) {
            queryYouTubeMusic(trimmed)
        }.orEmpty()
    }

    private fun buildQuery(songTitle: String, artistName: String, rawTitle: String): String {
        val cleanTitle = songTitle.trim()
        val cleanArtist = artistName.trim()
        return when {
            cleanTitle.isNotEmpty() && cleanArtist.isNotEmpty() -> "$cleanArtist $cleanTitle"
            cleanTitle.isNotEmpty() -> cleanTitle
            else -> rawTitle.trim()
        }
    }

    private suspend fun queryItunes(query: String): List<ResolvedTrackMetadata> {
        val url = itunesBaseUrl.trimEnd('/').toHttpUrl().newBuilder()
            .addPathSegment("search")
            .addQueryParameter("term", query)
            .addQueryParameter("media", "music")
            .addQueryParameter("entity", "song")
            .addQueryParameter("limit", "8")
            .build()

        val request = Request.Builder()
            .url(url)
            .get()
            .header("Accept", "application/json")
            .build()

        val body = executeGetBody(request) ?: return emptyList()
        val root = try {
            JSONObject(body)
        } catch (_: Exception) {
            return emptyList()
        }
        val results = root.optJSONArray("results") ?: return emptyList()
        val out = mutableListOf<ResolvedTrackMetadata>()

        for (i in 0 until results.length()) {
            val obj = results.optJSONObject(i) ?: continue
            val title = obj.optString("trackName", "").trim()
            val artist = obj.optString("artistName", "").trim()
            if (title.isEmpty()) continue
            val durationMs = obj.optLong("trackTimeMillis", -1L)
            val durationSec = if (durationMs > 0L) (durationMs / 1_000L).toInt() else null
            val artwork100 = obj.optString("artworkUrl100", "").trim()
            val artwork600 = if (artwork100.isNotEmpty()) {
                artwork100.replace("100x100bb", "600x600bb")
            } else {
                null
            }
            val previewUrl = obj.optString("previewUrl", "").trim().takeIf { it.isNotEmpty() }
            val trackId = obj.optLong("trackId", -1L).takeIf { it > 0L }?.toString()

            out.add(
                ResolvedTrackMetadata(
                    title = title,
                    artist = artist,
                    durationSec = durationSec,
                    artworkUrl = artwork600,
                    isrc = null,
                    source = SOURCE_ITUNES,
                    previewUrl = previewUrl,
                    candidateId = trackId
                )
            )
        }
        return out
    }

    private suspend fun queryDeezer(query: String): List<ResolvedTrackMetadata> {
        val url = deezerBaseUrl.trimEnd('/').toHttpUrl().newBuilder()
            .addPathSegment("search")
            .addQueryParameter("q", query)
            .addQueryParameter("limit", "8")
            .build()

        val request = Request.Builder()
            .url(url)
            .get()
            .header("Accept", "application/json")
            .build()

        val body = executeGetBody(request) ?: return emptyList()
        val root = try {
            JSONObject(body)
        } catch (_: Exception) {
            return emptyList()
        }
        val data = root.optJSONArray("data") ?: return emptyList()
        val out = mutableListOf<ResolvedTrackMetadata>()

        for (i in 0 until data.length()) {
            val obj = data.optJSONObject(i) ?: continue
            val title = obj.optString("title", "").trim()
            val artist = obj.optJSONObject("artist")?.optString("name", "")?.trim().orEmpty()
            if (title.isEmpty()) continue
            val durationSec = obj.optInt("duration", -1).takeIf { it > 0 }
            val isrc = obj.optString("isrc", "").trim().takeIf { it.isNotEmpty() }
            val album = obj.optJSONObject("album")
            val artworkUrl = album?.optString("cover_xl", "")?.trim()?.takeIf { it.isNotEmpty() }
                ?: album?.optString("cover_big", "")?.trim()?.takeIf { it.isNotEmpty() }
                ?: album?.optString("cover_medium", "")?.trim()?.takeIf { it.isNotEmpty() }
            val previewUrl = obj.optString("preview", "").trim().takeIf { it.isNotEmpty() }
            val id = obj.optLong("id", -1L).takeIf { it > 0L }?.toString()

            out.add(
                ResolvedTrackMetadata(
                    title = title,
                    artist = artist,
                    durationSec = durationSec,
                    artworkUrl = artworkUrl,
                    isrc = isrc,
                    source = SOURCE_DEEZER,
                    previewUrl = previewUrl,
                    candidateId = id
                )
            )
        }
        return out
    }

    private suspend fun queryYouTubeMusic(query: String): List<ResolvedTrackMetadata> {
        val items = innerTubeClient.searchTracks(query)
        return items.map { item ->
            ResolvedTrackMetadata(
                title = item.title,
                artist = item.artist,
                durationSec = item.durationSec,
                artworkUrl = item.artworkUrl,
                isrc = null,
                source = SOURCE_YT_MUSIC,
                previewUrl = null,
                candidateId = item.videoId
            )
        }
    }

    private suspend fun executeGetBody(request: Request): String? {
        return try {
            okHttpClient.executeCancellable(request) { resp ->
                if (!resp.isSuccessful) {
                    null
                } else {
                    resp.body?.string()?.takeIf { it.isNotBlank() }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            null
        }
    }

    companion object {
        const val DEFAULT_ITUNES_BASE_URL = "https://itunes.apple.com"
        const val DEFAULT_DEEZER_BASE_URL = "https://api.deezer.com"
        const val DEFAULT_SOURCE_TIMEOUT_MS = 3_000L

        const val SOURCE_ITUNES = "itunes"
        const val SOURCE_DEEZER = "deezer"
        const val SOURCE_YT_MUSIC = "ytmusic_web_remix"

        private val PERSIAN_SCRIPT_REGEX = Regex("[\\u0600-\\u06FF]")
    }
}
