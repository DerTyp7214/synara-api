package dev.dertyp.services.import.tidal

import dev.dertyp.audio.AudioConfig
import kotlin.io.path.extension
import dev.dertyp.ApiClient
import dev.dertyp.PlatformUUID
import dev.dertyp.core.HttpClientPriority
import dev.dertyp.core.process.ExternalTool
import dev.dertyp.core.safeGetImage
import dev.dertyp.data.*
import dev.dertyp.plugins.IPluginIndexer
import dev.dertyp.plugins.IServerStorageService
import dev.dertyp.services.ILrcLibService
import dev.dertyp.services.ImageService
import dev.dertyp.services.SongService
import dev.dertyp.services.UserPlaylistService
import dev.dertyp.services.import.*
import dev.dertyp.services.metadata.IMetadataService
import dev.dertyp.services.metadata.IMusicBrainzService
import dev.dertyp.services.metadata.MetadataService
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationEnvironment
import io.mockk.*
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.jaudiotagger.audio.AudioFile
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import org.jaudiotagger.tag.Tag
import org.jaudiotagger.tag.images.Artwork
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.koin.test.KoinTest
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

class TidalMetadataEnrichmentTest : KoinTest {
    private val indexer = mockk<IPluginIndexer>(relaxed = true)
    private val storageService = mockk<IServerStorageService>(relaxed = true)
    private val songService = mockk<SongService>(relaxed = true)
    private val userPlaylistService = mockk<UserPlaylistService>(relaxed = true)
    private val imageService = mockk<ImageService>(relaxed = true)
    private val importService = mockk<ImportService>(relaxed = true)
    private val lrcLibService = mockk<ILrcLibService>(relaxed = true)
    private val musicBrainzService = mockk<IMusicBrainzService>(relaxed = true)

    @TempDir
    lateinit var tempDir: Path

    private lateinit var downloader: TestTidalImporter

    private class TestTidalImporter(
        indexer: IPluginIndexer,
        storageService: IServerStorageService,
        private val mockFiles: List<Path>
    ) : TidalBaseImporter(indexer, storageService) {
        override val id: String = "test"
        override val enabled: Boolean = true
        override val tool = ExternalTool("test-dl")
        override val loginCommand: MutableList<String> = mutableListOf()
        override val importCommand: MutableList<String> = mutableListOf("test-dl")
        override val favImportCommand: MutableList<String> = mutableListOf()
        override fun authorizedCheck(result: ProcessExecutionResult): Boolean = true
        override fun tokenFileExists(): Boolean = true
        override fun canHandle(url: String): Boolean = true
        override suspend fun executeImporter(
            command: Collection<String>,
            aliveCheck: suspend () -> Boolean,
            directory: File?,
            onLineReceived: suspend (String) -> Unit
        ): ProcessExecutionResult = ProcessExecutionResult(0, "Success", "")

        override suspend fun collectImportedFiles(
            command: Collection<String>,
            maxRetries: Int,
            currentTry: Int,
            aliveCheck: suspend () -> Boolean,
            userId: PlatformUUID?,
            logProxy: suspend (String) -> Unit,
            onFilesFound: suspend (MutableList<Path>) -> Unit
        ): Pair<ProcessExecutionResult, List<Path>> {
            logProxy("Mock collectDownloadedFiles calling onFilesFound with ${mockFiles.size} files")
            val paths = mockFiles.toMutableList()
            onFilesFound(paths)
            return Pair(ProcessExecutionResult(0, "Success", ""), paths)
        }

        suspend fun testDownloadContent(
            urls: List<String>,
            metadata: IMetadataService.BaseMetadata? = null
        ) = importContent(urls, 1, { true }, null, metadata) {
            println("LIVE OUTPUT: $it")
        }
    }

    @BeforeEach
    fun setup() {
        startKoin {
            modules(module {
                single { songService }
                single { AudioConfig() }
                single { userPlaylistService }
                single { imageService }
                single { importService }
                single { lrcLibService }
                single { musicBrainzService }
                single { mockk<ApplicationEnvironment>(relaxed = true) }
            })
        }

        val mockResponse = mockk<HttpResponse>(relaxed = true)
        every { mockResponse.status } returns HttpStatusCode.OK
        coEvery { mockResponse.body<ByteArray>() } returns ByteArray(0)
        coEvery { ApiClient.queueInstance.enqueue(any(), any(), any()) } returns mockResponse

        every { storageService.forImporter(any()) } returns mockk(relaxed = true) {
            every { tracksPath } returns tempDir.toString()
        }

        every { indexer.audioExtension } returns "flac"
        every { indexer.audioExtensions } returns setOf("flac")
        every { indexer.isAudio(any()) } answers { firstArg<Path>().extension.lowercase() == "flac" }
        every { indexer.artistDelimiter } returns ", "
    }

    @AfterEach
    fun tearDown() {
        clearMocks(MetadataService.Companion, ApiClient)
        clearStaticMockk(AudioFileIO::class)
        stopKoin()
    }

    @Test
    fun `downloadContent should enrich metadata and tag file`() = runBlocking {
        val tidalTrack = IMetadataService.Track(
            id = "777",
            title = "Get Lucky",
            artists = listOf("Daft Punk"),
            duration = 4.minutes,
            images = listOf(IMetadataService.Image("tidal-url", 500, 500)),
            albumId = "album-999",
            albumTitle = "Random Access Memories"
        )

        val url = "https://tidal.com/track/777"
        val mbReleaseId = UUID.randomUUID()
        val mbRecordingId = UUID.randomUUID()

        val mockTidalService = mockk<MetadataService>(relaxed = true)
        every {
            MetadataService.getMetadataService(
                IMetadataService.MetadataType.tidal,
                any()
            )
        } returns mockTidalService
        coEvery { mockTidalService.getTrackById("777", any()) } returns tidalTrack

        val mbRelease = MusicBrainzRelease(
            id = mbReleaseId,
            title = "Random Access Memories",
            date = "2013-05-17",
            media = listOf(
                MusicBrainzMedia(
                    tracks = listOf(
                        MusicBrainzTrack(
                            id = UUID.randomUUID(),
                            title = "Get Lucky",
                            recording = MusicBrainzRecording(
                                id = mbRecordingId,
                                title = "Get Lucky",
                                artistCredit = listOf(MusicBrainzArtistCredit(name = "Daft Punk"))
                            )
                        )
                    )
                )
            )
        )

        coEvery { musicBrainzService.searchRelease("Random Access Memories", listOf("Daft Punk")) } returns mbRelease
        coEvery { musicBrainzService.getRelease(mbReleaseId) } returns mbRelease

        val mockAudioFile = mockk<AudioFile>(relaxed = true)
        val mockTag = mockk<Tag>(relaxed = true)
        every { mockAudioFile.tag } returns mockTag
        every { mockTag.getFirst(FieldKey.TITLE) } returns "Get Lucky"

        val file = tempDir.resolve("777.flac")
        Files.createFile(file)
        every { AudioFileIO.read(file.toFile()) } returns mockAudioFile

        downloader = TestTidalImporter(indexer, storageService, listOf(file))

        downloader.testDownloadContent(listOf(url))

        verify { mockTag.setField(FieldKey.TITLE, "Get Lucky") }
        verify { mockTag.setField(FieldKey.ALBUM, "Random Access Memories") }
        verify { mockTag.setField(FieldKey.YEAR, "2013-05-17") }
        verify { mockAudioFile.commit() }
    }

    @Test
    fun `provided album metadata overrides single tags and replaces cover`() = runBlocking {
        val isrc = "USQX91300108"
        val mbReleaseId = UUID.randomUUID()
        val mbRecordingId = UUID.randomUUID()

        val tidalTrack = IMetadataService.Track(
            id = "777",
            title = "Get Lucky",
            artists = listOf("Daft Punk"),
            duration = 4.minutes,
            images = listOf(IMetadataService.Image("tidal-url", 500, 500)),
            albumId = "single-1",
            albumTitle = "Get Lucky",
            isrc = isrc
        )

        val providedAlbum = IMetadataService.Album(
            id = mbReleaseId.toString(),
            title = "Upcoming Album",
            artists = listOf("Daft Punk"),
            tracks = listOf(
                IMetadataService.Track(
                    id = "777",
                    title = "Get Lucky",
                    artists = listOf("Daft Punk"),
                    duration = 4.minutes,
                    trackNumber = 3,
                    discNumber = 1,
                    images = emptyList(),
                    isrc = isrc
                )
            ).asFlow(),
            trackCount = 12,
            barcode = "0123456789012",
            releaseDate = LocalDate.of(2030, 5, 17),
            images = listOf(IMetadataService.Image("apple-url", 3000, 3000))
        )

        val mockTidalService = mockk<MetadataService>(relaxed = true)
        every {
            MetadataService.getMetadataService(
                IMetadataService.MetadataType.tidal,
                any()
            )
        } returns mockTidalService
        coEvery { mockTidalService.getTrackById("777", any()) } returns tidalTrack

        val mbRelease = MusicBrainzRelease(
            id = mbReleaseId,
            title = "Upcoming Album",
            date = "2030-05-17",
            artistCredit = listOf(MusicBrainzArtistCredit(name = "Daft Punk")),
            media = listOf(
                MusicBrainzMedia(
                    tracks = listOf(
                        MusicBrainzTrack(
                            id = UUID.randomUUID(),
                            title = "Get Lucky",
                            recording = MusicBrainzRecording(
                                id = mbRecordingId,
                                title = "Get Lucky",
                                artistCredit = listOf(MusicBrainzArtistCredit(name = "Daft Punk")),
                                isrcs = listOf(isrc)
                            )
                        )
                    )
                )
            )
        )
        coEvery { musicBrainzService.getRelease(mbReleaseId) } returns mbRelease

        val imageResponse = mockk<HttpResponse>(relaxed = true)
        every { imageResponse.status } returns HttpStatusCode.OK
        coEvery { imageResponse.body<ByteArray>() } returns JpegBytes
        coEvery { ApiClient.queueInstance.enqueue("apple-url", any(), any()) } returns imageResponse

        val mockAudioFile = mockk<AudioFile>(relaxed = true)
        val mockTag = mockk<Tag>(relaxed = true)
        val existingArtwork = mockk<Artwork>(relaxed = true)
        every { existingArtwork.binaryData } returns byteArrayOf(1, 2, 3)
        every { mockTag.firstArtwork } returns existingArtwork
        every { mockAudioFile.tag } returns mockTag
        every { mockTag.getFirst(FieldKey.TITLE) } returns "Get Lucky"

        val file = tempDir.resolve("777.flac")
        Files.createFile(file)
        every { AudioFileIO.read(file.toFile()) } returns mockAudioFile

        downloader = TestTidalImporter(indexer, storageService, listOf(file))

        downloader.testDownloadContent(listOf("https://tidal.com/track/777"), providedAlbum)

        coVerify(exactly = 0) { mockTidalService.getAlbumsByIds(any<List<String>>(), any<HttpClientPriority>()) }
        coVerify(exactly = 0) { musicBrainzService.searchRelease(any(), any()) }
        coVerify(exactly = 0) { musicBrainzService.searchRecording(any(), any()) }

        verify { mockTag.setField(FieldKey.ALBUM, "Upcoming Album") }
        verify { mockTag.setField(FieldKey.TRACK, "3") }
        verify { mockTag.setField(FieldKey.DISC_NO, "1") }
        verify { mockTag.setField(FieldKey.TRACK_TOTAL, "12") }
        verify { mockTag.setField(FieldKey.ALBUM_ARTIST, "Daft Punk") }
        verify { mockTag.setField(FieldKey.BARCODE, "0123456789012") }
        verify { mockTag.setField(FieldKey.MUSICBRAINZ_RELEASEID, mbReleaseId.toString()) }
        verify { mockTag.deleteArtworkField() }
        verify { mockAudioFile.commit() }
    }

    @Test
    fun `provided album without MusicBrainz id uses provided values`() = runBlocking {
        val tidalTrack = IMetadataService.Track(
            id = "777",
            title = "Get Lucky",
            artists = listOf("Daft Punk"),
            duration = 4.minutes,
            images = listOf(IMetadataService.Image("tidal-url", 500, 500)),
            albumId = "single-1",
            albumTitle = "Get Lucky",
            isrc = "USQX91300108"
        )

        val providedAlbum = IMetadataService.Album(
            id = "appleMusic:1",
            title = "Upcoming Album",
            artists = listOf("Daft Punk"),
            tracks = listOf(
                IMetadataService.Track(
                    id = "777",
                    title = "Get Lucky",
                    artists = listOf("Daft Punk"),
                    duration = 4.minutes,
                    trackNumber = 3,
                    discNumber = 1,
                    images = emptyList(),
                    isrc = "USQX91300108"
                )
            ).asFlow(),
            trackCount = 12,
            barcode = "0123456789012",
            releaseDate = LocalDate.of(2030, 5, 17),
            images = listOf(IMetadataService.Image("apple-url", 3000, 3000))
        )

        val mockTidalService = mockk<MetadataService>(relaxed = true)
        every {
            MetadataService.getMetadataService(
                IMetadataService.MetadataType.tidal,
                any()
            )
        } returns mockTidalService
        coEvery { mockTidalService.getTrackById("777", any()) } returns tidalTrack

        val mockAudioFile = mockk<AudioFile>(relaxed = true)
        val mockTag = mockk<Tag>(relaxed = true)
        every { mockAudioFile.tag } returns mockTag
        every { mockTag.getFirst(FieldKey.TITLE) } returns "Get Lucky"

        val file = tempDir.resolve("777.flac")
        Files.createFile(file)
        every { AudioFileIO.read(file.toFile()) } returns mockAudioFile

        downloader = TestTidalImporter(indexer, storageService, listOf(file))

        downloader.testDownloadContent(listOf("https://tidal.com/track/777"), providedAlbum)

        coVerify(exactly = 0) { musicBrainzService.getRelease(any()) }
        coVerify(exactly = 0) { musicBrainzService.searchRelease(any(), any()) }
        coVerify(exactly = 0) { musicBrainzService.searchRecording(any(), any()) }

        verify { mockTag.setField(FieldKey.ALBUM, "Upcoming Album") }
        verify { mockTag.setField(FieldKey.TRACK, "3") }
        verify { mockTag.setField(FieldKey.DISC_NO, "1") }
        verify { mockTag.setField(FieldKey.TRACK_TOTAL, "12") }
        verify { mockTag.setField(FieldKey.YEAR, "2030-05-17") }
        verify { mockTag.setField(FieldKey.ALBUM_ARTIST, "Daft Punk") }
        verify { mockTag.setField(FieldKey.BARCODE, "0123456789012") }
        verify(exactly = 0) { mockTag.setField(FieldKey.MUSICBRAINZ_RELEASEID, any<String>()) }
        verify { mockAudioFile.commit() }
    }

    @Test
    fun `album import skips a track whose ISRC already exists on the same release`() = runBlocking {
        val user = User(UUID.randomUUID(), "test")
        prepareAlbumImport(libraryBarcode = "123456789012")

        downloader = TestTidalImporter(indexer, storageService, emptyList())
        downloader.importIds(listOf("album-999"), Type.ALBUM, user) {}

        coVerify(exactly = 0) { importService.addToQueue(*anyVararg()) }
    }

    @Test
    fun `album import keeps a track whose ISRC only exists on another release`() = runBlocking {
        val user = User(UUID.randomUUID(), "test")
        prepareAlbumImport(libraryBarcode = "9999999999999")

        val entries = mutableListOf<ImportQueueEntry>()
        coEvery { importService.addToQueue(*anyVararg()) } answers {
            call.invocation.args.forEach { arg ->
                when (arg) {
                    is Array<*> -> arg.filterIsInstance<ImportQueueEntry>().forEach { entries += it }
                    is ImportQueueEntry -> entries += arg
                    else -> Unit
                }
            }
        }

        downloader = TestTidalImporter(indexer, storageService, emptyList())
        downloader.importIds(listOf("album-999"), Type.ALBUM, user) {}

        coVerify(exactly = 1) { importService.addToQueue(*anyVararg()) }
        val entry = entries.filterIsInstance<UrlImportQueueEntry>().single()
        assertTrue(entry.ids.contains("track-1"), "expected the track to be queued, got ${entry.ids}")
    }

    @Test
    fun `playlist import queues the missing tracks with their playlist slots`(): Unit = runBlocking {
        val user = User(UUID.randomUUID(), "test")
        val playlistId = UUID.randomUUID()
        val mockTidalService = mockk<MetadataService>(relaxed = true)
        every {
            MetadataService.getMetadataService(IMetadataService.MetadataType.tidal, any())
        } returns mockTidalService
        fun track(id: String, addedAt: OffsetDateTime?) = IMetadataService.Track(
            id = id,
            title = "Track $id",
            artists = listOf("Daft Punk"),
            duration = 4.minutes,
            images = emptyList(),
            addedAt = addedAt
        )
        coEvery { mockTidalService.getPlaylistsByIds(any(), any(), any(), any()) } returns flowOf(
            IMetadataService.FlowPlaylist(
                id = "mix",
                name = "Mix",
                description = "",
                tracks = flowOf(
                    track("2", OffsetDateTime.parse("1970-01-01T00:00:02Z")),
                    track("1", OffsetDateTime.parse("1970-01-01T00:00:01Z")),
                    track("3", null)
                ),
                images = listOf(IMetadataService.Image("cover", 100, 100))
            )
        )
        every { ApiClient.instance } returns mockk()
        mockkStatic(HttpClient::safeGetImage)
        coEvery { any<HttpClient>().safeGetImage(any()) } returns null
        coEvery { songService.byOriginalIds(any(), any()) } returns emptyList()
        coEvery { songService.byOriginalTracks(any(), any()) } returns emptyList()
        coEvery { userPlaylistService.getOrAddPlaylist(user.id, "mix", any()) } returns playlistId

        downloader = TestTidalImporter(indexer, storageService, emptyList())
        try {
            downloader.importIds(listOf("mix"), Type.PLAYLIST, user) {}
        } finally {
            unmockkStatic(HttpClient::safeGetImage)
        }

        coVerify(exactly = 1) {
            importService.addToQueue(
                match { it is UrlImportQueueEntry && it.ids == listOf("2", "1", "3") },
                ImportCompletion.AddToPlaylist(
                    playlistId,
                    listOf(
                        ImportCompletion.AddToPlaylist.Slot("https://tidal.com/track/2", 2_000),
                        ImportCompletion.AddToPlaylist.Slot("https://tidal.com/track/1", 1_000)
                    )
                )
            )
        }
    }

    private suspend fun importSingleTrack(
        tidalAlbumTitle: String,
        release: MusicBrainzRelease?,
        tidalBarcode: String? = null
    ): Tag {
        val tidalTrack = IMetadataService.Track(
            id = "777",
            title = "Stay",
            artists = listOf("Mac Miller"),
            duration = 4.minutes,
            images = listOf(IMetadataService.Image("tidal-url", 500, 500)),
            albumId = "album-999",
            albumTitle = tidalAlbumTitle
        )

        val mockTidalService = mockk<MetadataService>(relaxed = true)
        every {
            MetadataService.getMetadataService(
                IMetadataService.MetadataType.tidal,
                any()
            )
        } returns mockTidalService
        coEvery { mockTidalService.getTrackById("777", any()) } returns tidalTrack
        coEvery { mockTidalService.getAlbumsByIds(listOf("album-999"), any<HttpClientPriority>()) } returns listOf(
            IMetadataService.Album(id = "album-999", title = tidalAlbumTitle, barcode = tidalBarcode)
        )

        coEvery { musicBrainzService.searchReleaseByBarcode(any(), any()) } returns release
        coEvery { musicBrainzService.searchRelease(any(), any()) } returns release
        coEvery { musicBrainzService.searchRecording(any(), any()) } returns null
        if (release != null) coEvery { musicBrainzService.getRelease(release.id) } returns release

        val mockAudioFile = mockk<AudioFile>(relaxed = true)
        val mockTag = mockk<Tag>(relaxed = true)
        every { mockAudioFile.tag } returns mockTag
        every { mockTag.getFirst(FieldKey.TITLE) } returns "Stay"

        val file = tempDir.resolve("777.flac")
        Files.createFile(file)
        every { AudioFileIO.read(file.toFile()) } returns mockAudioFile

        downloader = TestTidalImporter(indexer, storageService, listOf(file))
        downloader.testDownloadContent(listOf("https://tidal.com/track/777"))

        verify { mockAudioFile.commit() }
        return mockTag
    }

    private fun editionRelease(disambiguation: String? = null, barcode: String? = null) = MusicBrainzRelease(
        id = UUID.randomUUID(),
        title = "The Album",
        date = "2026-09-16",
        barcode = barcode,
        disambiguation = disambiguation,
        media = listOf(
            MusicBrainzMedia(
                tracks = listOf(
                    MusicBrainzTrack(
                        id = UUID.randomUUID(),
                        title = "Stay",
                        recording = MusicBrainzRecording(
                            id = UUID.randomUUID(),
                            title = "Stay",
                            artistCredit = listOf(MusicBrainzArtistCredit(name = "Mac Miller"))
                        )
                    )
                )
            )
        )
    )

    @Test
    fun `album tag carries the edition from the MusicBrainz disambiguation`() = runBlocking {
        val tag = importSingleTrack("The Album", editionRelease(disambiguation = "10th Anniversary"))

        verify { tag.setField(FieldKey.ALBUM, "The Album (10th Anniversary)") }
        verify(exactly = 0) { tag.setField(FieldKey.ALBUM, "The Album") }
    }

    @Test
    fun `album tag ignores a MusicBrainz disambiguation that is not an edition`() = runBlocking {
        val tag = importSingleTrack("The Album", editionRelease(disambiguation = "special clear vinyl"))

        verify(exactly = 1) { tag.setField(FieldKey.ALBUM, any<String>()) }
        verify { tag.setField(FieldKey.ALBUM, "The Album") }
    }

    @Test
    fun `album tag keeps the provider edition when the MusicBrainz release carries none`() = runBlocking {
        val tag = importSingleTrack("The Album (10th Anniversary)", editionRelease())

        verify(exactly = 1) { tag.setField(FieldKey.ALBUM, any<String>()) }
        verify { tag.setField(FieldKey.ALBUM, "The Album (10th Anniversary)") }
    }

    @Test
    fun `album tag keeps the provider suffix without a MusicBrainz match`() = runBlocking {
        val tag = importSingleTrack("The Album (10th Anniversary)", null)

        verify(exactly = 1) { tag.setField(FieldKey.ALBUM, any<String>()) }
        verify { tag.setField(FieldKey.ALBUM, "The Album (10th Anniversary)") }
        verify(exactly = 0) { tag.setField(FieldKey.MUSICBRAINZ_RELEASEID, any<String>()) }
    }

    @Test
    fun `album import writes the Tidal album barcode`() = runBlocking {
        val tag = importSingleTrack(
            "The Album",
            editionRelease(barcode = "0093624814337"),
            tidalBarcode = "0602547933522"
        )

        verify(exactly = 1) { tag.setField(FieldKey.BARCODE, any<String>()) }
        verify { tag.setField(FieldKey.BARCODE, "0602547933522") }
    }

    @Test
    fun `album import writes the MusicBrainz barcode when Tidal has none`() = runBlocking {
        val tag = importSingleTrack("The Album", editionRelease(barcode = "0093624814337"))

        verify(exactly = 1) { tag.setField(FieldKey.BARCODE, any<String>()) }
        verify { tag.setField(FieldKey.BARCODE, "0093624814337") }
    }

    @Test
    fun `album import writes no barcode when neither Tidal nor MusicBrainz has a valid one`() = runBlocking {
        val tag = importSingleTrack("The Album", editionRelease(barcode = "BARCODE"), tidalBarcode = "123")

        verify(exactly = 0) { tag.setField(FieldKey.BARCODE, any<String>()) }
    }

    private fun prepareAlbumImport(libraryBarcode: String?) {
        val isrc = "USQX91300108"
        val mockTidalService = mockk<MetadataService>(relaxed = true)
        every {
            MetadataService.getMetadataService(
                IMetadataService.MetadataType.tidal,
                any()
            )
        } returns mockTidalService

        coEvery { mockTidalService.getAlbumsByIds(listOf("album-999"), any<HttpClientPriority>()) } returns listOf(
            IMetadataService.Album(
                id = "album-999",
                title = "Upcoming Album",
                barcode = "0123456789012"
            )
        )
        every { mockTidalService.getAlbumTracks("album-999", any()) } returns listOf(
            IMetadataService.Track(
                id = "track-1",
                title = "Get Lucky",
                artists = listOf("Daft Punk"),
                duration = 4.minutes,
                images = emptyList(),
                albumId = "album-999",
                albumTitle = "Upcoming Album",
                isrc = isrc
            )
        ).asFlow()

        coEvery { songService.byOriginalIds(any<Collection<String>>(), any()) } returns emptyList()
        coEvery { songService.byOriginalTracks(any(), any()) } returns listOf(
            UserSong(
                id = UUID.randomUUID(),
                title = "Get Lucky",
                artists = emptyList(),
                album = Album(
                    id = UUID.randomUUID(),
                    name = "Library Album",
                    artists = emptyList(),
                    releaseDate = null,
                    totalDuration = 0,
                    barcode = libraryBarcode
                ),
                duration = 0L,
                explicit = false,
                path = "",
                originalUrl = "https://tidal.com/track/existing",
                isrc = isrc
            )
        )
    }

    private companion object {
        val JpegBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0x00)

        @BeforeAll
        @JvmStatic
        fun mockGlobals() {
            mockkObject(MetadataService.Companion, ApiClient)
            mockkStatic(AudioFileIO::class)
        }

        @AfterAll
        @JvmStatic
        fun unmockGlobals() {
            unmockkObject(MetadataService.Companion, ApiClient)
            unmockkStatic(AudioFileIO::class)
        }
    }
}
