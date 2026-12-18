package io.github.ahmadzmvd.catchapp

import io.github.ahmadzmvd.catchapp.music.MatchDecision
import io.github.ahmadzmvd.catchapp.music.TrackInput
import io.github.ahmadzmvd.catchapp.music.TrackMatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.Random

/**
 * 100-case deterministic parity test porting simulate_matching.py (seed=42)
 * across all 6 adversarial categories (TC-P2-09 through TC-P2-15).
 *
 * Pure 7-bit ASCII: all Persian/Arabic characters use \uXXXX escapes.
 */
class TrackMatcherParityTest {

    private data class BenchmarkCase(
        val caseId: String,
        val category: String,
        val query: TrackInput,
        val candidates: List<TrackInput>,
        val expectedCandidateId: String?,
        val notes: String = ""
    )

    private data class Cat1Spec(
        val candArtist: String,
        val title: String,
        val dur: Int,
        val altArtist: String,
        val goodRaw: String,
        val qArtist: String,
        val qTitle: String
    )

    private data class Cat2Spec(
        val qArtist: String,
        val qTitle: String,
        val dur: Int,
        val altArtist: String,
        val goodRaw: String
    )

    private data class Cat3Spec(
        val qArtist: String,
        val qTitle: String,
        val dur: Int,
        val goodRaw: String,
        val wrongArtistRaw: String
    )

    private data class Cat4Spec(
        val qArtist: String,
        val qTitle: String,
        val dur: Int,
        val goodRaw: String,
        val studioRaw: String,
        val otherVarRaw: String
    )

    private data class Cat5Spec(
        val qArtist: String,
        val qTitle: String,
        val dur: Int,
        val otherArtists: List<String>
    )

    private data class Cat6Spec(
        val caseId: String,
        val qArtist: String,
        val qTitle: String,
        val dur: Int,
        val candidates: List<TrackInput>,
        val notes: String
    )

    private fun mkEnDistractors(
        caseId: String,
        artist: String,
        title: String,
        dur: Int,
        altArtist: String,
        altTitle: String,
        goodRaw: String,
        extraCleanStudioVideo: Boolean = true
    ): MutableList<TrackInput> {
        val cands = mutableListOf(
            TrackInput(rawText = goodRaw, durationSec = dur + 2, candidateId = "${caseId}_good"),
            TrackInput(
                rawText = "$artist - $title (Slowed + Reverb)",
                durationSec = dur + 42,
                candidateId = "${caseId}_slowed"
            ),
            TrackInput(
                rawText = "$artist - $title (Club Remix)",
                durationSec = dur + 28,
                candidateId = "${caseId}_remix"
            ),
            TrackInput(
                rawText = "$artist - $title (Acoustic Cover)",
                durationSec = dur - 15,
                candidateId = "${caseId}_cover"
            ),
            TrackInput(
                rawText = "$artist - $title (Karaoke Instrumental)",
                durationSec = dur,
                candidateId = "${caseId}_karaoke"
            ),
            TrackInput(
                rawText = "$artist - $title (Live at Wembley)",
                durationSec = dur + 55,
                candidateId = "${caseId}_live"
            ),
            TrackInput(
                rawText = "$altArtist - $altTitle (Official Audio)",
                durationSec = dur,
                candidateId = "${caseId}_wrong_artist"
            )
        )
        if (extraCleanStudioVideo) {
            cands.add(
                TrackInput(
                    rawText = "$artist - $title (Nightcore 8D)",
                    durationSec = dur - 38,
                    candidateId = "${caseId}_nightcore"
                )
            )
        }
        return cands
    }

    private fun mkFaDistractors(
        caseId: String,
        artistFa: String,
        titleFa: String,
        dur: Int,
        altArtistFa: String,
        goodRaw: String
    ): MutableList<TrackInput> {
        return mutableListOf(
            TrackInput(rawText = goodRaw, durationSec = dur + 1, candidateId = "${caseId}_good"),
            TrackInput(
                rawText = "$artistFa - $titleFa (\u0631\u06CC\u0645\u06CC\u06A9\u0633)",
                durationSec = dur + 22,
                candidateId = "${caseId}_remix"
            ),
            TrackInput(
                rawText = "$artistFa - $titleFa (\u0627\u062C\u0631\u0627\u06CC \u0632\u0646\u062F\u0647 \u06A9\u0646\u0633\u0631\u062A)",
                durationSec = dur + 60,
                candidateId = "${caseId}_live"
            ),
            TrackInput(
                rawText = "$artistFa - $titleFa (\u06A9\u0627\u0648\u0631)",
                durationSec = dur - 12,
                candidateId = "${caseId}_cover"
            ),
            TrackInput(
                rawText = "$artistFa - $titleFa (\u0628\u06CC\u200C\u06A9\u0644\u0627\u0645 \u06A9\u0627\u0631\u0627\u0626\u0648\u06A9\u0647)",
                durationSec = dur,
                candidateId = "${caseId}_inst"
            ),
            TrackInput(
                rawText = "$artistFa - $titleFa (\u0627\u0633\u0644\u0648)",
                durationSec = dur + 40,
                candidateId = "${caseId}_slowed"
            ),
            TrackInput(
                rawText = "$altArtistFa - $titleFa (\u0622\u0647\u0646\u06AF \u0627\u0635\u0644\u06CC)",
                durationSec = dur,
                candidateId = "${caseId}_wrong_artist"
            )
        )
    }

    private fun buildAdversarialDataset(seed: Long = 42L): List<BenchmarkCase> {
        val rng = Random(seed)
        val cases = mutableListOf<BenchmarkCase>()

        // Category 1 (25 cases): Global English Pop / Rock / EDM
        val cat1Specs = listOf(
            Cat1Spec("Daft Punk", "Get Lucky", 248, "The Weeknd", "Daft Punk - Get Lucky (Official Audio) [feat. Pharrell Williams]", "Daft Punk feat. Pharrell Williams", "Get Lucky"),
            Cat1Spec("The Weeknd", "Blinding Lights", 200, "Bruno Mars", "The Weeknd - Blinding Lights (Official Music Video) [4K Remastered]", "The Weeknd", "Blinding Lights"),
            Cat1Spec("Billie Eilish", "Bad Guy", 194, "Olivia Rodrigo", "Bad Guy - Billie Eilish (Official Audio)", "Billie Eilish", "Bad Guy"),
            Cat1Spec("Coldplay", "Viva La Vida", 242, "Imagine Dragons", "Coldplay - Viva La Vida (Official Video) HD", "Coldplay", "Viva La Vida"),
            Cat1Spec("Imagine Dragons", "Believer", 204, "OneRepublic", "Believer by Imagine Dragons [Lyrics]", "Imagine Dragons", "Believer"),
            Cat1Spec("Dua Lipa", "Levitating", 203, "Katy Perry", "Dua Lipa - Levitating (Official Lyric Video) HQ", "Dua Lipa", "Levitating"),
            Cat1Spec("Taylor Swift", "Cruel Summer", 178, "Selena Gomez", "Taylor Swift - Cruel Summer (Official Audio) Explicit", "Taylor Swift", "Cruel Summer"),
            Cat1Spec("Arctic Monkeys", "Do I Wanna Know", 272, "The Neighbourhood", "Arctic Monkeys - Do I Wanna Know (Official Video) VEVO", "Arctic Monkeys", "Do I Wanna Know"),
            Cat1Spec("David Guetta", "Titanium", 245, "Calvin Harris", "David Guetta - Titanium ft. Sia (Official Video)", "David Guetta & Sia", "Titanium"),
            Cat1Spec("Avicii", "Wake Me Up", 247, "Martin Garrix", "Avicii - Wake Me Up (Official Lyric Video) - Topic", "Avicii", "Wake Me Up"),
            Cat1Spec("Eminem", "Lose Yourself", 326, "Dr. Dre", "Eminem - Lose Yourself [HD] (Explicit)", "Eminem", "Lose Yourself"),
            Cat1Spec("Kendrick Lamar", "HUMBLE", 177, "J. Cole", "Kendrick Lamar - HUMBLE. (Official Music Video) Clean", "Kendrick Lamar", "HUMBLE."),
            Cat1Spec("Linkin Park", "Numb", 187, "Evanescence", "Linkin Park - Numb (4K Remastered) [Official Music Video]", "Linkin Park", "Numb"),
            Cat1Spec("Radiohead", "Creep", 238, "Muse", "Radiohead - Creep (Official Audio)", "Radiohead", "Creep"),
            Cat1Spec("Adele", "Rolling in the Deep", 228, "Sam Smith", "Rolling in the Deep - Adele (Official Music Video)", "Adele", "Rolling in the Deep"),
            Cat1Spec("Bruno Mars", "Uptown Funk", 270, "Justin Timberlake", "Mark Ronson - Uptown Funk ft. Bruno Mars (Official Video)", "Mark Ronson & Bruno Mars", "Uptown Funk"),
            Cat1Spec("Ed Sheeran", "Shape of You", 233, "Shawn Mendes", "Ed Sheeran - Shape of You (Official Lyric Video)", "Ed Sheeran", "Shape of You"),
            Cat1Spec("Olivia Rodrigo", "Drivers License", 242, "Sabrina Carpenter", "Olivia Rodrigo - drivers license (Official Audio)", "Olivia Rodrigo", "drivers license"),
            Cat1Spec("Lady Gaga", "Poker Face", 237, "Rihanna", "Lady Gaga - Poker Face (Official Music Video) VEVO", "Lady Gaga", "Poker Face"),
            Cat1Spec("Nirvana", "Smells Like Teen Spirit", 301, "Pearl Jam", "Nirvana - Smells Like Teen Spirit (Remastered) [HD]", "Nirvana", "Smells Like Teen Spirit"),
            Cat1Spec("Queen", "Bohemian Rhapsody", 354, "The Beatles", "Queen - Bohemian Rhapsody (Official Video Remastered)", "Queen", "Bohemian Rhapsody"),
            Cat1Spec("Calvin Harris", "Summer", 222, "Zedd", "Calvin Harris - Summer (Official Audio)", "Calvin Harris", "Summer"),
            Cat1Spec("Sia", "Chandelier", 216, "Ellie Goulding", "Chandelier by Sia (Official Video)", "Sia", "Chandelier"),
            Cat1Spec("Hozier", "Take Me to Church", 241, "Vance Joy", "Hozier - Take Me to Church (Official Video) HQ", "Hozier", "Take Me to Church"),
            Cat1Spec("Tame Impala", "The Less I Know the Better", 216, "MGMT", "Tame Impala - The Less I Know The Better (Audio)", "Tame Impala", "The Less I Know the Better")
        )
        cat1Specs.forEachIndexed { zeroIdx, spec ->
            val idx = zeroIdx + 1
            val cid = "cat1_%02d".format(idx)
            val qDur = if (idx % 5 == 0) null else spec.dur
            val cands = mkEnDistractors(cid, spec.candArtist, spec.title, spec.dur, spec.altArtist, spec.title, spec.goodRaw)
            Collections.shuffle(cands, rng)
            cases.add(
                BenchmarkCase(
                    caseId = cid,
                    category = "cat1_global_english",
                    query = TrackInput(
                        rawText = "${spec.qArtist} - ${spec.qTitle}",
                        title = spec.qTitle,
                        artist = spec.qArtist,
                        durationSec = qDur
                    ),
                    candidates = cands,
                    expectedCandidateId = "${cid}_good"
                )
            )
        }

        // Category 2 (25 cases): Native Persian-script with Arabic yeh/kaf, ZWNJ, and traps
        val cat2Specs = listOf(
            Cat2Spec("\u0645\u062D\u0633\u0646 \u0686\u0627\u0648\u0634\u06CC", "\u0645\u06CC\u200C\u0628\u0627\u0631\u062F", 230, "\u0645\u062D\u0633\u0646 \u06CC\u06AF\u0627\u0646\u0647", "\u0645\u062D\u0633\u0646 \u0686\u0627\u0648\u0634\u064A - \u0645\u064A \u0628\u0627\u0631\u062F (\u0622\u0647\u0646\u06AF \u0627\u0635\u0644\u06CC)"),
            Cat2Spec("\u0645\u062D\u0633\u0646 \u06CC\u06AF\u0627\u0646\u0647", "\u0628\u0647\u062A \u0642\u0648\u0644 \u0645\u06CC\u200C\u062F\u0645", 220, "\u0633\u06CC\u0631\u0648\u0627\u0646 \u062E\u0633\u0631\u0648\u06CC", "\u0645\u062D\u0633\u0646 \u064A\u06AF\u0627\u0646\u0647 - \u0628\u0647\u062A \u0642\u0648\u0644 \u0645\u064A\u062F\u0645 (\u0645\u0648\u0632\u06CC\u06A9 \u0648\u06CC\u062F\u06CC\u0648 \u0631\u0633\u0645\u06CC)"),
            Cat2Spec("\u0634\u0627\u062F\u0645\u0647\u0631 \u0639\u0642\u06CC\u0644\u06CC", "\u062A\u0642\u062F\u06CC\u0631", 265, "\u0645\u0639\u06CC\u0646", "\u0634\u0627\u062F\u0645\u0647\u0631 \u0639\u0642\u064A\u0644\u064A - \u062A\u0642\u062F\u064A\u0631 [\u0628\u0627 \u0643\u064A\u0641\u064A\u062A \u0627\u0635\u0644\u064A]"),
            Cat2Spec("\u0633\u06CC\u0627\u0648\u0634 \u0642\u0645\u06CC\u0634\u06CC", "\u067E\u0631\u0646\u062F\u0647 \u0645\u0647\u0627\u062C\u0631", 252, "\u0627\u0628\u06CC", "\u0633\u064A\u0627\u0648\u0634 \u0642\u0645\u064A\u0634\u064A - \u067E\u0631\u0646\u062F\u0629 \u0645\u0647\u0627\u062C\u0631 (\u0622\u0647\u0646\u06AF \u0627\u0635\u0644\u064A)"),
            Cat2Spec("\u0647\u0645\u0627\u06CC\u0648\u0646 \u0634\u062C\u0631\u06CC\u0627\u0646", "\u0622\u0631\u0627\u06CC\u0634 \u063A\u0644\u06CC\u0638", 215, "\u0639\u0644\u06CC\u0631\u0636\u0627 \u0642\u0631\u0628\u0627\u0646\u06CC", "\u0647\u0645\u0627\u064A\u0648\u0646 \u0634\u062C\u0631\u064A\u0627\u0646 - \u0627\u0631\u0627\u064A\u0634 \u063A\u0644\u064A\u0638 (Official Audio)"),
            Cat2Spec("\u0645\u062D\u0645\u062F\u0631\u0636\u0627 \u0634\u062C\u0631\u06CC\u0627\u0646", "\u0645\u0631\u063A \u0633\u062D\u0631", 310, "\u0634\u0647\u0631\u0627\u0645 \u0646\u0627\u0638\u0631\u06CC", "\u0645\u062D\u0645\u062F\u0631\u0636\u0627 \u0634\u062C\u0631\u064A\u0627\u0646 - \u0645\u0631\u063A\u0640 \u0633\u062D\u0631"),
            Cat2Spec("\u0647\u0627\u06CC\u062F\u0647", "\u0633\u0648\u063A\u0627\u062A\u06CC", 290, "\u0645\u0647\u0633\u062A\u06CC", "\u0647\u0627\u064A\u062F\u0647 - \u0633\u0648\u063A\u0627\u062A\u064A (\u0628\u0627 \u06A9\u06CC\u0641\u06CC\u062A \u0627\u0635\u0644\u06CC)"),
            Cat2Spec("\u0645\u0639\u06CC\u0646", "\u0635\u0628\u062D\u062A \u0628\u062E\u06CC\u0631 \u0639\u0632\u06CC\u0632\u0645", 248, "\u062F\u0627\u0631\u06CC\u0648\u0634", "\u0645\u0639\u064A\u0646 - \u0635\u0628\u062D\u062A \u0628\u062E\u064A\u0631 \u0639\u0632\u064A\u0632\u0645 [HQ]"),
            Cat2Spec("\u06CC\u0627\u0633", "\u0633\u0631\u06A9\u0648\u0628", 295, "\u0647\u06CC\u0686\u06A9\u0633", "\u064A\u0627\u0633 - \u0633\u0631\u0643\u0648\u0628 (\u0645\u0648\u0632\u06CC\u06A9 \u0648\u06CC\u062F\u06CC\u0648 \u0631\u0633\u0645\u06CC)"),
            Cat2Spec("\u0627\u0628\u06CC", "\u062E\u0644\u06CC\u062C \u0641\u0627\u0631\u0633", 278, "\u062F\u0627\u0631\u06CC\u0648\u0634", "\u0627\u0628\u064A - \u062E\u0644\u064A\u062C \u0641\u0627\u0631\u0633 (Remastered)"),
            Cat2Spec("\u062F\u0627\u0631\u06CC\u0648\u0634", "\u0634\u0642\u0627\u06CC\u0642", 260, "\u0627\u0628\u06CC", "\u062F\u0627\u0631\u064A\u0648\u0634 - \u0634\u0642\u0627\u064A\u0642 (\u0622\u0647\u0646\u06AF \u0627\u0635\u0644\u06CC)"),
            Cat2Spec("\u06AF\u0648\u06AF\u0648\u0634", "\u0645\u062E\u0644\u0648\u0642", 285, "\u0647\u0627\u06CC\u062F\u0647", "\u06AF\u0648\u06AF\u0648\u0634 - \u0645\u062E\u0644\u0648\u0642 [Official Audio]"),
            Cat2Spec("\u0633\u0648\u06AF\u0646\u062F", "\u062F\u0644\u0645 \u0645\u06CC\u200C\u062E\u0648\u0627\u062F", 205, "\u0633\u062D\u0631", "\u0633\u0648\u06AF\u0646\u062F - \u062F\u0644\u0645 \u0645\u064A \u062E\u0648\u0627\u062F (Official Video)"),
            Cat2Spec("\u0645\u0647\u0631\u0627\u062F \u0647\u06CC\u062F\u0646", "\u0645\u0648\u062C", 232, "\u0633\u0647\u0631\u0627\u0628 \u0627\u0645 \u062C\u06CC", "\u0645\u0647\u0631\u0627\u062F \u0647\u064A\u062F\u0646 - \u0645\u0648\u062C (Audio)"),
            Cat2Spec("\u0627\u0645\u06CC\u0631 \u062A\u062A\u0644\u0648", "\u062C\u0647\u0646\u0645", 244, "\u0633\u0627\u0633\u06CC", "\u0627\u0645\u064A\u0631 \u062A\u062A\u0644\u0648 - \u062C\u0647\u0646\u0645 (\u0628\u0627 \u06A9\u06CC\u0641\u06CC\u062A \u0627\u0635\u0644\u06CC)"),
            Cat2Spec("\u0633\u06CC\u0631\u0648\u0627\u0646 \u062E\u0633\u0631\u0648\u06CC", "\u062F\u0648\u0633\u062A \u062F\u0627\u0631\u0645 \u0632\u0646\u062F\u06AF\u06CC \u0631\u0648", 218, "\u0632\u0627\u0646\u06CC\u0627\u0631 \u062E\u0633\u0631\u0648\u06CC", "\u0633\u064A\u0631\u0648\u0627\u0646 \u062E\u0633\u0631\u0648\u064A - \u062F\u0648\u0633\u062A \u062F\u0627\u0631\u0645 \u0632\u0646\u062F\u06AF\u064A \u0631\u0648"),
            Cat2Spec("\u0645\u062D\u0633\u0646 \u0686\u0627\u0648\u0634\u06CC", "\u0634\u0647\u0631\u0632\u0627\u062F", 268, "\u0639\u0644\u06CC \u0632\u0646\u062F\u0648\u06A9\u06CC\u0644\u06CC", "\u0645\u062D\u0633\u0646 \u0686\u0627\u0648\u0634\u064A - \u0634\u0647\u0631\u0632\u0627\u062F (\u0645\u0648\u0632\u06CC\u06A9 \u0648\u06CC\u062F\u06CC\u0648 \u0631\u0633\u0645\u06CC)"),
            Cat2Spec("\u0631\u0636\u0627 \u0628\u0647\u0631\u0627\u0645", "\u06AF\u0644 \u0639\u0634\u0642", 210, "\u0645\u062D\u0633\u0646 \u0627\u0628\u0631\u0627\u0647\u06CC\u0645 \u0632\u0627\u062F\u0647", "\u0631\u0636\u0627 \u0628\u0647\u0631\u0627\u0645 - \u06AF\u0644\u0650 \u0639\u0634\u0642"),
            Cat2Spec("\u0639\u0644\u06CC\u0631\u0636\u0627 \u0637\u0644\u06CC\u0633\u0686\u06CC", "\u0622\u062E\u0631\u0634 \u0642\u0634\u0646\u06AF\u0647", 198, "\u0645\u062D\u0633\u0646 \u06CC\u06AF\u0627\u0646\u0647", "\u0639\u0644\u064A\u0631\u0636\u0627 \u0637\u0644\u064A\u0633\u0686\u064A - \u0627\u062E\u0631\u0634 \u0642\u0634\u0646\u06AF\u0647"),
            Cat2Spec("\u0628\u0647\u0646\u0627\u0645 \u0628\u0627\u0646\u06CC", "\u0642\u0631\u0635 \u0642\u0645\u0631", 202, "\u0645\u0627\u06A9\u0627\u0646 \u0628\u0646\u062F", "\u0628\u0647\u0646\u0627\u0645 \u0628\u0627\u0646\u064A - \u0642\u0631\u0635 \u0642\u0645\u0631 (\u0622\u0647\u0646\u06AF \u0627\u0635\u0644\u06CC)"),
            Cat2Spec("\u0641\u0631\u0632\u0627\u062F \u0641\u0631\u0632\u06CC\u0646", "\u0645\u0627\u0646\u06A9\u0646", 225, "\u0628\u0627\u0628\u06A9 \u062C\u0647\u0627\u0646\u0628\u062E\u0634", "\u0641\u0631\u0632\u0627\u062F \u0641\u0631\u0632\u064A\u0646 - \u0645\u0627\u0646\u0643\u0646"),
            Cat2Spec("\u062D\u0627\u0645\u062F \u0647\u0645\u0627\u06CC\u0648\u0646", "\u062D\u0627\u0644 \u0645\u0646", 212, "\u0645\u062D\u0645\u062F \u0639\u0644\u06CC\u0632\u0627\u062F\u0647", "\u062D\u0627\u0645\u062F \u0647\u0645\u0627\u064A\u0648\u0646 - \u062D\u0627\u0644 \u0645\u0646 [Official Audio]"),
            Cat2Spec("\u0631\u0636\u0627 \u0635\u0627\u062F\u0642\u06CC", "\u0648\u0627\u06CC\u0633\u0627 \u062F\u0646\u06CC\u0627", 240, "\u0645\u062C\u06CC\u062F \u062E\u0631\u0627\u0637\u0647\u0627", "\u0631\u0636\u0627 \u0635\u0627\u062F\u0642\u064A - \u0648\u0627\u064A\u0633\u0627 \u062F\u0646\u064A\u0627"),
            Cat2Spec("\u0645\u0631\u062A\u0636\u06CC \u067E\u0627\u0634\u0627\u06CC\u06CC", "\u06CC\u06A9\u06CC \u0647\u0633\u062A", 214, "\u0645\u062C\u06CC\u062F \u06CC\u062D\u06CC\u0627\u06CC\u06CC", "\u0645\u0631\u062A\u0636\u064A \u067E\u0627\u0634\u0627\u064A\u064A - \u064A\u0643\u064A \u0647\u0633\u062A (\u0628\u0627 \u06A9\u06CC\u0641\u06CC\u062A \u0627\u0635\u0644\u06CC)"),
            Cat2Spec("\u062D\u0628\u06CC\u0628", "\u0645\u0627\u062F\u0631", 275, "\u0633\u062A\u0627\u0631", "\u062D\u0628\u064A\u0628 - \u0645\u0627\u062F\u0631 (\u0622\u0647\u0646\u06AF \u0627\u0635\u0644\u06CC)")
        )
        cat2Specs.forEachIndexed { zeroIdx, spec ->
            val idx = zeroIdx + 1
            val cid = "cat2_%02d".format(idx)
            val cands = mkFaDistractors(cid, spec.qArtist, spec.qTitle, spec.dur, spec.altArtist, spec.goodRaw)
            Collections.shuffle(cands, rng)
            cases.add(
                BenchmarkCase(
                    caseId = cid,
                    category = "cat2_native_persian",
                    query = TrackInput(
                        rawText = "${spec.qArtist} - ${spec.qTitle}",
                        title = spec.qTitle,
                        artist = spec.qArtist,
                        durationSec = spec.dur
                    ),
                    candidates = cands,
                    expectedCandidateId = "${cid}_good"
                )
            )
        }

        // Category 3 (15 cases): Finglish / Transliterated Persian covering all 15 artists
        val cat3Specs = listOf(
            Cat3Spec("Mohsen Chavoshi", "Bi Etena", 235, "Mohsen Chavoushi - Bi Etena (Official Audio)", "Mohsen Yeganeh - Bi Etena"),
            Cat3Spec("Homayoun Shajarian", "Arayeshe Ghaliz", 215, "\u0647\u0645\u0627\u06CC\u0648\u0646 \u0634\u062C\u0631\u06CC\u0627\u0646 - \u0622\u0631\u0627\u06CC\u0634 \u063A\u0644\u06CC\u0638", "\u0645\u062D\u0645\u062F\u0631\u0636\u0627 \u0634\u062C\u0631\u06CC\u0627\u0646 - \u0622\u0631\u0627\u06CC\u0634 \u063A\u0644\u06CC\u0638"),
            Cat3Spec("Hayedeh", "Soghati", 290, "\u0647\u0627\u06CC\u062F\u0647 - \u0633\u0648\u063A\u0627\u062A\u06CC (Official Audio)", "Mahasti - Soghati"),
            Cat3Spec("Moein", "Toloo", 256, "Moin - Tolou (Official Audio)", "Dariush - Toloo"),
            Cat3Spec("Yas", "Sarkoob", 295, "\u06CC\u0627\u0633 - \u0633\u0631\u06A9\u0648\u0628 (\u0622\u0647\u0646\u06AF \u0627\u0635\u0644\u06CC)", "Hichkas - Sarkoob"),
            Cat3Spec("Shadmehr", "Taghdir", 265, "Shadmehr Aghili - Taghdir (Official Music Video)", "Moein - Taghdir"),
            Cat3Spec("Siavash Ghomayshi", "Ghesseye Amir", 242, "Siavash Qomayshi - Qesseye Amir [HQ]", "Ebi - Ghesseye Amir"),
            Cat3Spec("Mohsen Yeganeh", "Behet Ghol Midam", 220, "\u0645\u062D\u0633\u0646 \u06CC\u06AF\u0627\u0646\u0647 - \u0628\u0647\u062A \u0642\u0648\u0644 \u0645\u06CC\u200C\u062F\u0645", "Mohsen Chavoshi - Behet Ghol Midam"),
            Cat3Spec("Ebi", "Khalij Fars", 278, "\u0627\u0628\u06CC - \u062E\u0644\u06CC\u062C \u0641\u0627\u0631\u0633", "Googoosh - Khalij Fars"),
            Cat3Spec("Dariush", "Shaghayegh", 260, "\u062F\u0627\u0631\u06CC\u0648\u0634 - \u0634\u0642\u0627\u06CC\u0642", "Ebi - Shaghayegh"),
            Cat3Spec("Googoosh", "Makhloogh", 285, "Gugush - Makhlough (Official Audio)", "Hayedeh - Makhloogh"),
            Cat3Spec("Sogand", "Delam Mikhad", 205, "\u0633\u0648\u06AF\u0646\u062F - \u062F\u0644\u0645 \u0645\u06CC\u062E\u0648\u0627\u062F", "Sahar - Delam Mikhad"),
            Cat3Spec("Hidden", "Moj", 232, "Mehrad Hidden - Moj (Official Audio)", "Sohrab MJ - Moj"),
            Cat3Spec("Tataloo", "Jahanam", 244, "Amir Tatalu - Jahanam [Official Audio]", "Sasy - Jahanam"),
            Cat3Spec("Sirvan Khosravi", "To Khial Mikoni", 218, "\u0633\u06CC\u0631\u0648\u0627\u0646 \u062E\u0633\u0631\u0648\u06CC - \u062A\u0648 \u062E\u06CC\u0627\u0644 \u0645\u06CC\u06A9\u0646\u06CC", "Xaniar Khosravi - To Khial Mikoni")
        )
        cat3Specs.forEachIndexed { zeroIdx, spec ->
            val idx = zeroIdx + 1
            val cid = "cat3_%02d".format(idx)
            val cands = mutableListOf(
                TrackInput(rawText = spec.goodRaw, durationSec = spec.dur + 2, candidateId = "${cid}_good"),
                TrackInput(rawText = "${spec.qArtist} - ${spec.qTitle} (Remix)", durationSec = spec.dur + 20, candidateId = "${cid}_remix"),
                TrackInput(rawText = "${spec.qArtist} - ${spec.qTitle} (Cover)", durationSec = spec.dur - 15, candidateId = "${cid}_cover"),
                TrackInput(rawText = "${spec.qArtist} - ${spec.qTitle} (Live)", durationSec = spec.dur + 50, candidateId = "${cid}_live"),
                TrackInput(rawText = "${spec.qArtist} - ${spec.qTitle} (Slowed + Reverb)", durationSec = spec.dur + 38, candidateId = "${cid}_slowed"),
                TrackInput(rawText = spec.wrongArtistRaw, durationSec = spec.dur, candidateId = "${cid}_wrong_artist")
            )
            Collections.shuffle(cands, rng)
            cases.add(
                BenchmarkCase(
                    caseId = cid,
                    category = "cat3_finglish_persian",
                    query = TrackInput(
                        rawText = "${spec.qArtist} - ${spec.qTitle}",
                        title = spec.qTitle,
                        artist = spec.qArtist,
                        durationSec = spec.dur
                    ),
                    candidates = cands,
                    expectedCandidateId = "${cid}_good"
                )
            )
        }

        // Category 4 (15 cases): Explicit Remix / Live / Acoustic / Instrumental MUST beat Studio
        val cat4Specs = listOf(
            Cat4Spec("Daft Punk", "Get Lucky (Remix)", 268, "Daft Punk - Get Lucky (Remix)", "Daft Punk - Get Lucky (Official Audio)", "Daft Punk - Get Lucky (Cover)"),
            Cat4Spec("Lana Del Rey", "Summertime Sadness (Remix)", 215, "Lana Del Rey - Summertime Sadness (Remix) [Official Audio]", "Lana Del Rey - Summertime Sadness (Official Audio)", "Lana Del Rey - Summertime Sadness (Acoustic)"),
            Cat4Spec("Adele", "Set Fire to the Rain (Live)", 260, "Adele - Set Fire to the Rain (Live)", "Adele - Set Fire to the Rain (Official Audio)", "Adele - Set Fire to the Rain (Remix)"),
            Cat4Spec("Queen", "Radio Ga Ga (Live)", 365, "Queen - Radio Ga Ga (Live Concert)", "Queen - Radio Ga Ga (Official Video)", "Queen - Radio Ga Ga (Cover)"),
            Cat4Spec("Nirvana", "About a Girl (Unplugged)", 218, "Nirvana - About a Girl (Unplugged)", "Nirvana - About a Girl (Official Audio)", "Nirvana - About a Girl (Live)"),
            Cat4Spec("Eric Clapton", "Layla (Acoustic)", 289, "Eric Clapton - Layla (Acoustic)", "Eric Clapton - Layla (Official Audio)", "Eric Clapton - Layla (Remix)"),
            Cat4Spec("Linkin Park", "In the End (Instrumental)", 216, "Linkin Park - In the End (Instrumental)", "Linkin Park - In the End (Official Video)", "Linkin Park - In the End (Karaoke)"),
            Cat4Spec("The Weeknd", "Save Your Tears (Slowed)", 250, "The Weeknd - Save Your Tears (Slowed)", "The Weeknd - Save Your Tears (Official Audio)", "The Weeknd - Save Your Tears (Remix)"),
            Cat4Spec("Coldplay", "Yellow (Karaoke)", 268, "Coldplay - Yellow (Karaoke)", "Coldplay - Yellow (Official Video)", "Coldplay - Yellow (Live)"),
            Cat4Spec("\u0645\u062D\u0633\u0646 \u0686\u0627\u0648\u0634\u06CC", "\u0645\u06CC\u200C\u0628\u0627\u0631\u062F (\u0631\u06CC\u0645\u06CC\u06A9\u0633)", 255, "\u0645\u062D\u0633\u0646 \u0686\u0627\u0648\u0634\u06CC - \u0645\u06CC\u0628\u0627\u0631\u062F (\u0631\u0645\u06CC\u06A9\u0633)", "\u0645\u062D\u0633\u0646 \u0686\u0627\u0648\u0634\u06CC - \u0645\u06CC\u200C\u0628\u0627\u0631\u062F (\u0622\u0647\u0646\u06AF \u0627\u0635\u0644\u06CC)", "\u0645\u062D\u0633\u0646 \u0686\u0627\u0648\u0634\u06CC - \u0645\u06CC\u200C\u0628\u0627\u0631\u062F (\u06A9\u0627\u0648\u0631)"),
            Cat4Spec("\u0627\u0628\u06CC", "\u062E\u0644\u06CC\u062C \u0641\u0627\u0631\u0633 (\u0627\u062C\u0631\u0627\u06CC \u0632\u0646\u062F\u0647)", 320, "\u0627\u0628\u06CC - \u062E\u0644\u06CC\u062C \u0641\u0627\u0631\u0633 (Live)", "\u0627\u0628\u06CC - \u062E\u0644\u06CC\u062C \u0641\u0627\u0631\u0633 (\u0622\u0647\u0646\u06AF \u0627\u0635\u0644\u06CC)", "\u0627\u0628\u06CC - \u062E\u0644\u06CC\u062C \u0641\u0627\u0631\u0633 (\u0631\u06CC\u0645\u06CC\u06A9\u0633)"),
            Cat4Spec("\u0645\u062D\u0633\u0646 \u06CC\u06AF\u0627\u0646\u0647", "\u0631\u06AF \u062E\u0648\u0627\u0628 (\u0627\u06A9\u0648\u0633\u062A\u06CC\u06A9)", 230, "\u0645\u062D\u0633\u0646 \u06CC\u06AF\u0627\u0646\u0647 - \u0631\u06AF \u062E\u0648\u0627\u0628 (Acoustic)", "\u0645\u062D\u0633\u0646 \u06CC\u06AF\u0627\u0646\u0647 - \u0631\u06AF \u062E\u0648\u0627\u0628 (Official Audio)", "\u0645\u062D\u0633\u0646 \u06CC\u06AF\u0627\u0646\u0647 - \u0631\u06AF \u062E\u0648\u0627\u0628 (\u0631\u06CC\u0645\u06CC\u06A9\u0633)"),
            Cat4Spec("\u0634\u0627\u062F\u0645\u0647\u0631 \u0639\u0642\u06CC\u0644\u06CC", "\u062A\u0642\u062F\u06CC\u0631 (\u0628\u06CC\u200C\u06A9\u0644\u0627\u0645)", 265, "\u0634\u0627\u062F\u0645\u0647\u0631 \u0639\u0642\u06CC\u0644\u06CC - \u062A\u0642\u062F\u06CC\u0631 (Instrumental)", "\u0634\u0627\u062F\u0645\u0647\u0631 \u0639\u0642\u06CC\u0644\u06CC - \u062A\u0642\u062F\u06CC\u0631 (\u0622\u0647\u0646\u06AF \u0627\u0635\u0644\u06CC)", "\u0634\u0627\u062F\u0645\u0647\u0631 \u0639\u0642\u06CC\u0644\u06CC - \u062A\u0642\u062F\u06CC\u0631 (\u06A9\u0627\u0648\u0631)"),
            Cat4Spec("\u0647\u0645\u0627\u06CC\u0648\u0646 \u0634\u062C\u0631\u06CC\u0627\u0646", "\u062E\u0648\u0628 \u0634\u062F (\u06A9\u0646\u0633\u0631\u062A)", 290, "\u0647\u0645\u0627\u06CC\u0648\u0646 \u0634\u062C\u0631\u06CC\u0627\u0646 - \u062E\u0648\u0628 \u0634\u062F (\u0644\u0627\u06CC\u0648)", "\u0647\u0645\u0627\u06CC\u0648\u0646 \u0634\u062C\u0631\u06CC\u0627\u0646 - \u062E\u0648\u0628 \u0634\u062F (\u0622\u0647\u0646\u06AF \u0627\u0635\u0644\u06CC)", "\u0647\u0645\u0627\u06CC\u0648\u0646 \u0634\u062C\u0631\u06CC\u0627\u0646 - \u062E\u0648\u0628 \u0634\u062F (\u0628\u06CC\u200C\u06A9\u0644\u0627\u0645)"),
            Cat4Spec("\u0633\u06CC\u0631\u0648\u0627\u0646 \u062E\u0633\u0631\u0648\u06CC", "\u062C\u0627\u062F\u0647 \u0631\u0648\u06CC\u0627\u06CC\u06CC (\u0627\u0633\u0644\u0648)", 270, "\u0633\u06CC\u0631\u0648\u0627\u0646 \u062E\u0633\u0631\u0648\u06CC - \u062C\u0627\u062F\u0647 \u0631\u0648\u06CC\u0627\u06CC\u06CC (Slowed)", "\u0633\u06CC\u0631\u0648\u0627\u0646 \u062E\u0633\u0631\u0648\u06CC - \u062C\u0627\u062F\u0647 \u0631\u0648\u06CC\u0627\u06CC\u06CC (Official Audio)", "\u0633\u06CC\u0631\u0648\u0627\u0646 \u062E\u0633\u0631\u0648\u06CC - \u062C\u0627\u062F\u0647 \u0631\u0648\u06CC\u0627\u06CC\u06CC (\u06A9\u0627\u0648\u0631)")
        )
        cat4Specs.forEachIndexed { zeroIdx, spec ->
            val idx = zeroIdx + 1
            val cid = "cat4_%02d".format(idx)
            val cands = mutableListOf(
                TrackInput(rawText = spec.goodRaw, durationSec = spec.dur, candidateId = "${cid}_good_variant"),
                TrackInput(rawText = spec.studioRaw, durationSec = spec.dur - 10, candidateId = "${cid}_studio_trap"),
                TrackInput(rawText = spec.otherVarRaw, durationSec = spec.dur + 5, candidateId = "${cid}_other_variant"),
                TrackInput(rawText = "Unknown Artist - ${spec.qTitle}", durationSec = spec.dur, candidateId = "${cid}_wrong_artist")
            )
            Collections.shuffle(cands, rng)
            cases.add(
                BenchmarkCase(
                    caseId = cid,
                    category = "cat4_explicit_variants",
                    query = TrackInput(
                        rawText = "${spec.qArtist} - ${spec.qTitle}",
                        title = spec.qTitle,
                        artist = spec.qArtist,
                        durationSec = spec.dur
                    ),
                    candidates = cands,
                    expectedCandidateId = "${cid}_good_variant"
                )
            )
        }

        // Category 5 (10 cases): Short / ambiguous single-word titles across distinct artists
        val cat5Specs = listOf(
            Cat5Spec("Adele", "Hello", 295, listOf("Lionel Richie", "Martin Solveig", "OMFG", "Pop Smoke")),
            Cat5Spec("The Kid LAROI & Justin Bieber", "Stay", 141, listOf("Rihanna", "Zedd", "Lisa Loeb", "Maurice Williams")),
            Cat5Spec("OneRepublic", "Run", 168, listOf("Snow Patrol", "Foo Fighters", "Joji", "BTS")),
            Cat5Spec("Pink Floyd", "Time", 413, listOf("Hans Zimmer", "NF", "Alan Parsons Project", "David Bowie")),
            Cat5Spec("Edward Sharpe", "Home", 306, listOf("Phillip Phillips", "Michael Buble", "BTS", "Three Days Grace")),
            Cat5Spec("\u0645\u062D\u0633\u0646 \u0686\u0627\u0648\u0634\u06CC", "\u0628\u0627\u0631\u0648\u0646", 240, listOf("\u0631\u0636\u0627 \u0635\u0627\u062F\u0642\u06CC", "\u0645\u062D\u0633\u0646 \u06CC\u06AF\u0627\u0646\u0647", "\u0633\u06CC\u0627\u0648\u0634 \u0642\u0645\u06CC\u0634\u06CC", "\u0645\u0639\u06CC\u0646")),
            Cat5Spec("\u0627\u0628\u06CC", "\u0639\u0634\u0642", 262, listOf("\u062D\u0628\u06CC\u0628", "\u0633\u062A\u0627\u0631", "\u0634\u0627\u062F\u0645\u0647\u0631 \u0639\u0642\u06CC\u0644\u06CC", "\u062F\u0627\u0631\u06CC\u0648\u0634")),
            Cat5Spec("\u0633\u06CC\u0627\u0648\u0634 \u0642\u0645\u06CC\u0634\u06CC", "\u0634\u0628", 248, listOf("\u0634\u0627\u062F\u0645\u0647\u0631 \u0639\u0642\u06CC\u0644\u06CC", "\u0627\u0628\u06CC", "\u0645\u062D\u0633\u0646 \u0686\u0627\u0648\u0634\u06CC", "\u0647\u0627\u06CC\u062F\u0647")),
            Cat5Spec("\u0645\u0639\u06CC\u0646", "\u067E\u0631\u0648\u0627\u0632", 255, listOf("\u062F\u0627\u0631\u06CC\u0648\u0634", "\u0634\u0627\u062F\u0645\u0647\u0631 \u0639\u0642\u06CC\u0644\u06CC", "\u06AF\u0648\u06AF\u0648\u0634", "\u0633\u06CC\u0631\u0648\u0627\u0646 \u062E\u0633\u0631\u0648\u06CC")),
            Cat5Spec("\u0645\u062D\u0633\u0646 \u06CC\u06AF\u0627\u0646\u0647", "\u062F\u0644\u062A\u0646\u06AF\u06CC", 218, listOf("\u0645\u062D\u0633\u0646 \u0686\u0627\u0648\u0634\u06CC", "\u0645\u0639\u06CC\u0646", "\u0627\u0628\u06CC", "\u0634\u0627\u062F\u0645\u0647\u0631 \u0639\u0642\u06CC\u0644\u06CC"))
        )
        cat5Specs.forEachIndexed { zeroIdx, spec ->
            val idx = zeroIdx + 1
            val cid = "cat5_%02d".format(idx)
            val cands = mutableListOf(
                TrackInput(rawText = "${spec.qArtist} - ${spec.qTitle} (Official Audio)", durationSec = spec.dur, candidateId = "${cid}_good"),
                TrackInput(rawText = "${spec.qArtist} - ${spec.qTitle} (Remix)", durationSec = spec.dur + 20, candidateId = "${cid}_remix")
            )
            spec.otherArtists.forEachIndexed { jIdx, altArt ->
                cands.add(
                    TrackInput(
                        rawText = "$altArt - ${spec.qTitle} (Official Audio)",
                        durationSec = spec.dur,
                        candidateId = "${cid}_other_${jIdx + 1}"
                    )
                )
            }
            Collections.shuffle(cands, rng)
            cases.add(
                BenchmarkCase(
                    caseId = cid,
                    category = "cat5_short_ambiguous_titles",
                    query = TrackInput(
                        rawText = "${spec.qArtist} - ${spec.qTitle}",
                        title = spec.qTitle,
                        artist = spec.qArtist,
                        durationSec = spec.dur
                    ),
                    candidates = cands,
                    expectedCandidateId = "${cid}_good"
                )
            )
        }

        // Category 6 (10 cases): Negative / Abstention -> MUST return NO_MATCH (matched == false)
        val cat6Specs = listOf(
            Cat6Spec(
                "cat6_01", "Adele", "Hello", 295,
                listOf(
                    TrackInput("Lionel Richie - Hello (Official Audio)", durationSec = 295, candidateId = "c1"),
                    TrackInput("Martin Solveig - Hello (Official Video)", durationSec = 295, candidateId = "c2"),
                    TrackInput("Pop Smoke - Hello (Official Audio)", durationSec = 295, candidateId = "c3")
                ),
                "Wrong artist only for single-word title"
            ),
            Cat6Spec(
                "cat6_02", "Daft Punk", "Get Lucky", 248,
                listOf(
                    TrackInput("Daft Punk - Get Lucky (Remix)", durationSec = 248, candidateId = "c1"),
                    TrackInput("Daft Punk - Get Lucky (Acoustic Cover)", durationSec = 248, candidateId = "c2"),
                    TrackInput("Daft Punk - Get Lucky (Live)", durationSec = 248, candidateId = "c3"),
                    TrackInput("Daft Punk - Get Lucky (Slowed + Reverb)", durationSec = 248, candidateId = "c4")
                ),
                "Variant-only pool for studio query"
            ),
            Cat6Spec(
                "cat6_03", "\u0645\u062D\u0633\u0646 \u0686\u0627\u0648\u0634\u06CC", "\u0645\u06CC\u200C\u0628\u0627\u0631\u062F", 230,
                listOf(
                    TrackInput("\u0645\u062D\u0633\u0646 \u0686\u0627\u0648\u0634\u06CC - \u0645\u06CC \u0628\u0627\u0631\u062F (\u0631\u06CC\u0645\u06CC\u06A9\u0633)", durationSec = 230, candidateId = "c1"),
                    TrackInput("\u0645\u062D\u0633\u0646 \u0686\u0627\u0648\u0634\u06CC - \u0645\u06CC \u0628\u0627\u0631\u062F (\u0628\u06CC\u200C\u06A9\u0644\u0627\u0645)", durationSec = 230, candidateId = "c2"),
                    TrackInput("\u0645\u062D\u0633\u0646 \u0686\u0627\u0648\u0634\u06CC - \u0645\u06CC \u0628\u0627\u0631\u062F (\u06A9\u0627\u0631\u0627\u0626\u0648\u06A9\u0647)", durationSec = 230, candidateId = "c3")
                ),
                "Persian variant-only pool for studio query"
            ),
            Cat6Spec(
                "cat6_04", "Coldplay", "Midnight Mirage Unreleased", 210,
                listOf(
                    TrackInput("Coldplay - Yellow (Official Video)", durationSec = 269, candidateId = "c1"),
                    TrackInput("Coldplay - Clocks (Official Audio)", durationSec = 307, candidateId = "c2"),
                    TrackInput("Coldplay - Fix You (Official Audio)", durationSec = 295, candidateId = "c3")
                ),
                "Nonexistent track for same artist"
            ),
            Cat6Spec(
                "cat6_05", "Ebi", "Khalij Fars (Live)", 320,
                listOf(
                    TrackInput("Ebi - Khalij Fars (Official Audio)", durationSec = 278, candidateId = "c1"),
                    TrackInput("Ebi - Khalij Fars (Remix)", durationSec = 290, candidateId = "c2")
                ),
                "Requested Live variant absent from pool"
            ),
            Cat6Spec(
                "cat6_06", "Homayoun Shajarian", "Morgh-e Sahar", 310,
                listOf(
                    TrackInput("\u0645\u062D\u0645\u062F\u0631\u0636\u0627 \u0634\u062C\u0631\u06CC\u0627\u0646 - \u0645\u0631\u063A \u0633\u062D\u0631", durationSec = 310, candidateId = "c1"),
                    TrackInput("Alireza Ghorbani - Morgh-e Sahar", durationSec = 310, candidateId = "c2")
                ),
                "Wrong Shajarian artist disambiguation"
            ),
            Cat6Spec(
                "cat6_07", "The Beatles", "Hello", 190,
                listOf(
                    TrackInput("The Beatles - Hello Goodbye (Official Video)", durationSec = 210, candidateId = "c1"),
                    TrackInput("Adele - Hello (Official Audio)", durationSec = 295, candidateId = "c2")
                ),
                "Title prefix collision"
            ),
            Cat6Spec(
                "cat6_08", "Queen", "Bohemian Rhapsody", 354,
                listOf(
                    TrackInput("Queen - Bohemian Rhapsody (Radio Edit)", durationSec = 240, candidateId = "c1"),
                    TrackInput("Queen - Bohemian Rhapsody (Tribute)", durationSec = 354, candidateId = "c2"),
                    TrackInput("Queen - Bohemian Rhapsody (8D)", durationSec = 354, candidateId = "c3")
                ),
                "Duration mismatch + variant-only traps"
            ),
            Cat6Spec(
                "cat6_09", "\u062F\u0627\u0631\u06CC\u0648\u0634", "\u0639\u0634\u0642", 250,
                listOf(
                    TrackInput("\u062F\u0627\u0631\u06CC\u0648\u0634 - \u0627\u0634\u06A9", durationSec = 250, candidateId = "c1"),
                    TrackInput("\u0627\u0628\u06CC - \u0639\u0634\u0642", durationSec = 250, candidateId = "c2")
                ),
                "Minimal Persian phonetic trap"
            ),
            Cat6Spec(
                "cat6_10", "Sirvan Khosravi", "Zemestoon", 220,
                listOf(
                    TrackInput("Taylor Swift - Anti-Hero (Official Video)", durationSec = 200, candidateId = "c1"),
                    TrackInput("\u0647\u0627\u06CC\u062F\u0647 - \u0633\u0648\u063A\u0627\u062A\u06CC", durationSec = 290, candidateId = "c2")
                ),
                "Completely unrelated candidates"
            )
        )
        for (spec in cat6Specs) {
            val shuffled = spec.candidates.toMutableList()
            Collections.shuffle(shuffled, rng)
            cases.add(
                BenchmarkCase(
                    caseId = spec.caseId,
                    category = "cat6_negative_abstention",
                    query = TrackInput(
                        rawText = "${spec.qArtist} - ${spec.qTitle}",
                        title = spec.qTitle,
                        artist = spec.qArtist,
                        durationSec = spec.dur
                    ),
                    candidates = shuffled,
                    expectedCandidateId = null,
                    notes = spec.notes
                )
            )
        }

        return cases
    }

    private fun runCategoryAssertions(targetCategory: String) {
        val cases = buildAdversarialDataset().filter { it.category == targetCategory }
        assertTrue("Expected cases for $targetCategory", cases.isNotEmpty())
        for (c in cases) {
            val decision: MatchDecision = TrackMatcher.selectBestCandidate(c.query, c.candidates)
            if (c.expectedCandidateId != null) {
                assertTrue(
                    "${c.caseId} expected match ${c.expectedCandidateId}, got null (bestScore=${decision.bestDetail?.score})",
                    decision.matched && decision.selectedCandidate != null
                )
                assertEquals(
                    "${c.caseId} selected wrong candidate",
                    c.expectedCandidateId,
                    decision.selectedCandidate!!.candidateId
                )
            } else {
                assertFalse(
                    "${c.caseId} (${c.notes}) expected NO_MATCH, got ${decision.selectedCandidate?.candidateId} (score=${decision.bestDetail?.score})",
                    decision.matched || decision.selectedCandidate != null
                )
            }
        }
    }

    @Test
    fun `unit invariants for normalization noise stripping variant tags and hard caps`() {
        assertEquals(
            "\u06CC\u06A9\u0647\u0627\u0627\u0627",
            TrackMatcher.normalizeUnicodeAndPersian(" \u064A\u0643\u0629\u0623\u0625\u0622\u0640\u0650 ")
        )
        assertEquals(
            "\u0645\u06CC \u0628\u0627\u0631\u062F test",
            TrackMatcher.normalizeUnicodeAndPersian("\u0645\u06CC\u200C\u0628\u0627\u0631\u062F - Test")
        )
        assertEquals(
            "adele - hello",
            TrackMatcher.stripBenignMediaNoise("Adele - Hello (Official Music Video) [4K Remastered]")
        )
        assertEquals(
            setOf("slowed", "reverb"),
            TrackMatcher.extractVariantTags("Daft Punk - Get Lucky (Slowed + Reverb)")
        )
        assertEquals(
            setOf("remix", "live"),
            TrackMatcher.extractVariantTags("\u0645\u062D\u0633\u0646 - \u0628\u0627\u0631\u0648\u0646 (\u0631\u06CC\u0645\u06CC\u06A9\u0633 \u0627\u062C\u0631\u0627\u06CC \u0632\u0646\u062F\u0647)")
        )

        val capExtra = TrackMatcher.scoreCandidate(
            TrackInput(rawText = "Adele - Hello"),
            TrackInput(rawText = "Adele - Hello (Remix)")
        )
        assertTrue("Extra variant cap violated: ${capExtra.score}", capExtra.score <= 0.65)

        val capMissing = TrackMatcher.scoreCandidate(
            TrackInput(rawText = "Adele - Hello (Live)"),
            TrackInput(rawText = "Adele - Hello (Official Audio)")
        )
        assertTrue("Missing variant cap violated: ${capMissing.score}", capMissing.score <= 0.72)
    }

    @Test
    fun `TC-P2-09 cat1 global english 25 cases match studio original`() {
        runCategoryAssertions("cat1_global_english")
    }

    @Test
    fun `TC-P2-10 cat2 native persian 25 cases match across arabic yeh kaf and ZWNJ`() {
        runCategoryAssertions("cat2_native_persian")
    }

    @Test
    fun `TC-P2-11 cat3 finglish persian 15 cases match cross-script across all 15 artists`() {
        runCategoryAssertions("cat3_finglish_persian")
    }

    @Test
    fun `TC-P2-12 cat4 explicit variant 15 cases beat studio versions`() {
        runCategoryAssertions("cat4_explicit_variants")
    }

    @Test
    fun `TC-P2-13 cat5 short ambiguous titles 10 cases disambiguate by artist`() {
        runCategoryAssertions("cat5_short_ambiguous_titles")
    }

    @Test
    fun `TC-P2-14 cat6 negative abstention 10 cases return NO_MATCH`() {
        runCategoryAssertions("cat6_negative_abstention")
    }

    @Test
    fun `full 100-case benchmark achieves 1_0 precision 1_0 recall and zero remix false positives`() {
        val cases = buildAdversarialDataset()
        assertEquals(100, cases.size)

        var tp = 0
        var fp = 0
        var fn = 0
        var tn = 0
        var remixCoverFp = 0

        for (c in cases) {
            val decision = TrackMatcher.selectBestCandidate(c.query, c.candidates)
            val selId = decision.selectedCandidate?.candidateId
            if (c.expectedCandidateId != null) {
                if (selId == c.expectedCandidateId) {
                    tp++
                } else if (selId == null) {
                    fn++
                } else {
                    fp++
                    fn++
                    val d = decision.bestDetail
                    if (d != null && (d.extraVariants.isNotEmpty() || d.missingVariants.isNotEmpty())) {
                        remixCoverFp++
                    }
                }
            } else {
                if (selId == null) {
                    tn++
                } else {
                    fp++
                    val d = decision.bestDetail
                    if (d != null && (d.extraVariants.isNotEmpty() || d.missingVariants.isNotEmpty())) {
                        remixCoverFp++
                    }
                }
            }
        }

        val precision = if (tp + fp > 0) tp.toDouble() / (tp + fp) else 1.0
        val recall = tp.toDouble() / 90.0
        val abstentionAcc = tn.toDouble() / 10.0

        assertEquals(90, tp)
        assertEquals(0, fp)
        assertEquals(0, fn)
        assertEquals(10, tn)
        assertEquals(0, remixCoverFp)
        assertEquals(1.0, precision, 1e-9)
        assertEquals(1.0, recall, 1e-9)
        assertEquals(1.0, abstentionAcc, 1e-9)
    }

    @Test
    fun `TC-P2-15 buildCanonicalTrackKey is invariant across Arabic forms ZWNJ casing and noise`() {
        val hexRegex = Regex("^[0-9a-f]{64}$")

        val persianCanonical = TrackMatcher.buildCanonicalTrackKey(
            artist = "\u0645\u062D\u0633\u0646 \u0686\u0627\u0648\u0634\u06CC",
            title = "\u0645\u06CC\u200C\u0628\u0627\u0631\u062F"
        )
        val persianArabicVariants = TrackMatcher.buildCanonicalTrackKey(
            artist = "\u0645\u062D\u0633\u0646 \u0686\u0627\u0648\u0634\u064A",
            title = "\u0645\u064A \u0628\u0627\u0631\u062F (Official Audio)"
        )
        assertTrue("Expected 64-hex key, got $persianCanonical", hexRegex.matches(persianCanonical))
        assertEquals(persianCanonical, persianArabicVariants)

        val enCanonical = TrackMatcher.buildCanonicalTrackKey(
            artist = "Daft Punk",
            title = "Get Lucky"
        )
        val enNoisy = TrackMatcher.buildCanonicalTrackKey(
            artist = "  DAFT PUNK ",
            title = "Get Lucky (Official Music Video) [4K Remastered]"
        )
        assertTrue("Expected 64-hex key, got $enCanonical", hexRegex.matches(enCanonical))
        assertEquals(enCanonical, enNoisy)

        val enRemix = TrackMatcher.buildCanonicalTrackKey(
            artist = "Daft Punk",
            title = "Get Lucky",
            variantTags = setOf("remix")
        )
        assertTrue(hexRegex.matches(enRemix))
        assertNotEquals(enCanonical, enRemix)
        assertNotNull(TrackMatcher.TARGET_THRESHOLD)
    }
}
