package dev.dertyp.services.import

import dev.dertyp.ApiClient
import dev.dertyp.core.HttpClientPriority
import dev.dertyp.plugins.IImporter
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.URLBuilder
import io.ktor.http.isSuccess
import io.ktor.util.logging.KtorSimpleLogger
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * The importer's own Tidal session: the token and country of the account tiddl/tdn download with.
 * Tidal licenses per country, so streamability has to be asked with this country, not the `US` the
 * metadata service uses.
 */
data class TidalAccountSession(val token: String, val countryCode: String?)

/** Catalog lookups in the country of the Tidal account [this] importer downloads with, if it is one. */
suspend fun IImporter.tidalAccountCatalog(log: suspend (String) -> Unit): TidalAccountCatalog? = when (this) {
    is TidalBaseImporter -> accountCatalog(log)
    is TidalProxyImporter -> backend().tidalAccountCatalog(log)
    else -> null
}

/** A Tidal track as the account's country sees it (v1 API shape). */
@Serializable
data class TidalCatalogTrack(
    val id: Long,
    val title: String,
    val duration: Int = 0,
    val allowStreaming: Boolean = false,
    val streamReady: Boolean = false,
    val trackNumber: Int? = null,
    val volumeNumber: Int? = null,
    val isrc: String? = null,
    val explicit: Boolean = false,
    val artists: List<Artist> = emptyList(),
    val album: Album? = null,
) {
    @Serializable
    data class Artist(val name: String)

    @Serializable
    data class Album(val id: Long, val title: String? = null)

    val streamable: Boolean get() = allowStreaming && streamReady
    val artistNames: List<String> get() = artists.map { it.name }
}

/** Tidal catalog lookups in the country of the importer's account. */
interface TidalAccountCatalog {
    val countryCode: String

    /** Streamability per track id; ids Tidal did not answer for are left out (unknown). */
    suspend fun streamability(trackIds: List<String>): Map<String, Boolean>

    /** The tracks of an album with their positions, or null if the lookup failed. */
    suspend fun albumTracks(albumId: String): List<TidalCatalogTrack>?

    /** All Tidal tracks carrying this ISRC, or null if the lookup failed. */
    suspend fun tracksByIsrc(isrc: String): List<TidalCatalogTrack>?

    /** Track search, or null if the lookup failed. */
    suspend fun searchTracks(query: String): List<TidalCatalogTrack>?
}

/**
 * [TidalAccountCatalog] on Tidal's APIs with the account's own token: streamability in batches of
 * 20 ids through openapi v2 (`availability` contains `STREAM` only where the track is licensed),
 * positions, ISRC lookups and search through v1 (`allowStreaming`/`streamReady`). All requests
 * go through the shared HTTP queue.
 */
class TidalApiCatalog(
    private val token: String,
    override val countryCode: String,
) : TidalAccountCatalog {
    companion object {
        private const val V1 = "https://api.tidal.com/v1"
        private const val V2 = "https://openapi.tidal.com/v2"
        private const val ID_BATCH = 20
        private const val PAGE = 100
        private const val MAX_PAGES = 10

        private val logger = KtorSimpleLogger("TidalApiCatalog")
        private val json = Json {
            ignoreUnknownKeys = true
            coerceInputValues = true
        }

        /** The country of the account behind [token], from the session endpoint. */
        suspend fun sessionCountry(token: String): String? =
            get<SessionInfo>(token, "$V1/sessions", emptyList())?.countryCode?.takeIf { it.isNotBlank() }

        private suspend inline fun <reified T> get(
            token: String,
            base: String,
            params: List<Pair<String, String>>,
            accept: String? = null,
        ): T? {
            val url = URLBuilder(base).apply { params.forEach { (k, v) -> parameters.append(k, v) } }.buildString()
            return try {
                val response = ApiClient.queueInstance.enqueue(url, HttpClientPriority.HIGH) {
                    header(HttpHeaders.Authorization, "Bearer $token")
                    accept?.let { header(HttpHeaders.Accept, it) }
                }
                if (!response.status.isSuccess()) {
                    logger.warn("Tidal request failed with ${response.status}: $url")
                    null
                } else json.decodeFromString<T>(response.bodyAsText())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn("Tidal request failed: $url (${e.message})")
                null
            }
        }
    }

    @Serializable
    private data class SessionInfo(val countryCode: String? = null)

    @Serializable
    private data class Page<T>(val items: List<T> = emptyList(), val totalNumberOfItems: Int = 0)

    @Serializable
    private data class AlbumItem(val item: TidalCatalogTrack? = null, val type: String? = null)

    @Serializable
    private data class V2Tracks(val data: List<V2Track> = emptyList())

    @Serializable
    private data class V2Track(val id: String, val attributes: V2Attributes? = null)

    @Serializable
    private data class V2Attributes(val availability: List<String>? = null)

    override suspend fun streamability(trackIds: List<String>): Map<String, Boolean> =
        trackIds.distinct().chunked(ID_BATCH).flatMap { chunk ->
            val params = listOf("countryCode" to countryCode) + chunk.map { "filter[id]" to it }
            val body = get<V2Tracks>(token, "$V2/tracks", params, "application/vnd.api+json")
                ?: return@flatMap emptyList()
            body.data.map { it.id to (it.attributes?.availability?.contains("STREAM") == true) }
        }.toMap()

    override suspend fun albumTracks(albumId: String): List<TidalCatalogTrack>? {
        val tracks = mutableListOf<TidalCatalogTrack>()
        var offset = 0
        repeat(MAX_PAGES) {
            val page = get<Page<AlbumItem>>(
                token,
                "$V1/albums/$albumId/items",
                listOf("countryCode" to countryCode, "limit" to "$PAGE", "offset" to "$offset")
            ) ?: return if (tracks.isEmpty()) null else tracks
            tracks += page.items.filter { it.type == null || it.type == "track" }.mapNotNull { it.item }
            offset += PAGE
            if (offset >= page.totalNumberOfItems || page.items.isEmpty()) return tracks
        }
        return tracks
    }

    override suspend fun tracksByIsrc(isrc: String): List<TidalCatalogTrack>? =
        get<Page<TidalCatalogTrack>>(token, "$V1/tracks", listOf("isrc" to isrc, "countryCode" to countryCode))
            ?.items

    override suspend fun searchTracks(query: String): List<TidalCatalogTrack>? =
        get<Page<TidalCatalogTrack>>(
            token,
            "$V1/search/tracks",
            listOf("query" to query, "limit" to "20", "countryCode" to countryCode)
        )?.items
}
