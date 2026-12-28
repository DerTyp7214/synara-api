package dev.dertyp.services.import.tidal

import dev.dertyp.ApiClient
import dev.dertyp.PlatformUUID
import dev.dertyp.audio.AudioConfig
import dev.dertyp.core.process.ExternalTool
import dev.dertyp.plugins.IPluginIndexer
import dev.dertyp.plugins.IServerStorageService
import dev.dertyp.services.ILrcLibService
import dev.dertyp.services.ImageService
import dev.dertyp.services.SongService
import dev.dertyp.services.UserPlaylistService
import dev.dertyp.services.import.*
import dev.dertyp.services.import.FakeTidalCatalog.Companion.track
import dev.dertyp.services.metadata.IMetadataService
import dev.dertyp.services.metadata.IMusicBrainzService
import dev.dertyp.services.metadata.MetadataService
import io.ktor.client.call.body
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationEnvironment
import io.mockk.*
import kotlinx.coroutines.runBlocking
import org.jaudiotagger.audio.AudioFile
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import org.jaudiotagger.tag.Tag
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import kotlin.io.path.extension
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class TidalRegionImportTest {
    private val indexer = mockk<IPluginIndexer>(relaxed = true)
    private val storageService = mockk<IServerStorageService>(relaxed = true)
    private val musicBrainzService = mockk<IMusicBrainzService>(relaxed = true)
    private val tidalService = mockk<MetadataService>(relaxed = true)

    @TempDir
    lateinit var tempDir: Path

    private class RegionImporter(
        indexer: IPluginIndexer,
        storageService: IServerStorageService,
        private val files: List<Path>,
        private val catalog: TidalAccountCatalog?,
        private val output: String = "Success",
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

        var command: Collection<String>? = null
        val log = mutableListOf<String>()

        override suspend fun accountCatalog(log: suspend (String) -> Unit): TidalAccountCatalog? =
            catalog ?: super.accountCatalog(log)

        override suspend fun collectImportedFiles(
            command: Collection<String>,
            maxRetries: Int,
            currentTry: Int,
            aliveCheck: suspend () -> Boolean,
            userId: PlatformUUID?,
            logProxy: suspend (String) -> Unit,
            onFilesFound: suspend (MutableList<Path>) -> Unit
        ): Pair<ProcessExecutionResult, List<Path>> {
            this.command = command
            val paths = files.toMutableList()
            onFilesFound(paths)
            return Pair(ProcessExecutionResult(0, output, ""), paths)
        }

        suspend fun run(urls: List<String>) = importContent(urls, 1, { true }, null, null) { log += it }
    }

    private fun tidalTrack(id: String, title: String, isrc: String) = IMetadataService.Track(
        id = id,
        title = title,
        artists = listOf("Left Boy"),
        duration = 170.seconds,
        images = emptyList(),
        albumId = "86150473",
        albumTitle = "Ferdinand",
        isrc = isrc
    )

    @BeforeEach
    fun setup() {
        startKoin {
            modules(module {
                single { mockk<SongService>(relaxed = true) }
                single { AudioConfig() }
                single { mockk<UserPlaylistService>(relaxed = true) }
                single { mockk<ImageService>(relaxed = true) }
                single { mockk<ImportService>(relaxed = true) }
                single { mockk<ILrcLibService>(relaxed = true) }
                single { musicBrainzService }
                single { mockk<ApplicationEnvironment>(relaxed = true) }
            })
        }

        val response = mockk<HttpResponse>(relaxed = true)
        every { response.status } returns HttpStatusCode.OK
        coEvery { response.body<ByteArray>() } returns ByteArray(0)
        coEvery { ApiClient.queueInstance.enqueue(any(), any(), any()) } returns response

        every { MetadataService.getMetadataService(IMetadataService.MetadataType.tidal, any()) } returns tidalService
        coEvery { tidalService.getTrackById("86150474", any()) } returns tidalTrack("86150474", "Father of God", "DEA621800202")
        coEvery { tidalService.getTrackById("86150475", any()) } returns tidalTrack("86150475", "Second", "DEA621800203")
        coEvery { tidalService.getAlbumsByIds(listOf("86150473"), any()) } returns listOf(
            IMetadataService.Album(
                id = "86150473",
                title = "Ferdinand",
                artists = listOf("Left Boy"),
                trackCount = 27,
                releaseDate = LocalDate.of(2018, 2, 16),
            )
        )
        coEvery { musicBrainzService.searchRelease(any(), any()) } returns null
        coEvery { musicBrainzService.searchRecording(any(), any()) } returns null

        every { storageService.forImporter(any()) } returns mockk(relaxed = true) {
            every { tracksPath } returns tempDir.toString()
        }
        every { indexer.isAudio(any()) } answers { firstArg<Path>().extension == "flac" }
        every { indexer.artistDelimiter } returns ", "
    }

    @AfterEach
    fun tearDown() {
        clearMocks(MetadataService.Companion, ApiClient)
        clearStaticMockk(AudioFileIO::class)
        stopKoin()
    }

    @Test
    fun `a track not licensed in the account country is downloaded from a licensed copy with the original album metadata`() =
        runBlocking {
            val catalog = FakeTidalCatalog(
                availability = mapOf("86150474" to false, "86150475" to false),
                albums = mapOf(
                    "86150473" to listOf(
                        track(86150474, "Father of God", false, 86150473, "Ferdinand", trackNumber = 1, volumeNumber = 1),
                        track(86150475, "Second", false, 86150473, "Ferdinand", trackNumber = 2, volumeNumber = 1),
                    )
                ),
                byIsrc = mapOf(
                    "DEA621800202" to listOf(
                        track(86150474, "Father of God", false, 86150473, "Ferdinand", "DEA621800202"),
                        track(86866459, "Father of God", true, 86866458, "Ferdinand", "DEA621800202", artist = "Left Boy"),
                    ),
                    "DEA621800203" to listOf(track(86150475, "Second", false, 86150473, "Ferdinand", "DEA621800203")),
                ),
            )

            val file = tempDir.resolve("86866459.flac")
            Files.createFile(file)
            val audioFile = mockk<AudioFile>(relaxed = true)
            val tag = mockk<Tag>(relaxed = true)
            every { audioFile.tag } returns tag
            every { AudioFileIO.read(file.toFile()) } returns audioFile

            val importer = RegionImporter(indexer, storageService, listOf(file), catalog)
            importer.run(listOf("https://tidal.com/track/86150474", "https://tidal.com/track/86150475"))

            assertEquals(listOf("test-dl", "https://tidal.com/track/86866459"), importer.command?.toList())

            verify { tag.setField(FieldKey.TITLE, "Father of God") }
            verify { tag.setField(FieldKey.ALBUM, "Ferdinand") }
            verify { tag.setField(FieldKey.TRACK, "1") }
            verify { tag.setField(FieldKey.DISC_NO, "1") }
            verify { tag.setField(FieldKey.TRACK_TOTAL, "27") }
            verify { tag.setField(FieldKey.YEAR, "2018-02-16") }
            verify { tag.setField(FieldKey.ALBUM_ARTIST, "Left Boy") }
            verify { audioFile.commit() }

            assertTrue(importer.log.contains("Track 'Father of God' (86150474): not licensed in DE, using Tidal track 86866459 from album 'Ferdinand' (86866458)"))
            assertTrue(importer.log.contains("Track 'Second' (86150475): not licensed in DE and no licensed copy found, skipping it"))
            assertTrue(importer.log.contains("Import result: 1 files downloaded (0 of 2 tracks streamable in DE, 1 replaced by licensed copies, 1 without a licensed copy)"))
        }

    @Test
    fun `nothing is downloaded when no track is licensed and no copy exists`() = runBlocking {
        val catalog = FakeTidalCatalog(availability = mapOf("86150474" to false))

        val importer = RegionImporter(indexer, storageService, emptyList(), catalog)
        val result = importer.run(listOf("https://tidal.com/track/86150474"))

        assertNull(importer.command)
        assertEquals(0, result.exitCode)
        assertTrue(importer.log.contains("Import result: no files downloaded (0 of 1 tracks streamable in DE, 1 without a licensed copy)"))
    }

    @Test
    fun `without a session the tracks are downloaded as they are and an empty download is explained`() = runBlocking {
        val importer = RegionImporter(
            indexer,
            storageService,
            emptyList(),
            null,
            "Can't stream Father of God (86150474)\nTotal downloads: 0"
        )

        importer.run(listOf("https://tidal.com/track/86150474"))
        val log = importer.log

        assertTrue(log.contains("Streamability check skipped: no Tidal session of test available"))
        assertTrue(log.contains("Import result: no files downloaded (test could not stream 1 tracks)"))
    }

    companion object {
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
