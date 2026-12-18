package io.github.ahmadzmvd.catchapp.music

import io.github.ahmadzmvd.catchapp.util.executeCancellable
import kotlinx.coroutines.CancellationException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/**
 * Ordered priority list of working Dec 2026 InnerTube client profiles.
 * Deprecated or blocked legacy mobile clients are intentionally excluded.
 */
enum class InnerTubeClientProfile(
    val clientName: String,
    val clientNameId: Int,
    val clientVersion: String,
    val userAgent: String,
    val origin: String? = null,
    val referer: String? = null,
    val isSabr: Boolean = false
) {
    WEB_REMIX_SABR(
        clientName = "WEB_REMIX",
        clientNameId = 67,
        clientVersion = "1.20261201.01.00",
        userAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
        origin = "https://music.youtube.com",
        referer = "https://music.youtube.com/",
        isSabr = true
    ),
    WEB_REMIX(
        clientName = "WEB_REMIX",
        clientNameId = 67,
        clientVersion = "1.20261201.01.00",
        userAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
        origin = "https://music.youtube.com",
        referer = "https://music.youtube.com/",
        isSabr = false
    ),
    TVHTML5_SIMPLY(
        clientName = "TVHTML5_SIMPLY",
        clientNameId = 75,
        clientVersion = "1.0",
        userAgent = "Mozilla/5.0 (SMART-TV; Linux; Tizen 7.0) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 TV Safari/537.36",
        origin = "https://www.youtube.com",
        referer = "https://www.youtube.com/tv",
        isSabr = false
    ),
    IOS_PRODUCER(
        clientName = "IOS_PRODUCER",
        clientNameId = 92,
        clientVersion = "19.45.4",
        userAgent = "com.google.ios.youtubeproducer/19.45.4 (iPhone16,2; U; CPU iOS 18_2 like Mac OS X)",
        origin = null,
        referer = null,
        isSabr = false
    )
}

data class AudioStreamCandidate(
    val url: String,
    val mimeType: String,
    val itag: Int,
    val bitrateBps: Int,
    val contentLengthBytes: Long? = null,
    val sourceProfile: String,
    val userAgent: String = ""
) {
    val isAacMp4: Boolean
        get() {
            val lower = mimeType.lowercase()
            return lower.contains("audio/mp4") ||
                lower.contains("mp4a.40.2") ||
                lower.contains("mp4a.40.5") ||
                itag == ITAG_M4A_128 ||
                itag == ITAG_MP4_360P_AAC
        }

    val isMp3: Boolean
        get() = mimeType.lowercase().contains("audio/mpeg")

    companion object {
        const val ITAG_M4A_128 = 140
        const val ITAG_M4A_48 = 139
        const val ITAG_MP4_360P_AAC = 18
    }
}

data class InnerTubeSearchItem(
    val videoId: String,
    val title: String,
    val artist: String,
    val durationSec: Int? = null,
    val artworkUrl: String? = null
)

/**
 * Extension SPI for secondary audio sources (e.g., SoundCloud or Bandcamp) without
 * linking copyleft libraries into the core MIT application module.
 */
interface SecondaryAudioSource {
    val sourceName: String
    suspend fun resolveAudioStreams(
        query: String,
        title: String,
        artist: String
    ): List<AudioStreamCandidate>
}

/**
 * Lightweight MIT-clean InnerTube HTTP client supporting YouTube Music `WEB_REMIX` search
 * and ordered player resolution across [InnerTubeClientProfile].
 */
class InnerTubeClient(
    private val okHttpClient: OkHttpClient,
    private val musicBaseUrl: String = DEFAULT_MUSIC_BASE_URL,
    private val youtubeBaseUrl: String = DEFAULT_YOUTUBE_BASE_URL,
    private val profiles: List<InnerTubeClientProfile> = InnerTubeClientProfile.entries
) {

    @Volatile
    var lastProfileDiagnostics: List<String> = emptyList()
        private set

    suspend fun searchTracks(query: String): List<InnerTubeSearchItem> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()

        val searchProfile = InnerTubeClientProfile.WEB_REMIX
        val payload = JSONObject().apply {
            put("query", trimmed)
            put("params", "EgWKAQIIAWoMEAMQBBAJEAoQBRAV")
            put("context", buildContextJson(searchProfile))
        }.toString()

        val request = applyProfileHeaders(
            Request.Builder()
                .url("${musicBaseUrl.trimEnd('/')}/youtubei/v1/search")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE)),
            searchProfile
        ).build()

        val body = try {
            okHttpClient.executeCancellable(request) { resp ->
                if (!resp.isSuccessful) "" else resp.body?.string().orEmpty()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            return emptyList()
        }

        if (body.isBlank()) return emptyList()
        return parseSearchResponse(body)
    }

    suspend fun resolvePlayerStreams(videoId: String): List<AudioStreamCandidate> {
        val cleanId = videoId.trim()
        if (cleanId.isEmpty()) {
            lastProfileDiagnostics = emptyList()
            return emptyList()
        }

        val diagnostics = mutableListOf<String>()
        for (profile in profiles) {
            val streams = fetchStreamsForProfile(cleanId, profile, diagnostics)
            if (streams.isNotEmpty()) {
                lastProfileDiagnostics = diagnostics.toList()
                return streams
            }
        }
        lastProfileDiagnostics = diagnostics.toList()
        return emptyList()
    }

    private suspend fun fetchStreamsForProfile(
        videoId: String,
        profile: InnerTubeClientProfile,
        diagnostics: MutableList<String>
    ): List<AudioStreamCandidate> {
        val payload = JSONObject().apply {
            put("videoId", videoId)
            put("contentCheckOk", true)
            put("racyCheckOk", true)
            put("context", buildContextJson(profile))
        }.toString()

        val request = applyProfileHeaders(
            Request.Builder()
                .url("${youtubeBaseUrl.trimEnd('/')}/youtubei/v1/player")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE)),
            profile
        ).build()

        val body = try {
            okHttpClient.executeCancellable(request) { resp ->
                if (!resp.isSuccessful) {
                    diagnostics.add("${profile.name}: HTTP ${resp.code}")
                    ""
                } else {
                    resp.body?.string().orEmpty()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            diagnostics.add("${profile.name}: IO ${e.message ?: "error"}")
            return emptyList()
        }

        if (body.isBlank()) return emptyList()

        val root = try {
            JSONObject(body)
        } catch (_: Exception) {
            diagnostics.add("${profile.name}: invalid JSON")
            return emptyList()
        }

        val playability = root.optJSONObject("playabilityStatus")
        if (playability != null) {
            val status = playability.optString("status", "").trim()
            if (status.isNotEmpty() && !status.equals("OK", ignoreCase = true)) {
                val reason = playability.optString("reason", "").trim()
                val detail = if (reason.isNotEmpty()) " ($reason)" else ""
                diagnostics.add("${profile.name}: playabilityStatus=$status$detail")
                return emptyList()
            }
        }

        val streams = parsePlayerStreams(root, profile.name, profile.userAgent)
        if (streams.isEmpty()) {
            diagnostics.add("${profile.name}: no playable audio formats")
        }
        return streams
    }

    private fun applyProfileHeaders(
        builder: Request.Builder,
        profile: InnerTubeClientProfile
    ): Request.Builder {
        builder.header("User-Agent", profile.userAgent)
        builder.header("X-YouTube-Client-Name", profile.clientNameId.toString())
        builder.header("X-YouTube-Client-Version", profile.clientVersion)
        builder.header("Accept", "application/json")
        if (!profile.origin.isNullOrBlank()) {
            builder.header("Origin", profile.origin)
        }
        if (!profile.referer.isNullOrBlank()) {
            builder.header("Referer", profile.referer)
        }
        return builder
    }

    private fun buildContextJson(profile: InnerTubeClientProfile): JSONObject {
        return JSONObject().apply {
            put(
                "client",
                JSONObject().apply {
                    put("clientName", profile.clientName)
                    put("clientVersion", profile.clientVersion)
                    put("hl", "en")
                    put("gl", "US")
                    if (profile.isSabr) {
                        put("acceptRegion", "US")
                    }
                }
            )
        }
    }

    internal fun parseSearchResponse(jsonBody: String): List<InnerTubeSearchItem> {
        val root = try {
            JSONObject(jsonBody)
        } catch (_: Exception) {
            return emptyList()
        }

        val items = mutableListOf<InnerTubeSearchItem>()

        // Support direct simplified array shape used in lightweight endpoints/fixtures
        val simpleArray = root.optJSONArray("items")
        if (simpleArray != null) {
            for (i in 0 until simpleArray.length()) {
                val obj = simpleArray.optJSONObject(i) ?: continue
                val vid = obj.optString("videoId", "").trim()
                val title = obj.optString("title", "").trim()
                val artist = obj.optString("artist", "").trim()
                if (vid.isNotEmpty() && title.isNotEmpty()) {
                    val dur = obj.optInt("durationSec", -1).takeIf { it > 0 }
                    val art = obj.optString("artworkUrl", "").trim().takeIf { it.isNotEmpty() }
                    items.add(InnerTubeSearchItem(vid, title, artist, dur, art))
                }
            }
            if (items.isNotEmpty()) return items
        }

        // Standard YouTube Music WEB_REMIX recursive traversal for musicResponsiveListItemRenderer
        collectResponsiveItems(root, items)
        return items
    }

    private fun collectResponsiveItems(node: Any?, out: MutableList<InnerTubeSearchItem>) {
        when (node) {
            is JSONObject -> {
                val renderer = node.optJSONObject("musicResponsiveListItemRenderer")
                if (renderer != null) {
                    parseResponsiveItem(renderer)?.let { out.add(it) }
                    return
                }
                val keys = node.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    collectResponsiveItems(node.opt(key), out)
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    collectResponsiveItems(node.opt(i), out)
                }
            }
        }
    }

    private fun parseResponsiveItem(renderer: JSONObject): InnerTubeSearchItem? {
        val videoId = renderer.optJSONObject("playlistItemData")?.optString("videoId").orEmpty().trim()
            .ifEmpty {
                renderer.optJSONObject("overlay")
                    ?.optJSONObject("musicItemThumbnailOverlayRenderer")
                    ?.optJSONObject("content")
                    ?.optJSONObject("musicPlayButtonRenderer")
                    ?.optJSONObject("playNavigationEndpoint")
                    ?.optJSONObject("watchEndpoint")
                    ?.optString("videoId").orEmpty().trim()
            }
        if (videoId.isEmpty()) return null

        val flexColumns = renderer.optJSONArray("flexColumns") ?: return null
        val title = extractRunsText(
            flexColumns.optJSONObject(0)
                ?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")
                ?.optJSONObject("text")
        )
        if (title.isEmpty()) return null

        val subtitleRuns = extractRunsList(
            flexColumns.optJSONObject(1)
                ?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")
                ?.optJSONObject("text")
        )

        var artist = ""
        var durationSec: Int? = null
        for (run in subtitleRuns) {
            val cleaned = run.trim()
            if (cleaned.isEmpty() || cleaned == "\u2022" || cleaned == "-") continue
            val parsedDur = parseDurationText(cleaned)
            if (parsedDur != null) {
                durationSec = parsedDur
            } else if (artist.isEmpty() && !cleaned.equals("Song", ignoreCase = true) && !cleaned.equals("Video", ignoreCase = true)) {
                artist = cleaned
            }
        }

        val thumbs = renderer.optJSONObject("thumbnail")
            ?.optJSONObject("musicThumbnailRenderer")
            ?.optJSONObject("thumbnail")
            ?.optJSONArray("thumbnails")
        val artworkUrl = if (thumbs != null && thumbs.length() > 0) {
            thumbs.optJSONObject(thumbs.length() - 1)?.optString("url")?.trim()?.takeIf { it.isNotEmpty() }
        } else {
            null
        }

        return InnerTubeSearchItem(
            videoId = videoId,
            title = title,
            artist = artist,
            durationSec = durationSec,
            artworkUrl = artworkUrl
        )
    }

    private fun extractRunsText(textObj: JSONObject?): String {
        return extractRunsList(textObj).joinToString("").trim()
    }

    private fun extractRunsList(textObj: JSONObject?): List<String> {
        val runs = textObj?.optJSONArray("runs") ?: return emptyList()
        val result = mutableListOf<String>()
        for (i in 0 until runs.length()) {
            val t = runs.optJSONObject(i)?.optString("text").orEmpty()
            if (t.isNotEmpty()) result.add(t)
        }
        return result
    }

    private fun parseDurationText(text: String): Int? {
        val parts = text.split(":")
        if (parts.size !in 2..3) return null
        val nums = parts.map { it.trim().toIntOrNull() ?: return null }
        return if (nums.size == 2) {
            nums[0] * 60 + nums[1]
        } else {
            nums[0] * 3600 + nums[1] * 60 + nums[2]
        }
    }

    internal fun parsePlayerStreams(
        jsonBody: String,
        profileName: String,
        profileUserAgent: String = ""
    ): List<AudioStreamCandidate> {
        val root = try {
            JSONObject(jsonBody)
        } catch (_: Exception) {
            return emptyList()
        }
        return parsePlayerStreams(root, profileName, profileUserAgent)
    }

    private fun parsePlayerStreams(
        root: JSONObject,
        profileName: String,
        profileUserAgent: String
    ): List<AudioStreamCandidate> {
        val streamingData = root.optJSONObject("streamingData") ?: return emptyList()
        val out = mutableListOf<AudioStreamCandidate>()

        fun collectFromArray(arr: JSONArray?) {
            if (arr == null) return
            for (i in 0 until arr.length()) {
                val fmt = arr.optJSONObject(i) ?: continue
                val url = fmt.optString("url", "").trim()
                if (url.isEmpty()) continue
                val mime = fmt.optString("mimeType", "").trim()
                val itag = fmt.optInt("itag", 0)
                val bitrate = fmt.optInt("bitrate", fmt.optInt("averageBitrate", 0))
                val contentLength = fmt.optString("contentLength", "").trim().toLongOrNull()
                    ?: fmt.optLong("contentLength", -1L).takeIf { it > 0L }

                val lowerMime = mime.lowercase()
                val isAudioOrProgressiveAac = lowerMime.startsWith("audio/") ||
                    itag == AudioStreamCandidate.ITAG_MP4_360P_AAC
                if (!isAudioOrProgressiveAac) continue

                out.add(
                    AudioStreamCandidate(
                        url = url,
                        mimeType = mime,
                        itag = itag,
                        bitrateBps = bitrate,
                        contentLengthBytes = contentLength,
                        sourceProfile = profileName,
                        userAgent = profileUserAgent
                    )
                )
            }
        }

        collectFromArray(streamingData.optJSONArray("adaptiveFormats"))
        collectFromArray(streamingData.optJSONArray("formats"))
        return out
    }

    companion object {
        const val DEFAULT_MUSIC_BASE_URL = "https://music.youtube.com"
        const val DEFAULT_YOUTUBE_BASE_URL = "https://www.youtube.com"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
