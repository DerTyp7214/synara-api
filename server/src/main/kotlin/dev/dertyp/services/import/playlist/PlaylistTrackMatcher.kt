package dev.dertyp.services.import.playlist

import dev.dertyp.core.HttpClientPriority
import dev.dertyp.core.fullTitle
import dev.dertyp.data.UserSong
import dev.dertyp.plugins.IImporter
import dev.dertyp.plugins.PluginManager
import dev.dertyp.services.Service
import dev.dertyp.services.SongService
import dev.dertyp.services.gamdl.GamdlService
import dev.dertyp.services.import.ImportBackend
import dev.dertyp.services.import.ImporterProxy
import dev.dertyp.services.import.Type
import dev.dertyp.services.import.Youtube
import dev.dertyp.services.metadata.AppleMusicService
import dev.dertyp.services.metadata.IMetadataService
import dev.dertyp.services.metadata.IMetadataService.MetadataType
import dev.dertyp.services.metadata.MetadataService
import dev.dertyp.services.youtube.YoutubeMusicTrack
import dev.dertyp.utils.parsers.ParserFactory
import io.ktor.server.application.ApplicationEnvironment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.util.UUID

class PlaylistTrackMatcher(
    private val songService: SongService,
    private val pluginManager: PluginManager,
    private val importerProxy: ImporterProxy,
    private val environment: ApplicationEnvironment,
) : Service() {
    private class ExternalSource(val source: PlaylistMatchSource, val type: MetadataType, val importer: IImporter)

    private class Rated(val candidate: PlaylistMatchCandidate, val similarity: TrackSimilarity, val order: Int)

    private class SourceResult(val rated: List<Rated>, val failed: PlaylistMatchSource? = null)

    fun importSources(): List<PlaylistMatchSource> = externalSources().map { it.source }

    suspend fun match(
        track: YoutubeMusicTrack,
        userId: UUID,
        priority: HttpClientPriority = HttpClientPriority.NORMAL,
    ): PlaylistTrackMatch {
        val profile = TrackProfile(track)
        val results = mutableListOf(attempt(PlaylistMatchSource.LIBRARY) { matchLibrary(track, profile, userId) })

        for ((index, external) in externalSources().withIndex()) {
            if (results.any { it.isClear() }) break
            results += attempt(external.source) {
                val query = searchTerms(
                    listOf(profile.searchTitle) + profile.searchVersions + listOfNotNull(profile.searchArtist)
                )
                searchExternal(external, query, EXTERNAL_SEARCH_LIMIT, profile, index + 1, priority)
            }
        }

        val candidates = results.flatMap { it.rated }
            .filter { it.candidate.rating != PlaylistMatchRating.NONE }
            .sortedWith(BEST_FIRST)
            .map { it.candidate }
            .distinctBy { it.id }
            .take(MAX_CANDIDATES)
        return PlaylistTrackMatch(
            rating = candidates.firstOrNull()?.rating ?: PlaylistMatchRating.NONE,
            candidates = candidates,
            failedSources = results.mapNotNull { it.failed },
        )
    }

    suspend fun search(
        query: String,
        track: YoutubeMusicTrack,
        userId: UUID,
        limitPerSource: Int = MANUAL_SEARCH_LIMIT,
    ): PlaylistCandidateSearch {
        val terms = searchTerms(listOf(query))
        if (terms.isEmpty()) return PlaylistCandidateSearch(emptyList(), emptyList())
        val profile = TrackProfile(track)
        val results = coroutineScope {
            val library = async {
                attempt(PlaylistMatchSource.LIBRARY) { searchLibrary(terms, limitPerSource, profile, userId) }
            }
            val external = externalSources().mapIndexed { index, source ->
                async {
                    attempt(source.source) {
                        searchExternal(source, terms, limitPerSource, profile, index + 1, HttpClientPriority.HIGH)
                    }
                }
            }
            (listOf(library) + external).awaitAll()
        }
        return PlaylistCandidateSearch(
            candidates = results.flatMap { it.rated }.map { it.candidate }.distinctBy { it.id },
            failedSources = results.mapNotNull { it.failed },
        )
    }

    suspend fun candidateById(id: String, track: YoutubeMusicTrack, userId: UUID): PlaylistMatchCandidate? {
        val source = PlaylistMatchSource.entries.firstOrNull { it.prefix == id.substringBefore(':') } ?: return null
        val sourceId = id.substringAfter(':', "")
        val profile = TrackProfile(track)
        return when (source) {
            PlaylistMatchSource.LIBRARY -> {
                val songId = try {
                    UUID.fromString(sourceId)
                } catch (_: IllegalArgumentException) {
                    return null
                }
                songService.byId(songId, userId)?.let { rate(it, profile).candidate }
            }

            PlaylistMatchSource.TIDAL, PlaylistMatchSource.APPLE_MUSIC -> {
                if (sourceId.isEmpty() || !sourceId.all { it in '0'..'9' }) return null
                val external = externalSources().firstOrNull { it.source == source } ?: return null
                metadataService(external).getSongById(sourceId, HttpClientPriority.HIGH)
                    ?.let { rate(it, external, profile, 0).candidate }
            }

            PlaylistMatchSource.YOUTUBE -> videoCandidate(track)?.takeIf { it.id == id }
        }
    }

    fun videoCandidate(track: YoutubeMusicTrack): PlaylistMatchCandidate? {
        val importer = signedInImporters().firstOrNull { it.id == ImportBackend.Youtube.id } ?: return null
        return PlaylistMatchCandidate(
            source = PlaylistMatchSource.YOUTUBE,
            sourceId = track.videoId,
            title = track.title,
            artists = track.artists,
            durationMs = track.durationMs,
            coverUrl = track.coverUrl,
            url = videoUrl(track),
            importerId = importer.id,
            rating = PlaylistMatchRating.UNCERTAIN,
        )
    }

    private fun signedInImporters(): List<IImporter> =
        pluginManager.getAllImporters().filter { it.enabled && it.tokenFileExists() }

    private fun externalSources(): List<ExternalSource> = signedInImporters()
        .sortedByDescending { it.id == importerProxy.defaultService.id }
        .mapNotNull { importer ->
            when (val type = importer.metadataType) {
                MetadataType.tidal -> ExternalSource(PlaylistMatchSource.TIDAL, type, importer)
                MetadataType.appleMusic -> ExternalSource(PlaylistMatchSource.APPLE_MUSIC, type, importer)
                else -> null
            }
        }
        .distinctBy { it.source }

    private suspend fun attempt(source: PlaylistMatchSource, search: suspend () -> List<Rated>): SourceResult = try {
        SourceResult(search())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logger.warn("Searching $source for a playlist track failed: ${e.message}")
        SourceResult(emptyList(), failed = source)
    }

    private suspend fun matchLibrary(track: YoutubeMusicTrack, profile: TrackProfile, userId: UUID): List<Rated> {
        val url = videoUrl(track)
        val imported = songService.byOriginalUrls(listOf(url), userId)[url]
        if (imported != null) return listOf(rate(imported, profile, PlaylistMatchRating.CLEAR))

        val title = searchTerms(listOf(profile.searchTitle))
        val withArtist = searchTerms(listOfNotNull(profile.searchTitle, profile.searchArtist))
        for (query in listOf(withArtist, title).distinct()) {
            if (query.isEmpty()) continue
            val rated = searchLibrary(query, LIBRARY_SEARCH_LIMIT, profile, userId)
            if (rated.any { it.candidate.rating != PlaylistMatchRating.NONE }) return rated
        }
        return emptyList()
    }

    private suspend fun searchLibrary(query: String, limit: Int, profile: TrackProfile, userId: UUID): List<Rated> =
        songService.rankedSearch(0, limit, query, explicit = true, userId = userId).data.map { rate(it, profile) }

    private suspend fun searchExternal(
        external: ExternalSource,
        query: String,
        limit: Int,
        profile: TrackProfile,
        order: Int,
        priority: HttpClientPriority,
    ): List<Rated> {
        if (query.isEmpty()) return emptyList()
        return metadataService(external).searchSongs(query, limit, priority)
            .filter { it.id.isNotBlank() }
            .take(limit)
            .map { rate(it, external, profile, order) }
    }

    private fun metadataService(external: ExternalSource): MetadataService =
        MetadataService.getMetadataService(external.type, environment)

    private fun rate(song: UserSong, profile: TrackProfile, rating: PlaylistMatchRating? = null): Rated {
        val artists = song.artists.map { it.name }
        val similarity = profile.compare(song.title, song.tags, artists, song.duration)
        val candidate = PlaylistMatchCandidate(
            source = PlaylistMatchSource.LIBRARY,
            sourceId = song.id.toString(),
            title = song.fullTitle,
            artists = artists,
            album = song.album?.name,
            durationMs = song.duration,
            explicit = song.explicit,
            coverId = song.coverId,
            songId = song.id,
            rating = rating ?: similarity.rating,
        )
        return Rated(candidate, similarity, LIBRARY_ORDER)
    }

    private fun rate(song: IMetadataService.Track, external: ExternalSource, profile: TrackProfile, order: Int): Rated {
        val durationMs = song.duration.inWholeMilliseconds.takeIf { it > 0 }
        val similarity = profile.compare(song.title, emptyList(), song.artists, durationMs)
        val candidate = PlaylistMatchCandidate(
            source = external.source,
            sourceId = song.id,
            title = song.title,
            artists = song.artists,
            album = song.albumTitle,
            durationMs = durationMs,
            explicit = song.explicit,
            coverUrl = coverUrl(song, external.type),
            url = if (external.type == MetadataType.appleMusic) GamdlService.songUrl(song.id)
            else ParserFactory.toUrl("tidal", song.id, Type.SONG),
            importerId = external.importer.id,
            rating = similarity.rating,
        )
        return Rated(candidate, similarity, order)
    }

    private fun coverUrl(song: IMetadataService.Track, type: MetadataType): String? {
        val image = song.images.filter { it.width >= COVER_SIZE }.minByOrNull { it.width }
            ?: song.images.maxByOrNull { it.width }
            ?: return null
        return if (type == MetadataType.appleMusic) AppleMusicService.artworkUrlForSize(image.url, COVER_SIZE) else image.url
    }

    private fun videoUrl(track: YoutubeMusicTrack): String = "https://www.youtube.com/watch?v=${track.videoId}"

    private fun searchTerms(parts: List<String>): String =
        parts.joinToString(" ").plainText().replace(nonSearchable, " ").trim()

    private fun SourceResult.isClear(): Boolean = rated.any { it.candidate.rating == PlaylistMatchRating.CLEAR }

    private companion object {
        const val MAX_CANDIDATES = 4
        const val LIBRARY_ORDER = 0
        const val LIBRARY_SEARCH_LIMIT = 25
        const val EXTERNAL_SEARCH_LIMIT = 25
        const val MANUAL_SEARCH_LIMIT = 10
        const val COVER_SIZE = 320
        val nonSearchable = Regex("""[^\p{L}\p{M}\p{N}]+""")
        val BEST_FIRST = compareBy<Rated>(
            { it.candidate.rating },
            { it.similarity.differences },
            { it.order },
            { it.similarity.durationGapMs },
        )
    }
}
