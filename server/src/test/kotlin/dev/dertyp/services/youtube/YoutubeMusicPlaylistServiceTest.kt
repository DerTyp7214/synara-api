package dev.dertyp.services.youtube

import dev.dertyp.ApiClient
import dev.dertyp.core.HttpClientQueueService
import dev.dertyp.serializers.AppJson
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.time.Duration

class YoutubeMusicPlaylistServiceTest {
    private val service = YoutubeMusicPlaylistService()
    private val queue = HttpClientQueueService()
    private val requests = mutableListOf<HttpRequestData>()
    private var answers: (JsonObject) -> Pair<HttpStatusCode, String> = { HttpStatusCode.OK to "{}" }

    @BeforeEach
    fun setUp() {
        val engine = MockEngine { request ->
            requests += request
            val (status, body) = answers(request.json())
            respond(body, status, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
        }
        mockkObject(ApiClient)
        every { ApiClient.instance } returns HttpClient(engine)
        every { ApiClient.queueInstance } returns queue
        queue.setMinInterval("music.youtube.com", Duration.ZERO)
    }

    @AfterEach
    fun tearDown() {
        runBlocking { queue.stopService() }
        unmockkObject(ApiClient)
    }

    private fun HttpRequestData.json(): JsonObject =
        AppJson.parseToJsonElement((body as TextContent).text) as JsonObject

    private fun artistRun(name: String, page: String = "MUSIC_PAGE_TYPE_ARTIST") =
        """{"text":"$name","navigationEndpoint":{"browseEndpoint":{"browseEndpointContextSupportedConfigs":{"browseEndpointContextMusicConfig":{"pageType":"$page"}}}}}"""

    private fun row(
        videoId: String?,
        title: String,
        artists: String = artistRun("Mira Vale"),
        duration: String = "3:35",
        type: String = "MUSIC_VIDEO_TYPE_ATV",
    ) = """{"musicResponsiveListItemRenderer":{
        "thumbnail":{"musicThumbnailRenderer":{"thumbnail":{"thumbnails":[
          {"url":"https://img.example/$title/60","width":60,"height":60},{"url":"https://img.example/$title/120","width":120,"height":120}]}}},
        "overlay":{"musicItemThumbnailOverlayRenderer":{"content":{"musicPlayButtonRenderer":{"playNavigationEndpoint":{"watchEndpoint":{
          "watchEndpointMusicSupportedConfigs":{"watchEndpointMusicConfig":{"musicVideoType":"$type"}}}}}}}},
        "flexColumns":[
          {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"$title"}]}}},
          {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[$artists]}}}],
        "fixedColumns":[{"musicResponsiveListItemFixedColumnRenderer":{"text":{"runs":[{"text":"$duration"}]}}}]
        ${videoId?.let { ""","playlistItemData":{"videoId":"$it"}""" }.orEmpty()}}}"""

    private fun next(token: String) =
        """{"continuationItemRenderer":{"continuationEndpoint":{"continuationCommand":{"token":"$token"}}}}"""

    private fun page(vararg items: String, header: String = HEADER) = """{"responseContext":{},"contents":{"twoColumnBrowseResultsRenderer":{
        "tabs":[{"tabRenderer":{"content":{"sectionListRenderer":{"contents":[$header]}}}}],
        "secondaryContents":{"sectionListRenderer":{"contents":[{"musicPlaylistShelfRenderer":{"contents":[${items.joinToString()}]}}]}}}}}"""

    private fun continuation(vararg items: String) =
        """{"responseContext":{},"onResponseReceivedActions":[{"appendContinuationItemsAction":{"continuationItems":[${items.joinToString()}]}}]}"""

    private fun fetch(id: String = "PLtest") = runBlocking { service.fetch(id) }

    private fun found(): YoutubeMusicPlaylist =
        assertInstanceOf(YoutubeMusicPlaylistResult.Found::class.java, fetch()).playlist

    @Test
    fun `reads all pages in order and keeps duplicates`() {
        answers = { body ->
            HttpStatusCode.OK to when {
                "browseId" in body -> page(row("a", "One"), row("b", "Two"), next("page-2"))
                else -> continuation(row("a", "One"), row("c", "Three", duration = "1:02:03"))
            }
        }

        val playlist = found()

        assertEquals("PLtest", playlist.id)
        assertEquals("Evening Mix", playlist.title)
        assertEquals("Quiet songs", playlist.description)
        assertEquals("https://img.example/576", playlist.coverUrl)
        assertEquals(listOf("a", "b", "a", "c"), playlist.tracks.map { it.videoId })
        assertEquals(
            YoutubeMusicTrack(
                videoId = "a",
                title = "One",
                artists = listOf("Mira Vale"),
                durationMs = 215_000,
                coverUrl = "https://img.example/One/120",
                videoType = YoutubeMusicVideoType.SONG,
            ),
            playlist.tracks.first(),
        )
        assertEquals(3_723_000L, playlist.tracks.last().durationMs)
        assertEquals(2, requests.size)
        assertEquals(true, requests.all { it.method == HttpMethod.Post && it.url.host == "music.youtube.com" })
        assertEquals("VLPLtest", requests[0].json()["browseId"].stringValue())
        assertEquals("page-2", requests[1].json()["continuation"].stringValue())
    }

    @Test
    fun `skips podcast episodes and rows without a video id`() {
        answers = {
            HttpStatusCode.OK to page(
                row("p", "Episode", type = "MUSIC_VIDEO_TYPE_PODCAST_EPISODE"),
                row(null, "Gone"),
                row("a", "One"),
            )
        }

        assertEquals(listOf("a"), found().tracks.map { it.videoId })
    }

    @Test
    fun `reads linked artists, a channel name and an artist without a link`() {
        answers = {
            HttpStatusCode.OK to page(
                row("a", "One", artists = """${artistRun("Mira Vale")},{"text":" & "},${artistRun("Tobin Ash")}"""),
                row("b", "Two", artists = artistRun("Fan Uploads", "MUSIC_PAGE_TYPE_USER_CHANNEL"), type = "MUSIC_VIDEO_TYPE_UGC"),
                row("c", "Three", artists = """{"text":"Nulook"}""", type = "MUSIC_VIDEO_TYPE_OMV"),
            )
        }

        val tracks = found().tracks

        assertEquals(listOf(listOf("Mira Vale", "Tobin Ash"), listOf("Fan Uploads"), listOf("Nulook")), tracks.map { it.artists })
        assertEquals(
            listOf(YoutubeMusicVideoType.SONG, YoutubeMusicVideoType.USER_VIDEO, YoutubeMusicVideoType.MUSIC_VIDEO),
            tracks.map { it.videoType },
        )
    }

    @Test
    fun `stops at a repeated continuation token`() {
        answers = { body ->
            HttpStatusCode.OK to when {
                "browseId" in body -> page(row("a", "One"), next("again"))
                else -> continuation(row("b", "Two"), next("again"))
            }
        }

        assertEquals(listOf("a", "b"), found().tracks.map { it.videoId })
        assertEquals(2, requests.size)
    }

    @Test
    fun `an answer without contents is not found`() {
        answers = { HttpStatusCode.OK to """{"responseContext":{},"microformat":{"microformatDataRenderer":{"noindex":true}}}""" }

        assertEquals(YoutubeMusicPlaylistResult.NotFound, fetch())
    }

    @Test
    fun `unusable answers are unavailable`() {
        val unusable = listOf(
            HttpStatusCode.InternalServerError to "",
            HttpStatusCode.OK to "<html></html>",
            HttpStatusCode.OK to "{}",
            HttpStatusCode.OK to """{"responseContext":{},"error":{"code":400}}""",
            HttpStatusCode.OK to page(row("a", "One"), header = "{}"),
        )

        unusable.forEach { answer ->
            answers = { answer }
            assertInstanceOf(YoutubeMusicPlaylistResult.Unavailable::class.java, fetch(), answer.second)
        }
    }

    @Test
    fun `a failing further page does not return half a playlist`() {
        answers = { body ->
            if ("browseId" in body) HttpStatusCode.OK to page(row("a", "One"), next("page-2"))
            else HttpStatusCode.ServiceUnavailable to ""
        }

        assertInstanceOf(YoutubeMusicPlaylistResult.Unavailable::class.java, fetch())
    }

    @Test
    fun `an empty playlist is found without tracks`() {
        answers = { HttpStatusCode.OK to page() }

        assertEquals(emptyList<YoutubeMusicTrack>(), found().tracks)
    }

    @Test
    fun `takes the playlist id from every link with a list parameter`() {
        listOf(
            "https://music.youtube.com/playlist?list=PL_a-1",
            "https://www.youtube.com/playlist?list=PL_a-1&si=x",
            "https://music.youtube.com/watch?v=abc&list=PL_a-1",
            "https://youtube.com/watch?list=PL_a-1&v=abc",
            "https://youtu.be/abc?list=PL_a-1",
            "  music.youtube.com/playlist?list=PL_a-1 ",
        ).forEach { assertEquals("PL_a-1", service.playlistId(it), it) }
    }

    @Test
    fun `rejects links without a playlist or from other hosts`() {
        listOf(
            "https://music.youtube.com/watch?v=abc",
            "https://music.youtube.com/playlist?list=",
            "https://music.youtube.com/playlist?list=a%20b",
            "https://example.com/playlist?list=PL1",
            "https://notyoutube.com/playlist?list=PL1",
            "some text",
            "",
        ).forEach { assertNull(service.playlistId(it), it) }
    }

    private companion object {
        const val HEADER = """{"musicResponsiveHeaderRenderer":{"title":{"runs":[{"text":"Evening Mix"}]},
            "description":{"musicDescriptionShelfRenderer":{"description":{"runs":[{"text":"Quiet "},{"text":"songs"}]}}},
            "thumbnail":{"musicThumbnailRenderer":{"thumbnail":{"thumbnails":[
              {"url":"https://img.example/192","width":192,"height":192},{"url":"https://img.example/576","width":576,"height":576}]}}}}}"""
    }
}
