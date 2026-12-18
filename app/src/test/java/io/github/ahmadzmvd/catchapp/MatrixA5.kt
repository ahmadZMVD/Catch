package io.github.ahmadzmvd.catchapp

import io.github.ahmadzmvd.catchapp.music.LocalMediaStoreSink
import io.github.ahmadzmvd.catchapp.music.TrackInput
import io.github.ahmadzmvd.catchapp.music.TrackMatcher
import java.text.Normalizer

internal fun runA5(matrix: MatrixRecorder) {
    val samples = linkedMapOf(
        "persian" to "\u0631\u0648\u06cc\u0627",
        "arabic" to "\u0642\u0645\u0631",
        "finglish" to "Shabe Mahtabi",
        "mixed" to "Moon \u0645\u0627\u0647",
        "combining" to "Cafe\u0301",
        "emoji" to "\ud83c\udfb5",
        "reserved" to "CON:<>|?*\"\\",
        "traversal" to "../.\\../Song/..",
        "empty" to "",
        "long" to "\ud83c\udfb6".repeat(176)
    )
    val unsafe = Regex("""[\p{Cc}\p{Cs}<>:"/\\|?*\u202A-\u202E\u2066-\u2069]|\.\.""")
    for ((group, sample) in samples) repeat(20) { index ->
        matrix.vector("A5-$group-$index") {
            val title = if (group == "empty") " ".repeat(index + 1) else "$sample  $index"
            val artist = if (group == "empty") "" else "Singer"
            val key = TrackMatcher.buildCanonicalTrackKey(artist, title)
            val variant = TrackMatcher.buildCanonicalTrackKey(artist, title, setOf("remix"))
            val ext = if (index % 2 == 0) "mp3" else "m4a"
            val file = LocalMediaStoreSink.fileName(artist, title, key, ext)
            val stem = file.substringBeforeLast('.')
            reached("filename")
            expect(stem.isNotBlank() && stem.length <= 120, "basename bounds")
            expect(file.toByteArray().size <= 240, "UTF-8 byte budget")
            expect(!unsafe.containsMatchIn(file), "FAT and traversal safety")
            expect(stem.trim(' ', '.') == stem && "  " !in stem, "trim and collapse")
            expect(Normalizer.isNormalized(file, Normalizer.Form.NFC), "NFC output")
            expect(file.endsWith(".$ext"), "keep container extension")
            expect(key != variant, "remix has independent identity")
            expect(file != LocalMediaStoreSink.fileName(artist, title, variant, ext), "collision suffix")
            expect(file == LocalMediaStoreSink.fileName(artist, title, key, ext), "stable on repeat")
            val retained = when (group) {
                "reserved" -> "CON"
                "traversal" -> "Song"
                "empty" -> "Track"
                "long" -> "\ud83c\udfb6".repeat(30)
                "combining" -> "Caf\u00e9"
                else -> sample
            }
            expect(retained in stem, "preserve meaningful characters or use fallback")
            reached("matcher")
            val queryTitle = if (group == "long") sample.take(20) + " $index" else title
            val query = TrackInput("$artist - $queryTitle", queryTitle, artist, 180)
            val exact = query.copy(candidateId = "same")
            val wrong = TrackInput("Other - Unrelated Remix", "Unrelated Remix", "Other", 41, "wrong")
            val decision = TrackMatcher.selectBestCandidate(query, listOf(wrong, exact))
            expect(decision.selectedCandidate?.candidateId != "wrong", "reject unrelated remix")
            if (group in setOf("persian", "arabic", "finglish", "mixed", "combining")) {
                expect(decision.matched && decision.selectedCandidate?.candidateId == "same", "exact match")
            }
        }
    }
}
