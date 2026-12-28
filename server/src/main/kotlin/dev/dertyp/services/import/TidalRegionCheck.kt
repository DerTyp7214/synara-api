package dev.dertyp.services.import

import dev.dertyp.core.cleanTitle
import dev.dertyp.services.metadata.IMetadataService
import dev.dertyp.utils.Isrcs
import kotlin.math.abs

/**
 * Checks which Tidal tracks the importer's account may stream in its country and finds a licensed
 * copy of the same recording for the others: another Tidal track with the same ISRC (a territory
 * edition, the single), else one with the same title and artist within [DURATION_TOLERANCE_SECONDS].
 * Only tracks that are not streamable cost per-track lookups.
 */
class TidalRegionCheck(private val catalog: TidalAccountCatalog) {
    companion object {
        const val DURATION_TOLERANCE_SECONDS = 2

        /** The best licensed candidate: from an album titled like [albumTitle] first, then the closest duration. */
        fun pick(candidates: List<TidalCatalogTrack>, albumTitle: String?, seconds: Int): TidalCatalogTrack? {
            val wanted = albumTitle?.let(::normalizeTitle)
            return candidates.minWithOrNull(
                compareBy<TidalCatalogTrack> { if (wanted != null && it.album?.title?.let(::normalizeTitle) == wanted) 0 else 1 }
                    .thenBy { if (seconds > 0) abs(it.duration - seconds) else 0 }
            )
        }

        private fun normalizeTitle(title: String): String = title.cleanTitle().trim().lowercase()
    }

    sealed interface Outcome {
        data object Streamable : Outcome

        /** Not licensed in the account's country; [substitute] is the same recording on a licensed release. */
        data class Substituted(val position: TidalCatalogTrack?, val substitute: TidalCatalogTrack) : Outcome

        /** Not licensed in the account's country and no licensed copy was found. */
        data object Missing : Outcome
    }

    /** Outcome per Tidal track id; tracks Tidal gave no answer for are absent and stay as they are. */
    data class Report(val countryCode: String, val total: Int, val outcomes: Map<String, Outcome>) {
        val blocked: Int get() = outcomes.values.count { it !is Outcome.Streamable }
        val missing: Int get() = outcomes.values.count { it is Outcome.Missing }
        val substituted: Int get() = outcomes.values.count { it is Outcome.Substituted }
        val streamable: Int get() = total - blocked
        fun outcome(trackId: String): Outcome? = outcomes[trackId]
    }

    suspend fun check(tracks: List<IMetadataService.Track>, log: suspend (String) -> Unit): Report {
        val country = catalog.countryCode
        val distinct = tracks.distinctBy { it.id }
        val streamability = catalog.streamability(distinct.map { it.id })
        val unknown = distinct.count { it.id !in streamability }
        if (unknown > 0) log("Tidal gave no availability in $country for $unknown of ${distinct.size} tracks, downloading them as they are")

        val blocked = distinct.filter { streamability[it.id] == false }
        if (blocked.isEmpty()) {
            log("All ${distinct.size - unknown} checked tracks are streamable in $country")
            return Report(country, distinct.size, distinct.filter { it.id in streamability }.associate { it.id to Outcome.Streamable })
        }

        log("${blocked.size} of ${distinct.size} tracks are not licensed in $country, looking for licensed copies")

        val positions = blocked.mapNotNull { it.albumId }.distinct()
            .flatMap { albumId -> catalog.albumTracks(albumId).orEmpty() }
            .associateBy { it.id.toString() }

        val outcomes = linkedMapOf<String, Outcome>()
        distinct.forEach { track ->
            when (streamability[track.id]) {
                true -> outcomes[track.id] = Outcome.Streamable
                false -> {
                    val label = "'${track.title}' (${track.id})"
                    val substitute = findSubstitute(track)
                    outcomes[track.id] = if (substitute != null) {
                        val album = substitute.album?.let { "'${it.title}' (${it.id})" } ?: "?"
                        log("Track $label: not licensed in $country, using Tidal track ${substitute.id} from album $album")
                        Outcome.Substituted(positions[track.id], substitute)
                    } else {
                        log("Track $label: not licensed in $country and no licensed copy found, skipping it")
                        Outcome.Missing
                    }
                }

                null -> Unit
            }
        }

        val report = Report(country, distinct.size, outcomes)
        log(
            "Streamable in $country: ${report.streamable} of ${report.total} tracks; " +
                "${report.substituted} replaced by licensed copies, ${report.missing} missing"
        )
        return report
    }

    private suspend fun findSubstitute(track: IMetadataService.Track): TidalCatalogTrack? {
        val seconds = track.duration.inWholeSeconds.toInt()
        val isrc = track.isrc?.takeIf { it.isNotBlank() }

        if (isrc != null) {
            val normalized = Isrcs.normalize(isrc)
            catalog.tracksByIsrc(isrc).orEmpty()
                .filter { it.streamable && it.id.toString() != track.id }
                .filter { it.isrc == null || Isrcs.normalize(it.isrc) == normalized }
                .let { pick(it, track.albumTitle, seconds) }
                ?.let { return it }
        }

        val artist = track.artists.firstOrNull()
        val query = listOfNotNull(artist, track.title.cleanTitle()).joinToString(" ").takeIf { it.isNotBlank() }
            ?: return null
        val title = normalizeTitle(track.title)
        val artists = track.artists.map { it.lowercase() }.toSet()
        return catalog.searchTracks(query).orEmpty()
            .filter { it.streamable && it.id.toString() != track.id }
            .filter { normalizeTitle(it.title) == title }
            .filter { hit -> artists.isEmpty() || hit.artistNames.any { it.lowercase() in artists } }
            .filter { seconds <= 0 || abs(it.duration - seconds) <= DURATION_TOLERANCE_SECONDS }
            .let { pick(it, track.albumTitle, seconds) }
    }
}
