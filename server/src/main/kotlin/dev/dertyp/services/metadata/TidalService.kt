package dev.dertyp.services.metadata

import dev.dertyp.ApiClient
import dev.dertyp.core.*
import dev.dertyp.credentials.CredentialNames
import dev.dertyp.data.User
import dev.dertyp.plugins.RedisCacheProvider
import dev.dertyp.services.ISyncService
import dev.dertyp.services.models.tidal.*
import dev.dertyp.services.sync.SyncService
import io.ktor.client.call.body
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.server.application.ApplicationEnvironment
import io.ktor.server.util.url
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import org.koin.core.component.inject
import redis.clients.jedis.HostAndPort
import redis.clients.jedis.RedisClusterClient
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalAtomicApi::class)
class TidalService(
    environment: ApplicationEnvironment
) : MetadataService("Tidal", IMetadataService.MetadataType.tidal, environment) {
    override val credentialName: String = CredentialNames.TIDAL_API

    companion object {
        private const val MAX_RETRIES = 5
        private val BASE_RETRY_DELAY = 5.seconds
        private val MAX_RETRY_DELAY = 2.minutes

        private fun isRetryable(status: HttpStatusCode): Boolean =
            status == HttpStatusCode.TooManyRequests ||
                status == HttpStatusCode.RequestTimeout ||
                status.value >= 500

        val RETRY_POLICY = RetryPolicy(
            maxAttempts = MAX_RETRIES + 1,
            isSuccess = { it == HttpStatusCode.OK },
            retryOn = ::isRetryable,
            backoff = { _, attempt -> BASE_RETRY_DELAY * (1 shl attempt.coerceAtMost(10)) },
            honorRetryAfter = true,
            maxDelay = MAX_RETRY_DELAY,
            onError = RetryOnError.THROW,
        )

        private val SONG_SEARCH_RETRY_POLICY = RetryPolicy(
            maxAttempts = 2,
            isSuccess = { it == HttpStatusCode.OK },
            retryOn = ::isRetryable,
            backoff = { _, _ -> BASE_RETRY_DELAY },
            honorRetryAfter = true,
            maxDelay = MAX_RETRY_DELAY,
            onError = RetryOnError.THROW,
        )
    }

    private val jedisConfig by inject<RedisCacheProvider.Config>()
    val jedis by lazy {
        jedisConfig.let {
            if (jedisConfig.host != "none") RedisClusterClient.create(
                HostAndPort(jedisConfig.host, jedisConfig.port)
            )
            else null
        }
    }

    fun List<IMetadataService.Track>.cacheTracks(): List<IMetadataService.Track> {
        jedis?.let {
            for (track in this) writeToJedis(track)
        }

        return this
    }

    fun List<IMetadataService.Album>.cacheAlbums(): List<IMetadataService.Album> {
        jedis?.let {
            for (album in this) writeToJedis(album)
        }

        return this
    }

    fun List<IMetadataService.Artist>.cacheArtists(): List<IMetadataService.Artist> {
        jedis?.let {
            for (artist in this) writeToJedis(artist)
        }

        return this
    }

    fun List<IMetadataService.Playlist>.cachePlaylists(): List<IMetadataService.Playlist> {
        jedis?.let {
            for (playlist in this) writeToJedis(playlist)
        }

        return this
    }

    fun Flow<IMetadataService.FlowPlaylist>.cachePlaylists(): Flow<IMetadataService.FlowPlaylist> {
        return jedis?.let {
            onEach {
                ApplicationScope.scope.launch {
                    writeToJedis(it.collect())
                }
            }
        } ?: this
    }

    private val baseUrl = URLBuilder().apply {
        protocol = URLProtocol.HTTPS
        host = "openapi.tidal.com"
        encodedPath = "v2"
    }

    private fun getUrl(path: String? = null, block: URLBuilder.() -> Unit = {}): String {
        return url {
            takeFrom(baseUrl)
            if (!path.isNullOrBlank()) appendPathSegments(path)
            block()
        }
    }

    private suspend fun makeRequest(
        url: String,
        user: User? = null,
        priority: HttpClientPriority = HttpClientPriority.NORMAL
    ): HttpResponse {
        return ApiClient.queueInstance.enqueue(url, priority) {
            val userAuthorization = user?.let {
                SyncService.getInstance(it, environment, ISyncService.SyncServiceType.tidal)
                    .getAccessToken()?.let { token -> "${token.tokenType} ${token.accessToken}" }
            }
            val authorization = userAuthorization
                ?: getAccessToken().let { token -> "${token.tokenType} ${token.accessToken}" }
            header(HttpHeaders.Authorization, authorization)
            header(HttpHeaders.Accept, "application/vnd.api+json")
        }
    }

    private suspend fun tidalGet(
        url: String,
        operation: String,
        priority: HttpClientPriority,
        user: User? = null,
        policy: RetryPolicy = RETRY_POLICY,
    ): HttpResponse? = retryingGet(
        policy = policy,
        label = "[$operation]",
        logger = logger,
        request = { makeRequest(url, user, priority) },
        onGiveUp = { response, retries ->
            val reason = if (isRetryable(response.status)) "after $retries retries" else "without retry"
            logger.warn("[$operation]: request failed with ${response.status} $reason: $url")
            logger.debug(response.bodyAsText())
        },
    ) { it }

    private suspend fun logParseFailure(operation: String, url: String, response: HttpResponse, e: Exception) {
        val body = try {
            response.bodyAsText()
        } catch (c: CancellationException) {
            throw c
        } catch (_: Exception) {
            null
        }
        logger.error("[$operation]: failed to handle response from $url: $body", e)
    }

    override suspend fun searchArtists(
        query: String,
        limit: Int,
        priority: HttpClientPriority
    ): List<IMetadataService.Artist> {
        val url = getUrl("searchResults") {
            encodedPath += "/" + query.encodeURLParameter()

            parameters {
                append("include", "artists")
                append("countryCode", "US")
            }
        }

        val response = tidalGet(url, "searchArtists", priority) ?: return emptyList()

        val searchResponse =
            response.body<SearchResultsSingleResourceDataDocument<ArtistsAttributes, ArtistsRelationships>>()

        return getArtistsByIds(searchResponse.included.map { it.id })
    }

    override suspend fun search(
        query: String,
        limit: Int,
        priority: HttpClientPriority
    ): List<IMetadataService.Track> =
        searchTrackIds(query, "search", priority)?.let { getTracksByIds(it) } ?: emptyList()

    override suspend fun searchSongs(
        query: String,
        limit: Int,
        priority: HttpClientPriority
    ): List<IMetadataService.Track> {
        val ids = searchTrackIds(query, "searchSongs", priority, SONG_SEARCH_RETRY_POLICY)?.take(limit)
            ?: throw MetadataUnavailableException("Tidal did not answer the song search")
        if (ids.isEmpty()) return emptyList()
        val tracks = getTracksByIds(ids, priority).associateBy { it.id }
        if (tracks.isEmpty()) throw MetadataUnavailableException("Tidal did not return the found songs")
        return ids.mapNotNull { tracks[it] }
    }

    private suspend fun searchTrackIds(
        query: String,
        operation: String,
        priority: HttpClientPriority,
        policy: RetryPolicy = RETRY_POLICY,
    ): List<String>? {
        val url = getUrl("searchResults") {
            encodedPath += "/" + query.encodeURLParameter()

            parameters {
                append("include", "tracks")
                append("countryCode", "US")
            }
        }

        val response = tidalGet(url, operation, priority, policy = policy) ?: return null

        val searchResponse =
            response.body<SearchResultsSingleResourceDataDocument<TracksAttributes, TracksRelationships>>()

        return searchResponse.included.map { it.id }
    }

    override suspend fun searchAlbums(
        query: String,
        limit: Int,
        includeTracks: Boolean,
        priority: HttpClientPriority
    ): List<IMetadataService.Album> {
        val url = getUrl("searchResults") {
            encodedPath += "/" + query.encodeURLParameter()

            parameters {
                append("include", if (includeTracks) "albums,tracks" else "albums")
                append("countryCode", "US")
            }
        }

        val response = tidalGet(url, "searchAlbums", priority) ?: return emptyList()

        val searchResponse =
            response.body<SearchResultsSingleResourceDataDocument<JsonAttribute, JsonAttribute>>()
        val included = searchResponse.included

        val albumIds = mutableSetOf<String>()

        albumIds.addAll(included.mapAttributes<AlbumsAttributes>().keys)

        if (includeTracks) {
            included.forEach { item ->
                if (item.type == "tracks") {
                    val relationshipsElement = item.relationships?.element ?: return@forEach
                    val relationships =
                        ApplicationScope.json.decodeFromJsonElement(
                            TracksRelationships.serializer(),
                            relationshipsElement
                        )
                    relationships.albums?.data?.firstOrNull()?.id?.let { albumIds.add(it) }
                }
            }
        }

        val albums = getAlbumsByIds(albumIds.toList()).associateBy { it.id }
        return albumIds.mapNotNull { albums[it] }
    }

    private suspend fun getImages(
        urlPath: String?,
        priority: HttpClientPriority = HttpClientPriority.NORMAL
    ): List<ArtworkFile> {
        if (urlPath == null) return emptyList()

        val url = getUrl {
            appendPathSegments(Url(urlPath).segments)

            parameters {
                append("include", "profileArt")
                append("countryCode", "US")
            }
        }

        val response = tidalGet(url, "getImages", priority) ?: return emptyList()

        val imagesResponse =
            response.body<ArtworksMultiResourceDataDocument<ArtworksAttributes, ArtworksRelationships>>()

        return imagesResponse.included.firstOrNull()?.attributes?.files ?: emptyList()
    }

    override suspend fun getAlbumIdByTrackId(
        trackId: String,
        priority: HttpClientPriority
    ): String? {
        val url = getUrl("/tracks/${trackId}/relationships/albums") {
            parameters {
                append("countryCode", "US")
                append("locale", "en-US")
            }
        }

        val response = tidalGet(url, "getAlbumIdByTrackId", priority) ?: return null

        try {
            val body =
                response.body<TracksMultiRelationshipDataDocument<ResourceIdentifier, EmptyRelationships>>()

            return body.data.first().id
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logParseFailure("getAlbumIdByTrackId", url, response, e)
            return null
        }
    }

    override suspend fun getImageUrlByAlbumId(
        albumId: String,
        priority: HttpClientPriority
    ): List<IMetadataService.Image> {
        val url = getUrl("/albums/${albumId}/relationships/coverArt") {
            parameters {
                append("countryCode", "US")
                append("locale", "en-US")
                append("include", "coverArt")
            }
        }

        val response = tidalGet(url, "getImageUrlByAlbumId", priority) ?: return emptyList()

        try {
            val body =
                response.body<AlbumsMultiRelationshipDataDocument<ArtworksAttributes, ArtworksRelationships>>()

            return body.included?.flatMap { i ->
                i.attributes?.files?.map { f ->
                    IMetadataService.Image(
                        f.href,
                        f.meta.width,
                        f.meta.height
                    )
                } ?: emptyList()
            } ?: emptyList()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logParseFailure("getImageUrlByAlbumId", url, response, e)
            return listOf()
        }
    }

    override suspend fun getImageUrlsByAlbumIds(
        albumIds: List<String>,
        priority: HttpClientPriority
    ): Map<String, List<IMetadataService.Image>> {
        if (albumIds.isEmpty()) return emptyMap()

        val url = getUrl("/albums") {
            parameters {
                append("countryCode", "US")
                append("locale", "en-US")
                append("include", "coverArt")
                appendAll("filter[id]", albumIds)
            }
        }

        val response = tidalGet(url, "getImageUrlsByAlbumIds", priority) ?: return emptyMap()

        try {
            val body =
                response.body<AlbumsMultiRelationshipDataDocument<ArtworksAttributes, ArtworksRelationships>>()
            val coverMap = body.included?.associateBy { it.id } ?: emptyMap()

            return body.data.associate { album ->
                Pair(
                    album.id,
                    coverMap[album.relationships?.coverArt?.data?.firstOrNull()?.id]?.attributes?.files?.map { file ->
                        IMetadataService.Image(file.href, file.meta.width, file.meta.height)
                    })
            }.filterValueNotNull()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logParseFailure("getImageUrlsByAlbumIds", url, response, e)
            return albumIds.associateWith { emptyList() }
        }
    }

    override suspend fun getTrackById(
        trackId: String,
        priority: HttpClientPriority
    ): IMetadataService.Track? {
        val existing = getTrackFromJedis(trackId)
        if (existing != null) return existing

        val url = getUrl("/tracks/$trackId") {
            parameters {
                append("countryCode", "US")
                append("locale", "en-US")
                appendAll("include", listOf("albums", "artists"))
            }
        }

        val response = tidalGet(url, "getTrackById", priority) ?: return null

        try {
            val body =
                response.body<TracksSingleResourceDataDocument<JsonAttribute, EmptyRelationships>>()

            val imageUrls = body.data.singleImage { getImageUrlByAlbumId(it, priority) }

            val artists = body.included?.mapAttributes<ArtistsAttributes>() ?: emptyMap()

            val albums = body.included?.mapAttributes<AlbumsAttributes>() ?: emptyMap()

            return body.data.attributes?.let { track ->
                val albumId = body.data.relationships?.albums?.data?.firstOrNull()?.id
                IMetadataService.Track(
                    id = body.data.id,
                    title = track.title,
                    duration = track.duration,
                    createdAt = track.createdAt,
                    artists = body.data.artists(artists),
                    images = imageUrls,
                    albumId = albumId,
                    albumTitle = albumId?.let { albums[it]?.title },
                    isrc = track.isrc,
                    explicit = track.explicit
                )
            }?.also { writeToJedis(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logParseFailure("getTrackById", url, response, e)

            return null
        }
    }

    override suspend fun getTrackByIsrc(
        isrc: String,
        priority: HttpClientPriority
    ): IMetadataService.Track? {
        val url = getUrl("/tracks") {
            parameters {
                append("countryCode", "US")
                append("locale", "en-US")
                appendAll("include", listOf("albums", "artists"))
                append("filter[isrc]", isrc)
            }
        }

        val response = tidalGet(url, "getTrackByIsrc", priority) ?: return null

        try {
            val body =
                response.body<TracksMultiResourceDataDocument<JsonAttribute, EmptyRelationships>>()

            val trackObj = body.data.firstOrNull() ?: return null

            val albumIds =
                listOfNotNull(trackObj.relationships?.albums?.data?.firstOrNull()?.id)
            val imageUrls = getImageUrlsByAlbumIds(albumIds)

            val albums = body.included?.mapAttributes<AlbumsAttributes>() ?: emptyMap()
            val artists = body.included?.mapAttributes<ArtistsAttributes>() ?: emptyMap()

            return trackObj.attributes?.let { track ->
                val albumId = trackObj.relationships?.albums?.data?.firstOrNull()?.id
                IMetadataService.Track(
                    id = trackObj.id,
                    title = track.title,
                    duration = track.duration,
                    createdAt = track.createdAt,
                    artists = trackObj.artists(artists),
                    images = trackObj.images(imageUrls),
                    albumId = albumId,
                    albumTitle = albumId?.let { albums[it]?.title },
                    isrc = track.isrc,
                    explicit = track.explicit
                )
            }?.also { writeToJedis(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logParseFailure("getTrackByIsrc", url, response, e)

            return null
        }
    }

    override suspend fun getTracksByIds(
        trackIds: List<String>,
        priority: HttpClientPriority
    ): List<IMetadataService.Track> {
        val filteredTrackIds = trackIds.distinct().toMutableList()
        val existing = checkExistingTracksFromCache(filteredTrackIds)

        filteredTrackIds.removeAll(existing)

        if (filteredTrackIds.isEmpty()) return getTracksFromCache(existing)

        if (filteredTrackIds.size > 20) {
            return filteredTrackIds.chunked(20).flatMap { getTracksByIds(it, priority) }
        }

        val url = getUrl("/tracks") {
            parameters {
                append("countryCode", "US")
                append("locale", "en-US")
                appendAll("include", listOf("albums", "artists"))
                appendAll("filter[id]", filteredTrackIds)
            }
        }

        val response = tidalGet(url, "getTracksByIds", priority) ?: return getTracksFromCache(existing)

        try {
            val body =
                response.body<TracksMultiResourceDataDocument<JsonAttribute, EmptyRelationships>>()

            val albumIds =
                body.data.mapNotNull { it.relationships?.albums?.data?.firstOrNull()?.id }
            val imageUrls = getImageUrlsByAlbumIds(albumIds)

            val albums = body.included?.mapAttributes<AlbumsAttributes>() ?: emptyMap()
            val artists = body.included?.mapAttributes<ArtistsAttributes>() ?: emptyMap()

            return body.data.mapNotNull { trackObj ->
                trackObj.attributes?.let { track ->
                    val albumId = trackObj.relationships?.albums?.data?.firstOrNull()?.id
                    IMetadataService.Track(
                        id = trackObj.id,
                        title = track.title,
                        duration = track.duration,
                        createdAt = track.createdAt,
                        artists = trackObj.artists(artists),
                        images = trackObj.images(imageUrls),
                        albumId = albumId,
                        albumTitle = albumId?.let { albums[it]?.title },
                        isrc = track.isrc,
                        explicit = track.explicit
                    )
                }
            }.cacheTracks() + getTracksFromCache(existing)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logParseFailure("getTracksByIds", url, response, e)

            return emptyList()
        }
    }

    override suspend fun albumExistsById(
        albumId: String,
        priority: HttpClientPriority
    ): Boolean {
        val url = getUrl("/albums/${albumId}") {
            parameters {
                append("countryCode", "US")
                append("locale", "en-US")
            }
        }

        return tidalGet(url, "albumExistsById", priority) != null
    }

    override suspend fun getAlbumsByIds(
        albumIds: List<String>,
        priority: HttpClientPriority
    ): List<IMetadataService.Album> {
        val filteredAlbumIds = albumIds.distinct().toMutableList()
        val existing = checkExistingAlbumsFromCache(filteredAlbumIds)

        filteredAlbumIds.removeAll(existing)

        if (filteredAlbumIds.isEmpty()) return getAlbumsFromCache(existing)

        if (filteredAlbumIds.size > 20) {
            return filteredAlbumIds.chunked(20).flatMap { getAlbumsByIds(it, priority) }
        }

        val url = getUrl("/albums") {
            parameters {
                append("countryCode", "US")
                append("locale", "en-US")
                appendAll("include", listOf("artists", "coverArt"))
                appendAll("filter[id]", filteredAlbumIds)
            }
        }

        val response = tidalGet(url, "getAlbumsByIds", priority) ?: return getAlbumsFromCache(existing)

        try {
            val body =
                response.body<AlbumsMultiRelationshipDataDocument<JsonAttribute, EmptyRelationships>>()

            val images = body.included?.mapAttributes<ArtworksAttributes>() ?: emptyMap()
            val artists = body.included?.mapAttributes<ArtistsAttributes>() ?: emptyMap()

            return body.data.mapNotNull { albumObj ->
                albumObj.attributes?.let { album ->
                    IMetadataService.Album(
                        id = albumObj.id,
                        title = album.title,
                        duration = album.duration,
                        trackCount = album.numberOfItems,
                        discCount = album.numberOfVolumes,
                        releaseDate = album.releaseDate,
                        artists = albumObj.artists(artists),
                        images = albumObj.images(images),
                        barcode = album.barcodeId,
                        explicit = album.explicit,
                        albumType = album.type.name.lowercase(),
                    )
                }
            }.cacheAlbums() + getAlbumsFromCache(existing)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logParseFailure("getAlbumsByIds", url, response, e)

            return emptyList()
        }
    }

    override suspend fun getAlbumByBarcode(
        barcode: String,
        priority: HttpClientPriority
    ): IMetadataService.Album? {
        val url = getUrl("/albums") {
            parameters {
                append("countryCode", "US")
                append("locale", "en-US")
                appendAll("include", listOf("artists", "coverArt"))
                append("filter[barcodeId]", barcode)
            }
        }

        val response = tidalGet(url, "getAlbumByBarcode", priority) ?: return null

        try {
            val body =
                response.body<AlbumsMultiRelationshipDataDocument<JsonAttribute, EmptyRelationships>>()

            val images = body.included?.mapAttributes<ArtworksAttributes>() ?: emptyMap()
            val artists = body.included?.mapAttributes<ArtistsAttributes>() ?: emptyMap()

            return body.data.firstOrNull()?.let { albumObj ->
                albumObj.attributes?.let { album ->
                    IMetadataService.Album(
                        id = albumObj.id,
                        title = album.title,
                        duration = album.duration,
                        trackCount = album.numberOfItems,
                        discCount = album.numberOfVolumes,
                        releaseDate = album.releaseDate,
                        artists = albumObj.artists(artists),
                        images = albumObj.images(images),
                        barcode = album.barcodeId,
                        explicit = album.explicit,
                        albumType = album.type.name.lowercase(),
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logParseFailure("getAlbumByBarcode", url, response, e)

            return null
        }
    }

    override suspend fun getArtistsByIds(
        artistIds: List<String>,
        priority: HttpClientPriority
    ): List<IMetadataService.Artist> {
        val filteredArtistIds = artistIds.distinct().toMutableList()
        val existing = checkExistingAlbumsFromCache(filteredArtistIds)

        filteredArtistIds.removeAll(existing)

        if (filteredArtistIds.isEmpty()) return getArtistsFromCache(existing)

        if (filteredArtistIds.size > 20) {
            return filteredArtistIds.chunked(20).flatMap { getArtistsByIds(it, priority) }
        }

        val url = getUrl("/artists") {
            parameters {
                append("countryCode", "US")
                append("locale", "en-US")
                appendAll("include", listOf("profileArt"))
                appendAll("filter[id]", filteredArtistIds)
            }
        }

        val response = tidalGet(url, "getArtistsByIds", priority) ?: return getArtistsFromCache(existing)

        try {
            val body =
                response.body<ArtistsMultiRelationshipDataDocument<JsonAttribute, EmptyRelationships>>()

            val images = body.included?.mapAttributes<ArtworksAttributes>() ?: emptyMap()

            return body.data.mapNotNull { artistObj ->
                artistObj.attributes?.let { artist ->
                    IMetadataService.Artist(
                        id = artistObj.id,
                        name = artist.name,
                        popularity = artist.popularity.toFloat(),
                        images = artistObj.images(images)
                    )
                }
            }.cacheArtists() + getArtistsFromCache(existing)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logParseFailure("getArtistsByIds", url, response, e)

            return emptyList()
        }
    }

    override fun getArtistTracks(
        artistId: String,
        priority: HttpClientPriority
    ): Flow<IMetadataService.Track> = flow {
        var cursor: String? = null
        var depth = 1

        do {
            val url = getUrl("/artists/${artistId}/relationships/tracks") {
                parameters {
                    append("countryCode", "US")
                    append("collapseBy", "FINGERPRINT")
                    appendAll("include", listOf("tracks"))
                    cursor?.let { append("page[cursor]", it) }
                }
            }

            val response = tidalGet(url, "getArtistTracks", priority) ?: break

            try {
                val body =
                    response.body<ArtistsMultiRelationshipDataDocument<TracksAttributes, TracksRelationships>>()
                val tracks = body.included?.mapNotNull {
                    val track = it.attributes ?: return@mapNotNull null

                    IMetadataService.Track(
                        id = it.id,
                        title = track.title,
                        duration = track.duration,
                        createdAt = track.createdAt,
                        artists = emptyList(),
                        images = emptyList(),
                        albumId = it.relationships?.albums?.data?.firstOrNull()?.id,
                        isrc = track.isrc,
                        explicit = track.explicit
                    )
                } ?: emptyList()

                cursor = body.links.meta?.nextCursor

                emitAll(tracks.asFlow())

                if (cursor != null) {
                    logger.info("Fetching tracks for $artistId with cursor: $cursor")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logParseFailure("getArtistTracks", url, response, e)
                depth += 10
            } finally {
                if (depth > 1000) break
            }
        } while (cursor != null)
    }

    override fun getAlbumTracks(
        albumId: String,
        priority: HttpClientPriority
    ): Flow<IMetadataService.Track> = flow {
        var cursor: String? = null
        var depth = 1

        do {
            val url = getUrl("/albums/${albumId}/relationships/items") {
                parameters {
                    append("countryCode", "US")
                    append("locale", "en-US")
                    appendAll("include", listOf("items"))
                    cursor?.let { append("page[cursor]", it) }
                }
            }

            val response = tidalGet(url, "getAlbumTracks", priority) ?: break

            try {
                val body =
                    response.body<AlbumsItemsMultiRelationshipDataDocument<JsonAttribute, EmptyRelationships>>()
                val meta =
                    body.data?.associate { it.id to it.meta }?.filterValueNotNull() ?: emptyMap()
                val tracks = body.included?.mapAttributes<TracksAttributes>() ?: emptyMap()

                cursor = body.links.meta?.nextCursor

                emitAll(tracks.entries.map { (id, track) ->
                    IMetadataService.Track(
                        id = id,
                        title = track.title,
                        duration = track.duration,
                        createdAt = track.createdAt,
                        trackNumber = meta[id]?.trackNumber,
                        discNumber = meta[id]?.volumeNumber,
                        artists = emptyList(),
                        images = emptyList(),
                        albumId = albumId,
                        isrc = track.isrc,
                        explicit = track.explicit
                    )
                }.asFlow())

                if (cursor != null) {
                    logger.info("Fetching tracks for $albumId with cursor: $cursor")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logParseFailure("getAlbumTracks", url, response, e)
                depth += 10
            } finally {
                if (depth > 1000) break
            }
        } while (cursor != null)
    }

    private fun getTracksFromPlaylist(
        playlistId: String,
        user: User?,
        cursor: String? = null,
        priority: HttpClientPriority = HttpClientPriority.NORMAL
    ): Flow<IMetadataService.Track> = flow {
        val url = getUrl("/playlists/$playlistId/relationships/items") {
            parameters {
                append("countryCode", "US")
                append("locale", "en-US")
                appendAll("include", listOf("items"))
                if (cursor != null) append("page[cursor]", cursor)
            }
        }

        val response = tidalGet(url, "getTracksFromPlaylist", priority, user) ?: return@flow

        try {
            val body =
                response.body<PlaylistsItemsMultiRelationshipDataDocument<JsonAttribute, EmptyRelationships>>()
            val meta = body.data?.associate { it.id to it.meta }?.filterValueNotNull() ?: emptyMap()
            val tracks = body.included?.mapAttributes<TracksAttributes>() ?: emptyMap()
            val nextCursor = body.links.meta?.nextCursor

            emitAll(tracks.entries.map { (id, track) ->
                IMetadataService.Track(
                    id = id,
                    title = track.title,
                    duration = track.duration,
                    createdAt = track.createdAt,
                    addedAt = meta[id]?.addedAt,
                    artists = emptyList(),
                    images = emptyList(),
                    isrc = track.isrc,
                    explicit = track.explicit
                )
            }.asFlow())
            if (nextCursor != null) {
                logger.info("Fetching tracks for $playlistId with cursor: $nextCursor")
                emitAll(getTracksFromPlaylist(playlistId, user, nextCursor, priority = priority))
            }

            return@flow
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logParseFailure("getTracksFromPlaylist", url, response, e)

            return@flow
        }
    }

    override fun getPlaylistsByIds(
        playlistIds: List<String>,
        includeTracks: Boolean,
        user: User?,
        priority: HttpClientPriority
    ): Flow<IMetadataService.FlowPlaylist> = flow {
        val filteredPlaylistIds = playlistIds.distinct().toMutableList()
        val existing =
            if (!includeTracks) checkExistingPlaylistsFromCache(filteredPlaylistIds) else emptyList()

        filteredPlaylistIds.removeAll(existing)

        if (filteredPlaylistIds.size > 20) {
            for (chunk in filteredPlaylistIds.chunked(20)) {
                emitAll(getPlaylistsByIds(chunk, includeTracks, user, priority))
            }
            return@flow
        }

        emitAll(getPlaylistsFromCache(existing).toFlow())
        if (filteredPlaylistIds.isEmpty()) return@flow

        val url = getUrl("/playlists") {
            parameters {
                append("countryCode", "US")
                append("locale", "en-US")
                appendAll("include", mutableListOf("coverArt"))
                appendAll("filter[id]", filteredPlaylistIds)
            }
        }

        val response = tidalGet(url, "getPlaylistsByIds", priority, user) ?: return@flow

        try {
            val body =
                response.body<PlaylistsMultiRelationshipDataDocument<JsonAttribute, EmptyRelationships>>()

            val images = body.included?.mapAttributes<ArtworksAttributes>() ?: emptyMap()
            val tracks =
                if (includeTracks) body.data.map { it.id }
                    .associateWith { getTracksFromPlaylist(it, user, priority = priority) } else emptyMap()

            return@flow emitAll(body.data.mapNotNull { playlistObj ->
                playlistObj.attributes?.let { playlist ->
                    IMetadataService.FlowPlaylist(
                        id = playlistObj.id,
                        name = playlist.name,
                        description = playlist.description ?: "",
                        trackCount = playlist.numberOfItems ?: 0,
                        tracks = tracks[playlistObj.id] ?: emptyFlow(),
                        images = playlistObj.images(images)
                    )
                }
            }.asFlow().let {
                if (!includeTracks) it.cachePlaylists() else it
            })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logParseFailure("getPlaylistsByIds", url, response, e)

            return@flow
        }
    }
}
