package dev.dertyp.services.import

/** In-memory [TidalAccountCatalog] that records which lookups were made. */
class FakeTidalCatalog(
    override val countryCode: String = "DE",
    private val availability: Map<String, Boolean> = emptyMap(),
    private val albums: Map<String, List<TidalCatalogTrack>> = emptyMap(),
    private val byIsrc: Map<String, List<TidalCatalogTrack>> = emptyMap(),
    private val search: List<TidalCatalogTrack> = emptyList(),
) : TidalAccountCatalog {
    val streamabilityCalls = mutableListOf<List<String>>()
    val isrcCalls = mutableListOf<String>()
    val searchCalls = mutableListOf<String>()

    override suspend fun streamability(trackIds: List<String>): Map<String, Boolean> {
        streamabilityCalls += trackIds
        return trackIds.mapNotNull { id -> availability[id]?.let { id to it } }.toMap()
    }

    override suspend fun albumTracks(albumId: String): List<TidalCatalogTrack>? = albums[albumId]

    override suspend fun tracksByIsrc(isrc: String): List<TidalCatalogTrack> {
        isrcCalls += isrc
        return byIsrc[isrc].orEmpty()
    }

    override suspend fun searchTracks(query: String): List<TidalCatalogTrack> {
        searchCalls += query
        return search
    }

    companion object {
        fun track(
            id: Long,
            title: String,
            streamable: Boolean,
            albumId: Long,
            albumTitle: String,
            isrc: String? = null,
            duration: Int = 170,
            artist: String = "Artist",
            trackNumber: Int? = null,
            volumeNumber: Int? = null,
        ) = TidalCatalogTrack(
            id = id,
            title = title,
            duration = duration,
            allowStreaming = streamable,
            streamReady = streamable,
            trackNumber = trackNumber,
            volumeNumber = volumeNumber,
            isrc = isrc,
            artists = listOf(TidalCatalogTrack.Artist(artist)),
            album = TidalCatalogTrack.Album(albumId, albumTitle),
        )
    }
}
