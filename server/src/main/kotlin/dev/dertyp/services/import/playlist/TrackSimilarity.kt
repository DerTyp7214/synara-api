package dev.dertyp.services.import.playlist

import dev.dertyp.core.normalizedKey
import dev.dertyp.core.splitTitleTags
import dev.dertyp.data.TitleTag
import dev.dertyp.data.TitleTagKind
import dev.dertyp.services.youtube.YoutubeMusicTrack
import dev.dertyp.services.youtube.YoutubeMusicVideoType
import java.text.Normalizer
import kotlin.math.abs
import kotlin.time.Duration.Companion.seconds

internal data class TrackSimilarity(
    val rating: PlaylistMatchRating,
    val differences: Int,
    val durationGapMs: Long,
    val otherArtist: Boolean = false,
    val otherTitle: Boolean = false,
    val otherVersion: Boolean = false,
    /** Both lengths are known and differ by more than the tolerance. */
    val otherLength: Boolean = false,
)

internal class TrackProfile(track: YoutubeMusicTrack) {
    private class Reading(val title: String, val versions: List<String>, val artists: List<String>) {
        val titleKey = title.matchKey()
        val versionKeys = versions.map { it.versionKey() }.toSet()
        val artistKeys = artistKeys(artists)
    }

    private val durationMs = track.durationMs
    private val toleranceMs =
        if (track.videoType == YoutubeMusicVideoType.MUSIC_VIDEO) MUSIC_VIDEO_TOLERANCE_MS else TOLERANCE_MS
    private val readings: List<Reading> = readings(track)

    val searchTitle: String = readings.first().title
    val searchVersions: List<String> = readings.first().versions
    val searchArtist: String? = readings.first().artists.firstOrNull()

    fun compare(title: String, tags: List<TitleTag>, artists: List<String>, durationMs: Long?): TrackSimilarity {
        val split = title.plainText().splitTitleTags()
        val titleKey = split.title.matchKey()
        val versionKeys = versions(split.tags + tags).map { it.versionKey() }.toSet()
        val candidateArtists = artistKeys(artists)
        val gap = if (this.durationMs == null || durationMs == null || durationMs <= 0) null
        else abs(this.durationMs - durationMs)
        val closeDuration = gap != null && gap <= toleranceMs

        return readings.map { reading ->
            val sameTitle = titleKey == reading.titleKey
            val relatedTitle = sameTitle || containsWords(titleKey, reading.titleKey) || containsWords(reading.titleKey, titleKey)
            val sameVersion = versionKeys == reading.versionKeys
            val sharedArtist = candidateArtists.any { it in reading.artistKeys }
            val rating = when {
                sameTitle && sameVersion && sharedArtist && closeDuration -> PlaylistMatchRating.CLEAR
                relatedTitle && sharedArtist -> PlaylistMatchRating.UNCERTAIN
                sameTitle && closeDuration -> PlaylistMatchRating.UNCERTAIN
                else -> PlaylistMatchRating.NONE
            }
            TrackSimilarity(
                rating = rating,
                differences = listOf(sharedArtist, sameTitle, sameVersion, closeDuration).count { !it },
                durationGapMs = gap ?: Long.MAX_VALUE,
                otherArtist = !sharedArtist,
                otherTitle = !sameTitle,
                otherVersion = !sameVersion,
                otherLength = gap != null && !closeDuration,
            )
        }.minWith(compareBy({ it.rating }, { it.differences }))
    }

    private companion object {
        val TOLERANCE_MS = 3.seconds.inWholeMilliseconds
        val MUSIC_VIDEO_TOLERANCE_MS = 10.seconds.inWholeMilliseconds

        val IGNORED_KINDS = setOf(TitleTagKind.FEAT, TitleTagKind.PROD, TitleTagKind.REMASTER)
        val IGNORED_VERSIONS = setOf("original mix", "original version", "album version", "bonus track", "deluxe", "deluxe edition")
        val VIDEO_WORDS = setOf(
            "official", "officiel", "oficial", "offizielles", "music", "musik", "lyric", "lyrics", "video", "videoclip",
            "clip", "audio", "visualizer", "visualiser", "mv", "hd", "hq", "4k",
        )
        val bracketSegment = Regex("""\s*[(\[]([^()\[\]]*)[)\]]""")
        val trailingVideoNote = Regex(
            """\s*[-|]?\s*\bofficial\s+(?:(?:music|lyrics?|hd|4k)\s+)*(?:video|audio|visuali[sz]er)\s*$""",
            RegexOption.IGNORE_CASE,
        )
        val artistTitleSeparator = Regex("""\s+[-–—]\s+""")
        val artistSeparator = Regex(
            """\s*(?:[,;/&、×]|\s(?:feat\.?|ft\.?|featuring|with|x|and|vs\.?)\s)\s*""",
            RegexOption.IGNORE_CASE,
        )
        val versionWord = Regex("""\bversion\b""")

        fun readings(track: YoutubeMusicTrack): List<Reading> {
            val isVideo = track.videoType != YoutubeMusicVideoType.SONG
            val title = track.title.plainText()
            val artists = track.artists.map { it.plainText() }
            val split = (if (isVideo) withoutVideoNotes(title) else title).splitTitleTags()
            val whole = Reading(split.title, versions(split.tags), artists)
            if (!isVideo) return listOf(whole)
            val parts = split.title.split(artistTitleSeparator, limit = 2)
            if (parts.size < 2 || parts.any { it.isBlank() }) return listOf(whole)
            val named = Reading(parts[1], whole.versions, listOf(parts[0]) + artists)
            return listOf(named, whole)
        }

        fun withoutVideoNotes(title: String): String {
            val stripped = title.replace(bracketSegment) { match ->
                val words = match.groupValues[1].normalizedKey().split(' ')
                if (words.all { it in VIDEO_WORDS }) "" else match.value
            }.replace(trailingVideoNote, "").trim()
            return stripped.ifEmpty { title }
        }

        fun versions(tags: List<TitleTag>): List<String> = tags
            .filter { it.kind !in IGNORED_KINDS && it.label.normalizedKey() !in IGNORED_VERSIONS }
            .map { it.label }

        fun String.versionKey(): String {
            val key = plainText().normalizedKey()
            return key.replace(versionWord, "").trim().ifEmpty { key }
        }

        fun String.matchKey(): String = plainText().let { it.normalizedKey().ifEmpty { it.lowercase().trim() } }

        fun artistKeys(artists: List<String>): Set<String> = artists
            .map { it.plainText() }
            .flatMap { it.split(artistSeparator) + it }
            .map { it.normalizedKey().removePrefix("the ") }
            .filter { it.isNotEmpty() }
            .toSet()

        fun containsWords(haystack: String, needle: String): Boolean =
            needle.isNotEmpty() && " $haystack ".contains(" $needle ")
    }
}

/**
 * Folds decorative Unicode into plain text (NFKC): mathematical bold or italic letters such as
 * "𝐑𝐨𝐜𝐤", full-width letters and brackets, ligatures. Playlist titles use them for styling, while
 * catalogues and search APIs only know the plain spelling (Tidal even refuses such a query).
 */
internal fun String.plainText(): String = Normalizer.normalize(this, Normalizer.Form.NFKC)
