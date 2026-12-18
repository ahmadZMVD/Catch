package io.github.ahmadzmvd.catchapp.music

import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.round

/**
 * Represents a query or candidate track with optional structured metadata.
 */
data class TrackInput(
    val rawText: String,
    val title: String? = null,
    val artist: String? = null,
    val durationSec: Int? = null,
    val candidateId: String = ""
)

/**
 * Detailed breakdown returned by [TrackMatcher.scoreCandidate].
 */
data class MatchScoreDetail(
    val score: Double,
    val rawCompositeScore: Double,
    val titleSimilarity: Double,
    val artistSimilarity: Double,
    val durationSanityScore: Double?,
    val queryVariants: Set<String>,
    val candidateVariants: Set<String>,
    val extraVariants: Set<String>,
    val missingVariants: Set<String>,
    val parsedQueryArtist: String,
    val parsedQueryTitle: String,
    val parsedCandidateArtist: String,
    val parsedCandidateTitle: String
)

/**
 * Final selection decision returned by [TrackMatcher.selectBestCandidate].
 */
data class MatchDecision(
    val selectedCandidate: TrackInput?,
    val bestDetail: MatchScoreDetail?,
    val matched: Boolean
)

/**
 * Deterministic Track Matching & Anti-Remix Engine ported faithfully from
 * `phase0_blueprint/simulations/simulate_matching.py`.
 *
 * Calibrated constants (`matching_sim_results.json`):
 * - Threshold: `0.95`
 * - Weights with duration: `0.55` title, `0.35` artist, `0.10` duration (`<=12s` -> 1.0, `>=45s` -> 0.0)
 * - Weights without duration: `0.62` title, `0.38` artist
 * - Hard caps: `0.65` for extra candidate variants, `0.72` for missing query variants
 * - Exact variant bonus: `+0.03` when query requests variant(s) and candidate matches cleanly
 */
object TrackMatcher {

    const val TARGET_THRESHOLD: Double = 0.95
    const val WEIGHT_TITLE_WITH_DURATION: Double = 0.55
    const val WEIGHT_ARTIST_WITH_DURATION: Double = 0.35
    const val WEIGHT_DURATION_WITH_DURATION: Double = 0.10
    const val WEIGHT_TITLE_WITHOUT_DURATION: Double = 0.62
    const val WEIGHT_ARTIST_WITHOUT_DURATION: Double = 0.38
    const val DURATION_FULL_SCORE_TOLERANCE_SEC: Double = 12.0
    const val DURATION_ZERO_SCORE_CUTOFF_SEC: Double = 45.0
    const val EXTRA_VARIANT_HARD_CAP: Double = 0.65
    const val MISSING_VARIANT_HARD_CAP: Double = 0.72
    const val MATCHING_VARIANT_BONUS: Double = 0.03

    private val NOISE_PHRASES: List<String> = listOf(
        "official music video",
        "official lyric video",
        "official audio",
        "official video",
        "lyric video",
        "music video",
        "lyrics",
        "remastered",
        "explicit",
        "clean",
        "audio",
        "topic",
        "vevo",
        "4k",
        "hd",
        "hq",
        "\u0645\u0648\u0632\u06CC\u06A9 \u0648\u06CC\u062F\u06CC\u0648 \u0631\u0633\u0645\u06CC",
        "\u0622\u0647\u0646\u06AF \u0627\u0635\u0644\u06CC",
        "\u0627\u0647\u0646\u06AF \u0627\u0635\u0644\u06CC",
        "\u0628\u0627 \u06A9\u06CC\u0641\u06CC\u062A \u0627\u0635\u0644\u06CC"
    ).sortedByDescending { it.length }

    private val STRONG_NOISE_PHRASES: List<String> = listOf(
        "official music video",
        "official lyric video",
        "official audio",
        "official video",
        "lyric video",
        "music video",
        "\u0645\u0648\u0632\u06CC\u06A9 \u0648\u06CC\u062F\u06CC\u0648 \u0631\u0633\u0645\u06CC",
        "\u0627\u0647\u0646\u06AF \u0627\u0635\u0644\u06CC",
        "\u0628\u0627 \u06A9\u06CC\u0641\u06CC\u062A \u0627\u0635\u0644\u06CC"
    ).sortedByDescending { it.length }

    private val TRAILING_SINGLE_NOISE: List<String> = listOf(
        "lyrics",
        "remastered",
        "explicit",
        "clean",
        "audio",
        "topic",
        "vevo",
        "4k",
        "hd",
        "hq"
    )

    private val RAW_VARIANT_TO_CANONICAL: Map<String, String> = mapOf(
        "remix" to "remix",
        "mix" to "mix",
        "dj" to "dj",
        "cover" to "cover",
        "live" to "live",
        "concert" to "live",
        "unplugged" to "unplugged",
        "acoustic" to "acoustic",
        "karaoke" to "karaoke",
        "instrumental" to "instrumental",
        "slowed" to "slowed",
        "reverb" to "reverb",
        "sped up" to "sped_up",
        "speed up" to "sped_up",
        "nightcore" to "nightcore",
        "8d" to "8d",
        "mashup" to "mashup",
        "bootleg" to "bootleg",
        "tribute" to "tribute",
        "demo" to "demo",
        "edit" to "edit",
        "extended" to "extended",
        "radio edit" to "radio_edit",
        "\u0631\u06CC\u0645\u06CC\u06A9\u0633" to "remix",
        "\u0631\u0645\u06CC\u06A9\u0633" to "remix",
        "\u0644\u0627\u06CC\u0648" to "live",
        "\u0627\u062C\u0631\u0627\u06CC \u0632\u0646\u062F\u0647" to "live",
        "\u06A9\u0646\u0633\u0631\u062A" to "live",
        "\u06A9\u0627\u0648\u0631" to "cover",
        "\u0628\u06CC \u06A9\u0644\u0627\u0645" to "instrumental",
        "\u0628\u06CC\u06A9\u0644\u0627\u0645" to "instrumental",
        "\u06A9\u0627\u0631\u0627\u0626\u0648\u06A9\u0647" to "karaoke",
        "\u0627\u0633\u0644\u0648" to "slowed",
        "\u0627\u06A9\u0648\u0633\u062A\u06CC\u06A9" to "acoustic"
    )

    val CANONICAL_VARIANT_TAGS: Set<String> = RAW_VARIANT_TO_CANONICAL.values.toSortedSet()

    private val SORTED_VARIANT_KEYS: List<String> = RAW_VARIANT_TO_CANONICAL.keys
        .sortedByDescending { it.length }

    private val NOISE_REGEXES: List<Regex> = NOISE_PHRASES.map { wordBoundedRegex(it, ignoreCase = true) }
    private val STRONG_NOISE_REGEXES: List<Regex> = STRONG_NOISE_PHRASES.map { wordBoundedRegex(it, ignoreCase = true) }
    private val TRAILING_NOISE_REGEXES: List<Regex> = TRAILING_SINGLE_NOISE.map { word ->
        Regex(
            "(?:\\s+[-\\u2013\\u2014|/:]?\\s*|\\s+)${Regex.escape(word)}\\s*$",
            RegexOption.IGNORE_CASE
        )
    }
    private val VARIANT_REGEXES: List<Pair<Regex, String>> = SORTED_VARIANT_KEYS.map { key ->
        wordBoundedRegex(key, ignoreCase = false) to RAW_VARIANT_TO_CANONICAL.getValue(key)
    }

    private val ARABIC_HARAKAT_REGEX = Regex("[\\u064B-\\u065F\\u0670\\u0640]")
    private val PUNCT_TO_SPACE_REGEX = Regex("[\\u200C\\-\\u2013\\u2014_|/:]+")
    private val MULTI_SPACE_REGEX = Regex("\\s+")
    private val BRACKET_GROUP_REGEX = Regex("(\\([^()]*\\)|\\[[^\\[\\]]*\\]|\\{[^{}]*\\}|\\u3010[^\\u3010\\u3011]*\\u3011)")
    private val FEAT_REGEX = Regex(
        "(?:^|\\s|\\(|\\[)(?:feat\\.?|ft\\.?|featuring)\\s+([^)\\]]+?)(?=\\)|\\]|$|\\s-\\s)",
        RegexOption.IGNORE_CASE
    )
    private val PERSIAN_CHAR_REGEX = Regex("[\\u0600-\\u06FF]")
    private val LATIN_CHAR_REGEX = Regex("[a-zA-Z]")
    private val EMPTY_BRACKETS_REGEX = Regex("\\(\\s*\\)|\\[\\s*\\]")
    private val TRAILING_TOPIC_REGEX = Regex("\\s*[-\\u2013\\u2014|/:]\\s*topic\\s*$", RegexOption.IGNORE_CASE)
    private val TRAILING_VEVO_REGEX = Regex("\\s+vevo\\s*$", RegexOption.IGNORE_CASE)
    private val TRAILING_SEP_REGEX = Regex("\\s*[-\\u2013\\u2014|/:]\\s*$")
    private val NOISE_PUNCT_REGEX = Regex("[+&,\\.\\s]+")
    private val MIXED_BRACKET_PUNCT_REGEX = Regex("[\\s+|,/&-]+")
    private val STRIP_VARIANT_PUNCT_REGEX = Regex("[()\\[\\]{}\\u3010\\u3011+&]+")
    private val FIELD_PUNCT_REGEX = Regex("['\"\\.,!?()\\[\\]{}]")
    private val COLLAB_SPLIT_REGEX = Regex("\\s*(?:&|\\band\\b|\\bx\\b|\\u00D7|,|\\u060C)\\s*", RegexOption.IGNORE_CASE)
    private val FEAT_SPLIT_REGEX = Regex("\\s*(?:,|&|\\band\\b|\\bx\\b|\\u060C)\\s*", RegexOption.IGNORE_CASE)
    private val PRIMARY_SEP_REGEX = Regex("\\s+[-\\u2013\\u2014|:]\\s+")
    private val BY_SEP_REGEX = Regex("^(.+?)\\s+by\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val FINGLISH_U_REGEX = Regex("(?:oo|ou|uu)")
    private val FINGLISH_I_REGEX = Regex("(?:ee|ei|ey|ie)")
    private val DOUBLE_CONSONANT_REGEX = Regex("([bcdfghjklmnpqrstvwxyz])\\1+")
    private val NON_LATIN_REGEX = Regex("[^a-z]")

    private val PERSIAN_CONSONANT_MAP: Map<Char, Char> = mapOf(
        '\u0628' to 'b',
        '\u067E' to 'p',
        '\u062A' to 't',
        '\u0637' to 't',
        '\u062B' to 's',
        '\u0633' to 's',
        '\u0635' to 's',
        '\u062C' to 'j',
        '\u0686' to 'c',
        '\u062D' to 'h',
        '\u0647' to 'h',
        '\u062E' to 'x',
        '\u062F' to 'd',
        '\u0630' to 'z',
        '\u0632' to 'z',
        '\u0636' to 'z',
        '\u0638' to 'z',
        '\u0631' to 'r',
        '\u0698' to 'j',
        '\u0634' to '$',
        '\u063A' to 'q',
        '\u0642' to 'q',
        '\u0641' to 'f',
        '\u06A9' to 'k',
        '\u06AF' to 'g',
        '\u0644' to 'l',
        '\u0645' to 'm',
        '\u0646' to 'n',
        '\u0648' to 'U',
        '\u06CC' to 'y'
    )

    private val HEX_CHARS = charArrayOf(
        '0', '1', '2', '3', '4', '5', '6', '7',
        '8', '9', 'a', 'b', 'c', 'd', 'e', 'f'
    )

    private fun wordBoundedRegex(phrase: String, ignoreCase: Boolean): Regex {
        val pattern = "(?<![\\p{L}\\p{N}_])${Regex.escape(phrase)}(?![\\p{L}\\p{N}_])"
        return if (ignoreCase) Regex(pattern, RegexOption.IGNORE_CASE) else Regex(pattern)
    }

    private fun translateArabicPersianChars(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input) {
            val mapped = when (ch) {
                '\u064A' -> '\u06CC' // Arabic yeh -> Persian yeh
                '\u0649' -> '\u06CC' // Alef maksura -> Persian yeh
                '\u0643' -> '\u06A9' // Arabic kaf -> Persian keheh
                '\u0629' -> '\u0647' // Teh marbuta -> heh
                '\u0623' -> '\u0627' // Alef with hamza above -> alef
                '\u0625' -> '\u0627' // Alef with hamza below -> alef
                '\u0622' -> '\u0627' // Alef with madda -> alef
                else -> ch
            }
            sb.append(mapped)
        }
        return sb.toString()
    }

    private fun normalizePersianCharsPreserveSeparators(text: String): String {
        var s = Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        s = translateArabicPersianChars(s)
        s = ARABIC_HARAKAT_REGEX.replace(s, "")
        s = s.replace('\u200C', ' ')
        s = MULTI_SPACE_REGEX.replace(s, " ").trim()
        return s
    }

    /**
     * Normalizes Unicode (NFKC), Arabic/Persian forms, harakat/tatweel, ZWNJ, and separators.
     */
    fun normalizeUnicodeAndPersian(text: String): String {
        var s = Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        s = translateArabicPersianChars(s)
        s = ARABIC_HARAKAT_REGEX.replace(s, "")
        s = PUNCT_TO_SPACE_REGEX.replace(s, " ")
        s = MULTI_SPACE_REGEX.replace(s, " ").trim()
        return s
    }

    private fun isPureNoiseContent(innerText: String): Boolean {
        val norm = normalizeUnicodeAndPersian(innerText)
        if (norm.isEmpty()) return true
        var remaining = norm
        for (regex in NOISE_REGEXES) {
            remaining = regex.replace(remaining, " ")
        }
        remaining = NOISE_PUNCT_REGEX.replace(remaining, " ").trim()
        return remaining.isEmpty()
    }

    /**
     * Removes bracketed/parenthesized/trailing media platform boilerplate without touching variant tags.
     */
    fun stripBenignMediaNoise(text: String): String {
        var s = normalizePersianCharsPreserveSeparators(text)

        s = BRACKET_GROUP_REGEX.replace(s) { match ->
            val group = match.value
            val inner = group.substring(1, group.length - 1)
            if (isPureNoiseContent(inner)) {
                " "
            } else {
                var cleanedInner = inner
                for (regex in NOISE_REGEXES) {
                    cleanedInner = regex.replace(cleanedInner, " ")
                }
                cleanedInner = MIXED_BRACKET_PUNCT_REGEX.replace(cleanedInner, " ").trim()
                if (cleanedInner.isEmpty()) {
                    " "
                } else {
                    "${group.first()}$cleanedInner${group.last()}"
                }
            }
        }

        s = TRAILING_TOPIC_REGEX.replace(s, "")
        s = TRAILING_VEVO_REGEX.replace(s, "")

        for (regex in STRONG_NOISE_REGEXES) {
            s = regex.replace(s, " ")
        }

        var changed = true
        while (changed) {
            changed = false
            for (regex in TRAILING_NOISE_REGEXES) {
                val updated = regex.replace(s, "")
                if (updated != s) {
                    s = updated
                    changed = true
                }
            }
        }

        s = TRAILING_SEP_REGEX.replace(s, "")
        s = MULTI_SPACE_REGEX.replace(s, " ").trim()
        return s
    }

    /**
     * Extracts and canonicalizes remix/live/cover/acoustic/slowed/karaoke variant tags.
     */
    fun extractVariantTags(text: String): Set<String> {
        val cleaned = stripBenignMediaNoise(text)
        var remaining = normalizeUnicodeAndPersian(cleaned)
        val tags = linkedSetOf<String>()
        for ((regex, canonicalTag) in VARIANT_REGEXES) {
            if (regex.containsMatchIn(remaining)) {
                tags.add(canonicalTag)
                remaining = regex.replace(remaining, " ")
            }
        }
        return tags
    }

    private fun stripVariantTokens(text: String): String {
        var s = normalizeUnicodeAndPersian(text)
        for ((regex, _) in VARIANT_REGEXES) {
            s = regex.replace(s, " ")
        }
        s = STRIP_VARIANT_PUNCT_REGEX.replace(s, " ")
        return MULTI_SPACE_REGEX.replace(s, " ").trim()
    }

    private fun extractFeaturedArtists(text: String): Pair<String, List<String>> {
        val featured = mutableListOf<String>()
        var remainder = FEAT_REGEX.replace(text) { match ->
            val chunk = match.groupValues[1]
            for (part in FEAT_SPLIT_REGEX.split(chunk)) {
                val cleaned = normalizeUnicodeAndPersian(part)
                if (cleaned.isNotEmpty()) {
                    featured.add(cleaned)
                }
            }
            " "
        }
        remainder = EMPTY_BRACKETS_REGEX.replace(remainder, " ")
        remainder = MULTI_SPACE_REGEX.replace(remainder, " ").trim()
        return remainder to featured
    }

    private fun splitArtistCollaborators(artistText: String): List<String> {
        val (stripped, featured) = extractFeaturedArtists(artistText)
        val parts = COLLAB_SPLIT_REGEX.split(stripped)
        val allParts = mutableListOf<String>()
        for (p in parts) {
            val norm = normalizeUnicodeAndPersian(p)
            if (norm.isNotEmpty()) {
                allParts.add(norm)
            }
        }
        for (f in featured) {
            if (f.isNotEmpty() && f !in allParts) {
                allParts.add(f)
            }
        }
        return allParts
    }

    private fun parseTrackParts(
        track: TrackInput,
        allowSwapByArtist: Boolean
    ): List<Pair<String, String>> {
        if (track.artist != null && track.title != null) {
            val cleanedTitleNoNoise = stripBenignMediaNoise(track.title)
            val (cleanedTitle, titleFeats) = extractFeaturedArtists(cleanedTitleNoNoise)
            val artistParts = splitArtistCollaborators(track.artist).toMutableList()
            for (feat in titleFeats) {
                if (feat !in artistParts) {
                    artistParts.add(feat)
                }
            }
            return listOf(artistParts.joinToString(" ") to cleanedTitle)
        }

        val cleanedNoNoise = stripBenignMediaNoise(track.rawText)
        val (cleaned, titleFeats) = extractFeaturedArtists(cleanedNoNoise)

        val sepMatch = PRIMARY_SEP_REGEX.find(cleaned)
        if (sepMatch != null) {
            val left = cleaned.substring(0, sepMatch.range.first).trim()
            val right = cleaned.substring(sepMatch.range.last + 1).trim()
            val leftArtists = splitArtistCollaborators(left)
            val rightArtists = splitArtistCollaborators(right)
            val leftWithFeats = (leftArtists + titleFeats.filter { it !in leftArtists }).joinToString(" ")
            val rightWithFeats = (rightArtists + titleFeats.filter { it !in rightArtists }).joinToString(" ")
            val parses = mutableListOf(leftWithFeats to right)
            if (allowSwapByArtist && left.isNotEmpty() && right.isNotEmpty()) {
                parses.add(rightWithFeats to left)
            }
            return parses
        }

        val byMatch = BY_SEP_REGEX.find(cleaned)
        if (byMatch != null) {
            val titlePart = byMatch.groupValues[1].trim()
            val artistPart = byMatch.groupValues[2].trim()
            val artists = splitArtistCollaborators(artistPart).toMutableList()
            for (feat in titleFeats) {
                if (feat !in artists) {
                    artists.add(feat)
                }
            }
            return listOf(artists.joinToString(" ") to titlePart)
        }

        return listOf("" to cleaned)
    }

    private fun normalizeFinglishLatin(text: String): String {
        var s = normalizeUnicodeAndPersian(text)
        s = FIELD_PUNCT_REGEX.replace(s, " ")
        s = s.replace("gh", "q")
        s = s.replace("kh", "x")
        s = s.replace("ph", "f")
        s = s.replace("zh", "j")
        s = s.replace("w", "v")
        s = FINGLISH_U_REGEX.replace(s, "u")
        s = FINGLISH_I_REGEX.replace(s, "i")
        s = s.replace("aa", "a")
        s = DOUBLE_CONSONANT_REGEX.replace(s, "$1")
        return MULTI_SPACE_REGEX.replace(s, " ").trim()
    }

    private fun persianWordToSkeleton(word: String): String {
        val w = word.replace("\u062E\u0648\u0627", "\u062E\u0627")
        val out = StringBuilder(w.length)
        for (idx in w.indices) {
            val ch = w[idx]
            if (ch == '\u0627' || ch == '\u0639' || ch == '\u0621' || ch == '\u0624' || ch == '\u0626') {
                if (idx == 0) {
                    out.append('A')
                }
            } else {
                val mapped = PERSIAN_CONSONANT_MAP[ch]
                if (mapped != null) {
                    if (out.isEmpty() || out[out.length - 1] != mapped) {
                        out.append(mapped)
                    }
                }
            }
        }
        return out.toString()
    }

    private fun latinWordToSkeleton(word: String, keepOAsU: Boolean): String {
        val w = NON_LATIN_REGEX.replace(word.lowercase(Locale.ROOT), "")
        if (w.isEmpty()) return ""

        val out = StringBuilder(w.length)
        var i = 0
        if (w[0] in "aeiou") {
            out.append('A')
            if (w.length >= 2 && (w.startsWith("oo") || w.startsWith("ou"))) {
                out.append('U')
                i = 2
            } else {
                i = 1
            }
        }

        while (i < w.length) {
            val pair = if (i + 2 <= w.length) w.substring(i, i + 2) else ""
            val ch: Char? = when (pair) {
                "sh" -> {
                    i += 2
                    '$'
                }
                "ch" -> {
                    i += 2
                    'c'
                }
                "kh" -> {
                    i += 2
                    'x'
                }
                "gh" -> {
                    i += 2
                    'q'
                }
                "ph" -> {
                    i += 2
                    'f'
                }
                "zh" -> {
                    i += 2
                    'j'
                }
                "oo", "ou", "uu" -> {
                    i += 2
                    'U'
                }
                "ay", "ey", "ei", "ee", "ie" -> {
                    i += 2
                    'y'
                }
                else -> {
                    val c = w[i]
                    i += 1
                    when (c) {
                        'a', 'e' -> null
                        'o' -> if (keepOAsU) 'U' else null
                        'u', 'v', 'w' -> 'U'
                        'i', 'y' -> 'y'
                        'c' -> 'k'
                        else -> c
                    }
                }
            }
            if (ch != null && (out.isEmpty() || out[out.length - 1] != ch)) {
                out.append(ch)
            }
        }
        return out.toString()
    }

    private fun toPhoneticSkeleton(text: String, keepOAsU: Boolean): String {
        var norm = normalizeUnicodeAndPersian(text)
        norm = FIELD_PUNCT_REGEX.replace(norm, " ")
        val tokens = norm.split(MULTI_SPACE_REGEX).filter { it.isNotEmpty() }

        val mergedTokens = mutableListOf<String>()
        var i = 0
        while (i < tokens.size) {
            if (tokens[i] == "\u0645\u06CC" &&
                i + 1 < tokens.size &&
                PERSIAN_CHAR_REGEX.containsMatchIn(tokens[i + 1])
            ) {
                mergedTokens.add(tokens[i] + tokens[i + 1])
                i += 2
            } else {
                mergedTokens.add(tokens[i])
                i += 1
            }
        }

        val skels = mutableListOf<String>()
        for (tok in mergedTokens) {
            val sk = if (PERSIAN_CHAR_REGEX.containsMatchIn(tok)) {
                persianWordToSkeleton(tok)
            } else {
                latinWordToSkeleton(tok, keepOAsU)
            }
            if (sk.isNotEmpty()) {
                skels.add(sk)
            }
        }
        return skels.joinToString(" ")
    }

    /**
     * Exact Ratcliff/Obershelp similarity matching Python `difflib.SequenceMatcher(None, a, b).ratio()`.
     */
    internal fun sequenceMatcherRatio(a: String, b: String): Double {
        val totalLen = a.length + b.length
        if (totalLen == 0) return 1.0
        if (a.isEmpty() || b.isEmpty()) return 0.0
        if (a == b) return 1.0

        val b2j = HashMap<Char, MutableList<Int>>()
        for (idx in b.indices) {
            val list = b2j.getOrPut(b[idx]) { ArrayList() }
            list.add(idx)
        }

        fun findLongestMatch(alo: Int, ahi: Int, blo: Int, bhi: Int): Triple<Int, Int, Int> {
            var besti = alo
            var bestj = blo
            var bestsize = 0
            var j2len = HashMap<Int, Int>()

            for (i in alo until ahi) {
                val newj2len = HashMap<Int, Int>()
                val positions = b2j[a[i]]
                if (positions != null) {
                    for (j in positions) {
                        if (j < blo) continue
                        if (j >= bhi) break
                        val k = (j2len[j - 1] ?: 0) + 1
                        newj2len[j] = k
                        if (k > bestsize) {
                            besti = i - k + 1
                            bestj = j - k + 1
                            bestsize = k
                        }
                    }
                }
                j2len = newj2len
            }
            return Triple(besti, bestj, bestsize)
        }

        val queue = ArrayDeque<IntArray>()
        queue.addLast(intArrayOf(0, a.length, 0, b.length))
        var matchedChars = 0

        while (queue.isNotEmpty()) {
            val bounds = queue.removeLast()
            val alo = bounds[0]
            val ahi = bounds[1]
            val blo = bounds[2]
            val bhi = bounds[3]
            val (i, j, k) = findLongestMatch(alo, ahi, blo, bhi)
            if (k > 0) {
                matchedChars += k
                if (alo < i && blo < j) {
                    queue.addLast(intArrayOf(alo, i, blo, j))
                }
                if (i + k < ahi && j + k < bhi) {
                    queue.addLast(intArrayOf(i + k, ahi, j + k, bhi))
                }
            }
        }

        return (2.0 * matchedChars) / totalLen.toDouble()
    }

    private fun tokenSequenceSimilarity(
        tokensA: List<String>,
        tokensB: List<String>,
        isArtist: Boolean
    ): Double {
        if (tokensA.isEmpty() && tokensB.isEmpty()) return 1.0
        if (tokensA.isEmpty() || tokensB.isEmpty()) return 0.0

        val strA = tokensA.joinToString(" ")
        val strB = tokensB.joinToString(" ")
        val seqSim = sequenceMatcherRatio(strA, strB)

        if (isArtist && tokensA.size < tokensB.size) {
            val matched = tokensA.count { qa ->
                tokensB.any { cb -> sequenceMatcherRatio(qa, cb) >= 0.90 }
            }
            if (matched == tokensA.size && tokensA.isNotEmpty()) {
                return maxOf(seqSim, 0.92)
            }
        }

        if (tokensA.size > 1 || tokensB.size > 1) {
            val matchedQ = tokensA.sumOf { qa ->
                tokensB.maxOf { cb -> sequenceMatcherRatio(qa, cb) }
            } / tokensA.size.toDouble()
            val matchedC = tokensB.sumOf { cb ->
                tokensA.maxOf { qa -> sequenceMatcherRatio(qa, cb) }
            } / tokensB.size.toDouble()
            val symTokSim = 0.5 * (matchedQ + matchedC)
            return 0.60 * seqSim + 0.40 * symTokSim
        }

        return seqSim
    }

    private fun computeFieldSimilarity(
        queryVal: String,
        candVal: String,
        isArtist: Boolean
    ): Double {
        val qClean = MULTI_SPACE_REGEX.replace(
            FIELD_PUNCT_REGEX.replace(normalizeUnicodeAndPersian(queryVal), " "),
            " "
        ).trim()
        val cClean = MULTI_SPACE_REGEX.replace(
            FIELD_PUNCT_REGEX.replace(normalizeUnicodeAndPersian(candVal), " "),
            " "
        ).trim()

        if (qClean.isEmpty() && cClean.isEmpty()) return 1.0
        if (qClean.isEmpty() || cClean.isEmpty()) return 0.0
        if (qClean == cClean) return 1.0

        val qHasFa = PERSIAN_CHAR_REGEX.containsMatchIn(qClean)
        val cHasFa = PERSIAN_CHAR_REGEX.containsMatchIn(cClean)
        val qHasLat = LATIN_CHAR_REGEX.containsMatchIn(qClean)
        val cHasLat = LATIN_CHAR_REGEX.containsMatchIn(cClean)

        if ((qHasFa && cHasLat) || (cHasFa && qHasLat)) {
            val qSkelA = toPhoneticSkeleton(qClean, keepOAsU = false).split(" ").filter { it.isNotEmpty() }
            val cSkelA = toPhoneticSkeleton(cClean, keepOAsU = false).split(" ").filter { it.isNotEmpty() }
            val simA = tokenSequenceSimilarity(qSkelA, cSkelA, isArtist)

            val qSkelB = toPhoneticSkeleton(qClean, keepOAsU = true).split(" ").filter { it.isNotEmpty() }
            val cSkelB = toPhoneticSkeleton(cClean, keepOAsU = true).split(" ").filter { it.isNotEmpty() }
            val simB = tokenSequenceSimilarity(qSkelB, cSkelB, isArtist)
            return maxOf(simA, simB)
        }

        if (qHasFa && cHasFa) {
            val qTokens = qClean.split(" ").filter { it.isNotEmpty() }
            val cTokens = cClean.split(" ").filter { it.isNotEmpty() }
            val tokSim = tokenSequenceSimilarity(qTokens, cTokens, isArtist)
            val qCompact = qTokens.joinToString("")
            val cCompact = cTokens.joinToString("")
            if (qCompact == cCompact) return 0.99
            val compactSim = sequenceMatcherRatio(qCompact, cCompact)
            return if (qTokens.size == cTokens.size) {
                tokSim
            } else {
                0.65 * tokSim + 0.35 * compactSim
            }
        }

        val qTokens = qClean.split(" ").filter { it.isNotEmpty() }
        val cTokens = cClean.split(" ").filter { it.isNotEmpty() }
        val rawSim = tokenSequenceSimilarity(qTokens, cTokens, isArtist)

        val qFinTokens = normalizeFinglishLatin(qClean).split(" ").filter { it.isNotEmpty() }
        val cFinTokens = normalizeFinglishLatin(cClean).split(" ").filter { it.isNotEmpty() }
        val finSim = tokenSequenceSimilarity(qFinTokens, cFinTokens, isArtist)

        return 0.10 * rawSim + 0.90 * finSim
    }

    fun computeDurationSanityScore(queryDuration: Int?, candDuration: Int?): Double? {
        if (queryDuration == null || candDuration == null) return null
        val diff = abs(queryDuration - candDuration).toDouble()
        if (diff <= DURATION_FULL_SCORE_TOLERANCE_SEC) return 1.0
        if (diff >= DURATION_ZERO_SCORE_CUTOFF_SEC) return 0.0
        return 1.0 - (diff - DURATION_FULL_SCORE_TOLERANCE_SEC) /
            (DURATION_ZERO_SCORE_CUTOFF_SEC - DURATION_FULL_SCORE_TOLERANCE_SEC)
    }

    /**
     * Computes composite match score with artist/title separation, cross-script phonetic matching,
     * and anti-remix hard caps.
     */
    fun scoreCandidate(query: TrackInput, candidate: TrackInput): MatchScoreDetail {
        val qVariants = linkedSetOf<String>()
        qVariants.addAll(extractVariantTags(query.rawText))
        if (!query.title.isNullOrBlank()) {
            qVariants.addAll(extractVariantTags(query.title))
        }

        val cVariants = linkedSetOf<String>()
        cVariants.addAll(extractVariantTags(candidate.rawText))
        if (!candidate.title.isNullOrBlank()) {
            cVariants.addAll(extractVariantTags(candidate.title))
        }

        val extraVariants = cVariants - qVariants
        val missingVariants = qVariants - cVariants

        val qParses = parseTrackParts(query, allowSwapByArtist = false)
        val cParses = parseTrackParts(candidate, allowSwapByArtist = true)
        val durScore = computeDurationSanityScore(query.durationSec, candidate.durationSec)

        var bestRank = Double.NEGATIVE_INFINITY
        var bestTitleSim = 0.0
        var bestArtistSim = 0.0
        var parsedQA = ""
        var parsedQT = ""
        var parsedCA = ""
        var parsedCT = ""

        for ((qArtist, qTitle) in qParses) {
            val qBaseTitle = stripVariantTokens(qTitle)
            for (idx in cParses.indices) {
                val (cArtist, cTitle) = cParses[idx]
                val cBaseTitle = stripVariantTokens(cTitle)
                val tSim = computeFieldSimilarity(qBaseTitle, cBaseTitle, isArtist = false)
                val aSim = if (qArtist.isEmpty() && cArtist.isEmpty()) {
                    1.0
                } else {
                    computeFieldSimilarity(qArtist, cArtist, isArtist = true)
                }

                val rawComp = if (durScore != null) {
                    WEIGHT_TITLE_WITH_DURATION * tSim +
                        WEIGHT_ARTIST_WITH_DURATION * aSim +
                        WEIGHT_DURATION_WITH_DURATION * durScore
                } else {
                    WEIGHT_TITLE_WITHOUT_DURATION * tSim +
                        WEIGHT_ARTIST_WITHOUT_DURATION * aSim
                }
                val rankScore = rawComp - (if (idx > 0) 0.005 else 0.0)
                if (rankScore > bestRank) {
                    bestRank = rankScore
                    bestTitleSim = tSim
                    bestArtistSim = aSim
                    parsedQA = qArtist
                    parsedQT = qBaseTitle
                    parsedCA = cArtist
                    parsedCT = cBaseTitle
                }
            }
        }

        val rawComposite = if (durScore != null) {
            WEIGHT_TITLE_WITH_DURATION * bestTitleSim +
                WEIGHT_ARTIST_WITH_DURATION * bestArtistSim +
                WEIGHT_DURATION_WITH_DURATION * durScore
        } else {
            WEIGHT_TITLE_WITHOUT_DURATION * bestTitleSim +
                WEIGHT_ARTIST_WITHOUT_DURATION * bestArtistSim
        }

        var score = rawComposite

        if (qVariants.isNotEmpty() && extraVariants.isEmpty() && missingVariants.isEmpty()) {
            if (bestTitleSim >= 0.85 && bestArtistSim >= 0.80) {
                score = min(1.0, score + MATCHING_VARIANT_BONUS)
            }
        }

        if (extraVariants.isNotEmpty()) {
            score = min(score, EXTRA_VARIANT_HARD_CAP)
        }
        if (missingVariants.isNotEmpty()) {
            score = min(score, MISSING_VARIANT_HARD_CAP)
        }

        return MatchScoreDetail(
            score = round6(score),
            rawCompositeScore = round6(rawComposite),
            titleSimilarity = round6(bestTitleSim),
            artistSimilarity = round6(bestArtistSim),
            durationSanityScore = durScore?.let { round6(it) },
            queryVariants = qVariants,
            candidateVariants = cVariants,
            extraVariants = extraVariants,
            missingVariants = missingVariants,
            parsedQueryArtist = parsedQA,
            parsedQueryTitle = parsedQT,
            parsedCandidateArtist = parsedCA,
            parsedCandidateTitle = parsedCT
        )
    }

    /**
     * Selects the highest-scoring candidate strictly if `bestDetail.score >= threshold`,
     * otherwise abstains (`matched = false`, `selectedCandidate = null`).
     */
    fun selectBestCandidate(
        query: TrackInput,
        candidates: List<TrackInput>,
        threshold: Double = TARGET_THRESHOLD
    ): MatchDecision {
        var bestCand: TrackInput? = null
        var bestDetail: MatchScoreDetail? = null
        for (cand in candidates) {
            val detail = scoreCandidate(query, cand)
            if (bestDetail == null || detail.score > bestDetail.score) {
                bestCand = cand
                bestDetail = detail
            }
        }
        return if (bestCand != null && bestDetail != null && bestDetail.score >= threshold) {
            MatchDecision(
                selectedCandidate = bestCand,
                bestDetail = bestDetail,
                matched = true
            )
        } else {
            MatchDecision(
                selectedCandidate = null,
                bestDetail = bestDetail,
                matched = false
            )
        }
    }

    /**
     * Builds the canonical 64-hex SHA-256 cache key for D1 `track_cache`:
     * `sha256("$normArtist|$normTitle|${variantTags.sorted().joinToString(",")}")`.
     */
    fun buildCanonicalTrackKey(
        artist: String,
        title: String,
        variantTags: Set<String> = emptySet()
    ): String {
        val normArtist = canonicalKeyComponent(artist)
        val normTitle = canonicalKeyComponent(title)
        val mergedVariants = linkedSetOf<String>()
        for (tag in variantTags) {
            val cleaned = normalizeUnicodeAndPersian(tag)
            if (cleaned.isNotEmpty()) {
                val mapped = RAW_VARIANT_TO_CANONICAL[cleaned] ?: cleaned
                mergedVariants.add(mapped)
            }
        }
        val variantSig = mergedVariants.sorted().joinToString(",")
        return sha256Hex("$normArtist|$normTitle|$variantSig")
    }

    private fun canonicalKeyComponent(raw: String): String {
        val stripped = stripBenignMediaNoise(raw)
        val norm = normalizeUnicodeAndPersian(stripped)
        return MULTI_SPACE_REGEX.replace(FIELD_PUNCT_REGEX.replace(norm, " "), " ").trim()
    }

    private fun round6(value: Double): Double {
        return round(value * 1_000_000.0) / 1_000_000.0
    }

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (byte in digest) {
            val v = byte.toInt() and 0xFF
            sb.append(HEX_CHARS[v ushr 4])
            sb.append(HEX_CHARS[v and 0x0F])
        }
        return sb.toString()
    }
}
