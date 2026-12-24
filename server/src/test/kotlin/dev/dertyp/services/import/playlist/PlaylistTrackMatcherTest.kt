package dev.dertyp.services.import.playlist

import dev.dertyp.data.ArtistCredit
import dev.dertyp.data.PaginatedResponse
import dev.dertyp.data.TitleTag
import dev.dertyp.data.TitleTagKind
import dev.dertyp.data.UserSong
import dev.dertyp.plugins.IImporter
import dev.dertyp.plugins.PluginManager
import dev.dertyp.serializers.AppJson
import dev.dertyp.services.SongService
import dev.dertyp.services.import.Gamdl
import dev.dertyp.services.import.ImportBackend
import dev.dertyp.services.import.ImporterProxy
import dev.dertyp.services.import.Tiddl
import dev.dertyp.services.metadata.IMetadataService
import dev.dertyp.services.metadata.IMetadataService.MetadataType
import dev.dertyp.services.metadata.MetadataService
import dev.dertyp.services.metadata.MetadataUnavailableException
import dev.dertyp.services.youtube.YoutubeMusicTrack
import dev.dertyp.services.youtube.YoutubeMusicVideoType
import io.ktor.server.application.ApplicationEnvironment
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

class PlaylistTrackMatcherTest {
    private val userId = UUID.randomUUID()
    private val songs = mockk<SongService>()
    private val plugins = mockk<PluginManager>()
    private val proxy = mockk<ImporterProxy>()
    private val environment = mockk<ApplicationEnvironment>()
    private val tidal = mockk<MetadataService>()
    private val apple = mockk<MetadataService>()
    private val matcher = PlaylistTrackMatcher(songs, plugins, proxy, environment)

    private val tiddl = importer("tiddl", MetadataType.tidal)
    private val gamdl = importer("gamdl", MetadataType.appleMusic)
    private val youtube = importer("youtube", null)

    @BeforeEach
    fun setUp() {
        mockkObject(MetadataService.Companion)
        every { MetadataService.getMetadataService(MetadataType.tidal, environment) } returns tidal
        every { MetadataService.getMetadataService(MetadataType.appleMusic, environment) } returns apple
        every { proxy.defaultService } returns ImportBackend.Tiddl
        every { plugins.getAllImporters() } returns listOf(gamdl, tiddl, importer("tidal", MetadataType.tidal), youtube)
        coEvery { songs.byOriginalUrls(any(), userId) } answers {
            firstArg<Collection<String>>().associateWith { null }
        }
        library()
        coEvery { tidal.searchSongs(any(), any(), any()) } returns emptyList()
        coEvery { apple.searchSongs(any(), any(), any()) } returns emptyList()
    }

    @AfterEach
    fun tearDown() {
        unmockkObject(MetadataService.Companion)
    }

    private fun importer(id: String, type: MetadataType?, enabled: Boolean = true, signedIn: Boolean = true): IImporter {
        val importer = mockk<IImporter>()
        every { importer.id } returns id
        every { importer.metadataType } returns type
        every { importer.enabled } returns enabled
        every { importer.tokenFileExists() } returns signedIn
        return importer
    }

    private fun library(vararg found: UserSong) {
        coEvery { songs.rankedSearch(any(), any(), any(), any(), userId, any()) } returns
            PaginatedResponse(data = found.toList(), total = found.size, page = 0, pageSize = 25)
    }

    private fun track(
        title: String = "Paper Lanterns",
        artists: List<String> = listOf("Mira Vale"),
        seconds: Int? = 215,
        type: YoutubeMusicVideoType = YoutubeMusicVideoType.SONG,
    ) = YoutubeMusicTrack("vid", title, artists, seconds?.let { it * 1000L }, videoType = type)

    private fun song(
        title: String = "Paper Lanterns",
        artist: String = "Mira Vale",
        seconds: Int = 215,
        tags: List<TitleTag> = emptyList(),
    ) = UserSong(
        id = UUID.randomUUID(),
        title = title,
        artists = listOf(ArtistCredit(id = UUID.randomUUID(), name = artist, isGroup = false)),
        album = null,
        duration = seconds * 1000L,
        explicit = false,
        path = "",
        tags = tags,
    )

    private fun external(id: String, title: String = "Paper Lanterns", artist: String = "Mira Vale", seconds: Int = 215) =
        IMetadataService.Track(
            id = id,
            title = title,
            artists = listOf(artist),
            duration = seconds.seconds,
            images = listOf(
                IMetadataService.Image("https://img.example/80.jpg", 80, 80),
                IMetadataService.Image("https://img.example/640.jpg", 640, 640),
                IMetadataService.Image("https://img.example/1280.jpg", 1280, 1280),
            ),
            albumTitle = "Night Market",
        )

    private fun match(track: YoutubeMusicTrack = track()) = runBlocking { matcher.match(track, userId) }

    private fun libraryRating(track: YoutubeMusicTrack, song: UserSong): PlaylistMatchRating {
        library(song)
        return match(track).rating
    }

    @Test
    fun `a clear library match skips the external search`() {
        val song = song()
        library(song)

        val result = match()

        assertEquals(PlaylistMatchRating.CLEAR, result.rating)
        assertEquals("library:${song.id}", result.candidates.single().id)
        assertEquals(song.id, result.candidates.single().songId)
        assertNull(result.candidates.single().importerId)
        coVerify(exactly = 0) { tidal.searchSongs(any(), any(), any()) }
        coVerify(exactly = 0) { apple.searchSongs(any(), any(), any()) }
    }

    @Test
    fun `a song imported from the video is clear without a search`() {
        val song = song(title = "Something else", seconds = 10)
        coEvery { songs.byOriginalUrls(listOf("https://www.youtube.com/watch?v=vid"), userId) } returns
            mapOf("https://www.youtube.com/watch?v=vid" to song)

        val result = match()

        assertEquals(PlaylistMatchRating.CLEAR, result.rating)
        assertEquals(song.id, result.candidates.single().songId)
        coVerify(exactly = 0) { songs.rankedSearch(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `an external match carries the url and importer it is imported with`() {
        coEvery { tidal.searchSongs("Paper Lanterns Mira Vale", any(), any()) } returns listOf(external("77"))

        val candidate = match().candidates.single()

        assertEquals("tidal:77", candidate.id)
        assertEquals(PlaylistMatchRating.CLEAR, candidate.rating)
        assertEquals("https://tidal.com/track/77", candidate.url)
        assertEquals("tiddl", candidate.importerId)
        assertEquals("Night Market", candidate.album)
        assertEquals("https://img.example/640.jpg", candidate.coverUrl)
        coVerify(exactly = 0) { apple.searchSongs(any(), any(), any()) }
    }

    @Test
    fun `the default importer is searched first`() {
        every { proxy.defaultService } returns ImportBackend.Gamdl
        coEvery { tidal.searchSongs(any(), any(), any()) } returns listOf(external("77"))
        coEvery { apple.searchSongs(any(), any(), any()) } returns listOf(external("88"))

        val candidate = match().candidates.single()

        assertEquals("apple:88", candidate.id)
        assertEquals("https://music.apple.com/us/song/88", candidate.url)
        assertEquals("gamdl", candidate.importerId)
        assertEquals(listOf(PlaylistMatchSource.APPLE_MUSIC, PlaylistMatchSource.TIDAL), matcher.importSources())
    }

    @Test
    fun `importers that are disabled or signed out are not searched`() {
        every { plugins.getAllImporters() } returns listOf(
            importer("tiddl", MetadataType.tidal, signedIn = false),
            importer("gamdl", MetadataType.appleMusic, enabled = false),
            youtube,
        )

        assertEquals(PlaylistTrackMatch(PlaylistMatchRating.NONE), match())
        assertEquals(emptyList<PlaylistMatchSource>(), matcher.importSources())
        coVerify(exactly = 0) { tidal.searchSongs(any(), any(), any()) }
        coVerify(exactly = 0) { apple.searchSongs(any(), any(), any()) }
    }

    @Test
    fun `an uncertain library song is kept next to a clear external match`() {
        val live = song(tags = listOf(TitleTag(TitleTagKind.LIVE, "Live")))
        library(live)
        coEvery { tidal.searchSongs(any(), any(), any()) } returns listOf(external("77"))

        val result = match()

        assertEquals(PlaylistMatchRating.CLEAR, result.rating)
        assertEquals(listOf("tidal:77", "library:${live.id}"), result.candidates.map { it.id })
    }

    @Test
    fun `equally uncertain candidates list the library first`() {
        val inLibrary = song(seconds = 240)
        library(inLibrary)
        coEvery { tidal.searchSongs(any(), any(), any()) } returns listOf(external("77", seconds = 230))

        assertEquals(listOf("library:${inLibrary.id}", "tidal:77"), match().candidates.map { it.id })
    }

    @Test
    fun `a remix is not a clear match for the original and the other way round`() {
        val remix = song(tags = listOf(TitleTag(TitleTagKind.REMIX, "Tobin Remix")))

        assertEquals(PlaylistMatchRating.UNCERTAIN, libraryRating(track(), remix))
        assertEquals(PlaylistMatchRating.UNCERTAIN, libraryRating(track("Paper Lanterns (Tobin Remix)"), song()))
        assertEquals(PlaylistMatchRating.CLEAR, libraryRating(track("Paper Lanterns (Tobin Remix)"), remix))
        assertEquals(PlaylistMatchRating.UNCERTAIN, libraryRating(track("Paper Lanterns (Ash Remix)"), remix))
    }

    @Test
    fun `a live version is not a clear match for the studio version`() {
        assertEquals(PlaylistMatchRating.UNCERTAIN, libraryRating(track("Paper Lanterns (Live)"), song()))
        assertEquals(
            PlaylistMatchRating.CLEAR,
            libraryRating(track("Paper Lanterns - Live"), song("Paper Lanterns (Live Version)")),
        )
    }

    @Test
    fun `featured artists and remaster notes do not make a match uncertain`() {
        assertEquals(PlaylistMatchRating.CLEAR, libraryRating(track("Paper Lanterns (feat. Tobin Ash)"), song()))
        assertEquals(PlaylistMatchRating.CLEAR, libraryRating(track("Paper Lanterns (2011 Remaster)"), song()))
    }

    @Test
    fun `a music video may differ by ten seconds, a song by three`() {
        val video = track(type = YoutubeMusicVideoType.MUSIC_VIDEO)

        assertEquals(PlaylistMatchRating.CLEAR, libraryRating(track(), song(seconds = 218)))
        assertEquals(PlaylistMatchRating.UNCERTAIN, libraryRating(track(), song(seconds = 219)))
        assertEquals(PlaylistMatchRating.CLEAR, libraryRating(video, song(seconds = 205)))
        assertEquals(PlaylistMatchRating.UNCERTAIN, libraryRating(video, song(seconds = 204)))
    }

    @Test
    fun `an unknown duration is never clear`() {
        assertEquals(PlaylistMatchRating.UNCERTAIN, libraryRating(track(seconds = null), song()))
    }

    @Test
    fun `a wrong artist is never clear and needs the same length to be plausible`() {
        assertEquals(PlaylistMatchRating.UNCERTAIN, libraryRating(track(), song(artist = "Tobin Ash")))
        assertEquals(PlaylistMatchRating.NONE, libraryRating(track(), song(artist = "Tobin Ash", seconds = 300)))
        assertEquals(PlaylistMatchRating.NONE, libraryRating(track(), song("Other Song")))
    }

    @Test
    fun `an artist inside a joined credit counts as shared`() {
        assertEquals(PlaylistMatchRating.CLEAR, libraryRating(track(), song(artist = "Tobin Ash & Mira Vale")))
        assertEquals(
            PlaylistMatchRating.CLEAR,
            libraryRating(track(artists = listOf("Tobin Ash, Mira Vale")), song()),
        )
    }

    @Test
    fun `a video title is split into artist and title without its video notes`() {
        val upload = track(
            title = "Mira Vale - Paper Lanterns (Official Video)",
            artists = listOf("Fan Uploads"),
            type = YoutubeMusicVideoType.USER_VIDEO,
        )

        assertEquals(PlaylistMatchRating.CLEAR, libraryRating(upload, song()))
        coVerify { songs.rankedSearch(0, any(), "Paper Lanterns Mira Vale", true, userId, any()) }
    }

    @Test
    fun `decorative letters are searched and compared as plain text`(): Unit = runBlocking {
        val styled = track(title = "𝐑𝐨𝐜𝐤 𝐨𝐟 𝐀𝐠𝐞𝐬", artists = listOf("Ｄｅｆ Ｌｅｐｐａｒｄ"))
        coEvery { tidal.searchSongs("Rock of Ages Def Leppard", any(), any()) } returns
            listOf(external("77", title = "Rock of Ages", artist = "Def Leppard"))

        val result = match(styled)

        assertEquals(PlaylistMatchRating.CLEAR, result.rating)
        assertEquals("tidal:77", result.candidates.single().id)
        coVerify { songs.rankedSearch(any(), any(), "Rock of Ages Def Leppard", any(), userId, any()) }

        matcher.search("𝑹𝒐𝒄𝒌 ｏｆ ages", styled, userId)
        coVerify { tidal.searchSongs("Rock of ages", any(), any()) }
    }

    @Test
    fun `keeps the best four candidates`() {
        coEvery { tidal.searchSongs(any(), any(), any()) } returns
            (1..6).map { external("$it", seconds = 260 - it) } + external("99", "Unrelated")

        val result = match()

        assertEquals(PlaylistMatchRating.UNCERTAIN, result.rating)
        assertEquals(listOf("tidal:6", "tidal:5", "tidal:4", "tidal:3"), result.candidates.map { it.id })
    }

    @Test
    fun `a failing source is reported and the others are still used`() {
        coEvery { tidal.searchSongs(any(), any(), any()) } throws MetadataUnavailableException("down")
        coEvery { apple.searchSongs(any(), any(), any()) } returns listOf(external("88"))

        val result = match()

        assertEquals("apple:88", result.candidates.single().id)
        assertEquals(listOf(PlaylistMatchSource.TIDAL), result.failedSources)
    }

    @Test
    fun `cancelling is not reported as a failed source`() {
        coEvery { tidal.searchSongs(any(), any(), any()) } throws CancellationException("stopped")

        assertThrows(CancellationException::class.java) { match() }
    }

    @Test
    fun `the free search returns songs from every source and the failed ones`(): Unit = runBlocking {
        val inLibrary = song("Unrelated", "Nobody", 10)
        coEvery { songs.rankedSearch(0, 10, "lantern song", true, userId, any()) } returns
            PaginatedResponse(data = listOf(inLibrary), total = 1, page = 0, pageSize = 10)
        coEvery { tidal.searchSongs("lantern song", 10, any()) } returns listOf(external("77"))
        coEvery { apple.searchSongs(any(), any(), any()) } throws MetadataUnavailableException("down")

        val result = matcher.search(" lantern - song! ", track(), userId)

        assertEquals(listOf("library:${inLibrary.id}", "tidal:77"), result.candidates.map { it.id })
        assertEquals(listOf(PlaylistMatchRating.NONE, PlaylistMatchRating.CLEAR), result.candidates.map { it.rating })
        assertEquals(listOf(PlaylistMatchSource.APPLE_MUSIC), result.failedSources)
        assertTrue(matcher.search(" - ", track(), userId).candidates.isEmpty())
    }

    @Test
    fun `a candidate is looked up again by its id`(): Unit = runBlocking {
        val inLibrary = song()
        coEvery { songs.byId(any(), userId) } returns null
        coEvery { songs.byId(inLibrary.id, userId) } returns inLibrary
        coEvery { tidal.getSongById("77", any()) } returns external("77")
        coEvery { tidal.getSongById("78", any()) } returns null

        assertEquals(inLibrary.id, matcher.candidateById("library:${inLibrary.id}", track(), userId)?.songId)
        assertEquals("https://tidal.com/track/77", matcher.candidateById("tidal:77", track(), userId)?.url)
        assertEquals("https://www.youtube.com/watch?v=vid", matcher.candidateById("youtube:vid", track(), userId)?.url)
        listOf(
            "library:${UUID.randomUUID()}", "library:x", "tidal:78", "tidal:../77", "tidal:", "youtube:other", "spotify:1", "",
        ).forEach { assertNull(matcher.candidateById(it, track(), userId), it) }
    }

    @Test
    fun `a source that is no longer signed in gives no candidate`(): Unit = runBlocking {
        every { plugins.getAllImporters() } returns emptyList()

        assertNull(matcher.candidateById("tidal:77", track(), userId))
        assertNull(matcher.candidateById("youtube:vid", track(), userId))
    }

    @Test
    fun `a match survives storage as json`() {
        library(song(seconds = 240))
        coEvery { tidal.searchSongs(any(), any(), any()) } returns listOf(external("77", seconds = 230))
        val result = match()

        assertEquals(result, AppJson.decodeFromString<PlaylistTrackMatch>(AppJson.encodeToString(result)))
    }
}
