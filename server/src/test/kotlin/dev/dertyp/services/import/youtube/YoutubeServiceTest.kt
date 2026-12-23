package dev.dertyp.services.import.youtube

import dev.dertyp.audio.AudioConfig
import dev.dertyp.Indexer
import dev.dertyp.core.process.findInPath
import dev.dertyp.data.User
import dev.dertyp.plugins.IPluginIndexer
import dev.dertyp.plugins.IServerStorageService
import dev.dertyp.services.LrcLibService
import dev.dertyp.services.SongService
import dev.dertyp.services.StorageService
import dev.dertyp.services.UserPlaylistService
import dev.dertyp.services.import.*
import dev.dertyp.services.metadata.IMetadataService
import dev.dertyp.services.metadata.MusicBrainzService
import dev.dertyp.services.youtube.YoutubeApiService
import dev.dertyp.services.youtube.YoutubeService
import io.ktor.server.application.ApplicationEnvironment
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.koin.test.KoinTest
import java.util.UUID

class YoutubeServiceTest : KoinTest {

    private lateinit var service: YoutubeService
    private val indexer = mockk<Indexer>(relaxed = true)
    private val storageService = mockk<StorageService>(relaxed = true)
    private val youtubeApiService = mockk<YoutubeApiService>(relaxed = true)
    private val lrcLibService = mockk<LrcLibService>(relaxed = true)
    private val musicBrainzService = mockk<MusicBrainzService>(relaxed = true)

    private val songService = mockk<SongService>(relaxed = true)
    private val userPlaylistService = mockk<UserPlaylistService>(relaxed = true)
    private val importService = mockk<ImportService>(relaxed = true)

    @BeforeEach
    fun setup() {
        val environment = mockk<ApplicationEnvironment>(relaxed = true)
        startKoin {
            modules(module {
                single { environment }
                single { AudioConfig() }
                single { songService }
                single { userPlaylistService }
                single { importService }
            })
        }

        mockkStatic("dev.dertyp.core.process.CommandKt")
        every { findInPath("yt-dlp") } returns "/usr/bin/yt-dlp"

        service = YoutubeService(
            indexer,
            storageService,
            youtubeApiService,
            lrcLibService,
            musicBrainzService
        )
    }

    @AfterEach
    fun tearDown() {
        stopKoin()
        unmockkAll()
    }

    @Test
    fun `parseUrl should handle various youtube links`() = runBlocking {
        assertEquals("abc" to Type.SONG, service.parseUrl("https://www.youtube.com/watch?v=abc"))
        assertEquals("abc" to Type.SONG, service.parseUrl("https://youtu.be/abc"))
        assertEquals("abc" to Type.SONG, service.parseUrl("https://music.youtube.com/watch?v=abc"))
        assertEquals("abc" to Type.SONG, service.parseUrl("https://m.youtube.com/watch?v=abc"))
        assertEquals("abc" to Type.SONG, service.parseUrl("https://www.youtube.com/shorts/abc"))
        assertEquals("abc" to Type.SONG, service.parseUrl("https://www.youtube.com/watch?v=abc&list=list123"))
        assertEquals("list123" to Type.PLAYLIST, service.parseUrl("https://www.youtube.com/playlist?list=list123"))
        assertEquals("@channel" to Type.ARTIST, service.parseUrl("https://www.youtube.com/@channel"))
        assertEquals("channel/UC123" to Type.ARTIST, service.parseUrl("https://www.youtube.com/channel/UC123"))
        assertEquals("user/username" to Type.ARTIST, service.parseUrl("https://www.youtube.com/user/username"))
    }

    @Test
    fun `enabled should depend on yt-dlp presence`() {
        every { findInPath("yt-dlp") } returns "/usr/bin/yt-dlp"
        assertTrue(service.enabled)

        every { findInPath("yt-dlp") } returns null
        val serviceNoYtdlp = YoutubeService(
            indexer,
            storageService,
            youtubeApiService,
            lrcLibService,
            musicBrainzService
        )
        assertFalse(serviceNoYtdlp.enabled)
    }

    @Test
    fun `playlist import queues the tracks with their playlist slots`(): Unit = runBlocking {
        val user = User(UUID.randomUUID(), "test")
        val playlistId = UUID.randomUUID()
        val group = IdsGroup(
            "list",
            flowOf(5L to "abc", 6L to "def", 7L to "abc"),
            IMetadataService.FlowPlaylist(id = "list", name = "List", description = "", images = emptyList())
        )
        val importer = PlaylistYoutubeService(
            group, indexer, storageService, youtubeApiService, lrcLibService, musicBrainzService
        )
        coEvery { userPlaylistService.getOrAddPlaylist(user.id, "list", any()) } returns playlistId

        importer.importIds(listOf("list"), Type.PLAYLIST, user) {}

        val urls = listOf("abc", "def", "abc").map { "https://www.youtube.com/watch?v=$it" }
        coVerify(exactly = 1) {
            importService.addToQueue(
                match { it is UrlImportQueueEntry && it.urls == urls && it.byUser == user.id },
                ImportCompletion.AddToPlaylist(
                    playlistId,
                    urls.zip(5L..7L) { url, addedAt -> ImportCompletion.AddToPlaylist.Slot(url, addedAt) }
                )
            )
        }
    }

    private class PlaylistYoutubeService(
        private val group: IdsGroup,
        indexer: IPluginIndexer,
        storageService: IServerStorageService,
        youtubeApiService: YoutubeApiService,
        lrcLibService: LrcLibService,
        musicBrainzService: MusicBrainzService,
    ) : YoutubeService(indexer, storageService, youtubeApiService, lrcLibService, musicBrainzService) {
        override suspend fun getWrapper(type: Type, ids: List<String>, user: User) = IdsWrapper(type, flowOf(group))
    }
}
