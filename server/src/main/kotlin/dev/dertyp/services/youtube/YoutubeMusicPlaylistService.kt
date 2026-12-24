package dev.dertyp.services.youtube

import dev.dertyp.ApiClient
import dev.dertyp.core.HttpClientPriority
import dev.dertyp.serializers.AppJson
import dev.dertyp.services.Service
import io.ktor.client.request.parameter
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.Url
import io.ktor.http.content.TextContent
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@Serializable
enum class YoutubeMusicVideoType(val wireName: String?) {
    SONG("MUSIC_VIDEO_TYPE_ATV"),
    MUSIC_VIDEO("MUSIC_VIDEO_TYPE_OMV"),
    USER_VIDEO("MUSIC_VIDEO_TYPE_UGC"),
    OTHER(null),
}

@Serializable
data class YoutubeMusicTrack(
    val videoId: String,
    val title: String,
    val artists: List<String>,
    val durationMs: Long? = null,
    val coverUrl: String? = null,
    val videoType: YoutubeMusicVideoType = YoutubeMusicVideoType.OTHER,
)

data class YoutubeMusicPlaylist(
    val id: String,
    val title: String,
    val description: String?,
    val coverUrl: String?,
    val tracks: List<YoutubeMusicTrack>,
)

sealed interface YoutubeMusicPlaylistResult {
    data class Found(val playlist: YoutubeMusicPlaylist) : YoutubeMusicPlaylistResult
    data object NotFound : YoutubeMusicPlaylistResult
    data class Unavailable(val reason: String) : YoutubeMusicPlaylistResult
}

class YoutubeMusicPlaylistService : Service() {
    fun playlistId(link: String): String? {
        val trimmed = link.trim()
        val url = try {
            Url(if ("://" in trimmed) trimmed else "https://$trimmed")
        } catch (_: Exception) {
            return null
        }
        val host = url.host.lowercase()
        if (host != "youtu.be" && host != "youtube.com" && !host.endsWith(".youtube.com")) return null
        return url.parameters["list"]?.takeIf { PLAYLIST_ID.matches(it) }
    }

    /** The first whitespace-separated token of [text] that is a playlist link, as it was written. */
    fun playlistLink(text: String): String? =
        text.split(WHITESPACE).firstOrNull { it.isNotEmpty() && "." in it && playlistId(it) != null }

    suspend fun fetch(
        playlistId: String,
        priority: HttpClientPriority = HttpClientPriority.NORMAL,
    ): YoutubeMusicPlaylistResult = try {
        load(playlistId, priority)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logger.warn("Reading YouTube Music playlist $playlistId failed: ${e.message}")
        YoutubeMusicPlaylistResult.Unavailable(e.message ?: e::class.simpleName.orEmpty())
    }

    private suspend fun load(playlistId: String, priority: HttpClientPriority): YoutubeMusicPlaylistResult {
        val root = browse(priority) { put("browseId", "VL$playlistId") }
        val contents = root["contents"]
        if (contents == null) {
            if ("responseContext" !in root) throw UnusableAnswerException("The answer is not a playlist page")
            return YoutubeMusicPlaylistResult.NotFound
        }

        val columns = contents.at("twoColumnBrowseResultsRenderer")
        val header = columns.at("tabs", 0, "tabRenderer", "content", "sectionListRenderer", "contents")
            .items().firstNotNullOfOrNull { it.at("musicResponsiveHeaderRenderer") }
            ?: throw UnusableAnswerException("The playlist page has no header")
        val title = header.at("title", "runs").text()
            ?: throw UnusableAnswerException("The playlist page has no title")

        var items = columns.at("secondaryContents", "sectionListRenderer", "contents")
            .items().firstNotNullOfOrNull { it.at("musicPlaylistShelfRenderer", "contents") }.items()
        val tracks = items.mapNotNullTo(mutableListOf(), ::parseTrack)
        val seenTokens = mutableSetOf<String>()
        while (true) {
            val token = items.firstNotNullOfOrNull(::continuationToken) ?: break
            if (!seenTokens.add(token)) {
                logger.warn("YouTube Music repeated a continuation token of playlist $playlistId, stopping at ${tracks.size} tracks")
                break
            }
            val actions = browse(priority) { put("continuation", token) }["onResponseReceivedActions"] as? JsonArray
                ?: throw UnusableAnswerException("A further playlist page has no tracks")
            items = actions.flatMap { it.at("appendContinuationItemsAction", "continuationItems").items() }
            items.mapNotNullTo(tracks, ::parseTrack)
        }

        return YoutubeMusicPlaylistResult.Found(
            YoutubeMusicPlaylist(
                id = playlistId,
                title = title,
                description = header.at("description", "musicDescriptionShelfRenderer", "description", "runs").text(),
                coverUrl = largestThumbnail(header),
                tracks = tracks,
            )
        )
    }

    private suspend fun browse(priority: HttpClientPriority, target: JsonObjectBuilder.() -> Unit): JsonObject {
        val body = buildJsonObject {
            put("context", InnerTube.context(InnerTube.WEB_CLIENT, InnerTube.WEB_VERSION))
            target()
        }
        val response = ApiClient.queueInstance.enqueueRequest("${InnerTube.API}/browse", priority, HttpMethod.Post) {
            parameter("key", InnerTube.API_KEY)
            setBody(TextContent(body.toString(), ContentType.Application.Json))
        }
        if (!response.status.isSuccess()) throw UnusableAnswerException("HTTP ${response.status.value}")
        val root = AppJson.parseToJsonElement(response.bodyAsText()) as? JsonObject
            ?: throw UnusableAnswerException("The answer is not a JSON object")
        if ("error" in root) throw UnusableAnswerException("The answer is an error")
        return root
    }

    private fun parseTrack(item: JsonElement): YoutubeMusicTrack? {
        val renderer = item.at("musicResponsiveListItemRenderer") ?: return null
        val titleRuns = InnerTube.flexColumnRuns(renderer, 0)
        val endpoint = renderer.at(
            "overlay", "musicItemThumbnailOverlayRenderer", "content", "musicPlayButtonRenderer",
            "playNavigationEndpoint", "watchEndpoint"
        ) ?: titleRuns.firstOrNull().at("navigationEndpoint", "watchEndpoint")
        val wireType = endpoint.at("watchEndpointMusicSupportedConfigs", "watchEndpointMusicConfig", "musicVideoType").stringValue()
        if (wireType == PODCAST_EPISODE) return null
        val title = JsonArray(titleRuns).text() ?: return null
        val videoId = renderer.at("playlistItemData", "videoId").stringValue()
            ?: endpoint.at("videoId").stringValue()
        if (videoId == null) {
            logger.debug("Skipping '$title', it has no video id")
            return null
        }
        return YoutubeMusicTrack(
            videoId = videoId,
            title = title,
            artists = artists(InnerTube.flexColumnRuns(renderer, 1)),
            durationMs = renderer.at("fixedColumns", 0, "musicResponsiveListItemFixedColumnRenderer", "text", "runs", 0, "text")
                .stringValue()?.let(InnerTube::parseClock)?.let { it * 1000L },
            coverUrl = largestThumbnail(renderer),
            videoType = YoutubeMusicVideoType.entries.firstOrNull { it.wireName != null && it.wireName == wireType }
                ?: YoutubeMusicVideoType.OTHER,
        )
    }

    private fun artists(runs: List<JsonElement>): List<String> =
        runs.filter { InnerTube.pageType(it) == InnerTube.ARTIST_PAGE }
            .mapNotNull { it.at("text").stringValue()?.trim()?.ifEmpty { null } }
            .ifEmpty { listOfNotNull(JsonArray(runs).text()) }

    private fun continuationToken(item: JsonElement): String? =
        item.at("continuationItemRenderer", "continuationEndpoint", "continuationCommand", "token").stringValue()

    private fun largestThumbnail(renderer: JsonElement?): String? =
        renderer.at("thumbnail", "musicThumbnailRenderer", "thumbnail", "thumbnails").items()
            .maxByOrNull { it.at("width").longValue() ?: 0 }
            .at("url").stringValue()

    private fun JsonElement?.items(): List<JsonElement> = (this as? JsonArray).orEmpty()

    private fun JsonElement?.text(): String? =
        items().joinToString("") { it.at("text").stringValue().orEmpty() }.trim().ifEmpty { null }

    private class UnusableAnswerException(message: String) : Exception(message)

    private companion object {
        const val PODCAST_EPISODE = "MUSIC_VIDEO_TYPE_PODCAST_EPISODE"
        val PLAYLIST_ID = Regex("[A-Za-z0-9_-]+")
        private val WHITESPACE = Regex("\\s+")
    }
}
