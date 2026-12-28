package dev.dertyp.services.import.tidal

import dev.dertyp.ApiClient
import dev.dertyp.PlatformUUID
import dev.dertyp.audio.AudioConfig
import dev.dertyp.configureTagOptions
import dev.dertyp.core.process.ExternalTool
import dev.dertyp.data.InsertableSong
import dev.dertyp.data.MusicBrainzArtistCredit
import dev.dertyp.data.MusicBrainzMedia
import dev.dertyp.data.MusicBrainzRecording
import dev.dertyp.data.MusicBrainzRelease
import dev.dertyp.data.MusicBrainzTrack
import dev.dertyp.plugins.IServerStorageService
import dev.dertyp.plugins.PluginContext
import dev.dertyp.plugins.originalUrl
import dev.dertyp.plugins.setOriginalUrl
import dev.dertyp.services.ILrcLibService
import dev.dertyp.services.ImageService
import dev.dertyp.services.SongService
import dev.dertyp.services.UserPlaylistService
import dev.dertyp.services.import.*
import dev.dertyp.services.import.FakeTidalCatalog.Companion.track
import dev.dertyp.services.metadata.IMetadataService
import dev.dertyp.services.metadata.IMusicBrainzService
import dev.dertyp.services.metadata.MetadataService
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationEnvironment
import io.mockk.*
import kotlinx.coroutines.runBlocking
import org.bytedeco.ffmpeg.global.avcodec
import org.bytedeco.ffmpeg.global.avutil
import org.bytedeco.javacv.FFmpegFrameRecorder
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import java.nio.ShortBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import java.util.UUID
import kotlin.io.path.absolutePathString
import kotlin.io.path.exists
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Licensed copies of blocked tracks, run through the real tagging of [TidalBaseImporter] and the real
 * [TidalIndexer] on FLAC files: what reaches `songLibrary.createBatch` must be the original track on the
 * original album, whatever release the copy was downloaded from.
 */
class TidalSubstituteIndexTest {
    private val storageService = mockk<IServerStorageService>(relaxed = true)
    private val musicBrainzService = mockk<IMusicBrainzService>(relaxed = true)
    private val tidalService = mockk<MetadataService>(relaxed = true)
    private val songService = mockk<SongService>(relaxed = true)
    private val context = mockk<PluginContext>(relaxed = true)
    private val inserted = mutableListOf<InsertableSong>()
    private lateinit var indexer: TidalIndexer

    @TempDir
    lateinit var tempDir: Path

    /** Runs the tagging step on [files] as if the download tool had just written them, then indexes them. */
    private inner class Importer(private val files: List<Path>, private val catalog: TidalAccountCatalog) :
        TidalBaseImporter(indexer, storageService) {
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

        override suspend fun accountCatalog(log: suspend (String) -> Unit): TidalAccountCatalog = catalog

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
            this@TidalSubstituteIndexTest.indexer.start(paths, emptyList(), null) { }
            return Pair(ProcessExecutionResult(0, "", ""), paths)
        }

        suspend fun run(urls: List<String>) = importContent(urls, 1, { true }, null, null) { log += it }
    }

    @BeforeEach
    fun setup() {
        configureTagOptions()
        startKoin {
            modules(module {
                single { songService }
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
        every { response.status } returns HttpStatusCode.NotFound
        coEvery { ApiClient.queueInstance.enqueue(any(), any(), any()) } returns response
        every { MetadataService.getMetadataService(IMetadataService.MetadataType.tidal, any()) } returns tidalService

        every { storageService.forImporter(any()) } returns mockk(relaxed = true) {
            every { tracksPath } returns tempDir.toString()
        }
        every { context.storageService.forImporter(any()) } returns mockk(relaxed = true) {
            every { tracksPath } returns tempDir.toString()
        }
        coEvery { context.metadataService.getAlbumsByIds(any(), any()) } returns emptyList()
        coEvery { context.songLibrary.createBatch(any()) } answers {
            inserted += firstArg<List<InsertableSong>>()
            emptyMap()
        }
        coEvery { songService.existingFilePaths(any()) } returns emptySet()
        coEvery { songService.byOriginalUrls(any(), any()) } returns emptyMap()
        coEvery { musicBrainzService.searchRelease(any(), any()) } returns null
        coEvery { musicBrainzService.searchReleaseByBarcode(any(), any()) } returns null
        coEvery { musicBrainzService.searchRecording(any(), any()) } returns null

        indexer = TidalIndexer(context)
    }

    @AfterEach
    fun tearDown() {
        clearMocks(MetadataService.Companion, ApiClient)
        stopKoin()
    }

    /** A FLAC file tagged the way the download tool tags the track it downloaded. */
    private fun download(
        albumId: Long,
        fileName: String,
        title: String,
        artist: String,
        album: String,
        trackNumber: Int,
        isrc: String,
        recordingId: UUID? = null,
    ): Path {
        val file = tempDir.resolve(albumId.toString()).resolve("$fileName.flac")
        Files.createDirectories(file.parent)
        val recorder = FFmpegFrameRecorder(file.absolutePathString(), 2).apply {
            audioCodec = avcodec.AV_CODEC_ID_FLAC
            format = "flac"
            sampleFormat = avutil.AV_SAMPLE_FMT_S16
            sampleRate = 44100
            start()
        }
        recorder.recordSamples(44100, 2, ShortBuffer.allocate(4410 * 2))
        recorder.stop()
        recorder.release()

        val audioFile = AudioFileIO.read(file.toFile())
        val tag = audioFile.tagOrCreateAndSetDefault
        tag.setField(FieldKey.TITLE, title)
        tag.setField(FieldKey.ARTIST, artist)
        tag.setField(FieldKey.ALBUM, album)
        tag.setField(FieldKey.ALBUM_ARTIST, artist)
        tag.setField(FieldKey.TRACK, trackNumber.toString())
        tag.setField(FieldKey.DISC_NO, "1")
        tag.setField(FieldKey.ISRC, isrc)
        tag.setField(FieldKey.YEAR, "2009")
        recordingId?.let { tag.setField(FieldKey.MUSICBRAINZ_TRACK_ID, it.toString()) }
        audioFile.setOriginalUrl("https://tidal.com/browse/track/$fileName".substringBefore(" "))
        audioFile.commit()
        return file
    }

    private fun tidalTrack(id: String, title: String, isrc: String, albumId: String, albumTitle: String, artist: String) =
        IMetadataService.Track(
            id = id,
            title = title,
            artists = listOf(artist),
            duration = 240.seconds,
            images = emptyList(),
            albumId = albumId,
            albumTitle = albumTitle,
            isrc = isrc
        )

    private fun mbTrack(position: Int, title: String, recording: UUID, isrc: String? = null) = MusicBrainzTrack(
        id = UUID.randomUUID(),
        position = position,
        title = title,
        recording = MusicBrainzRecording(id = recording, title = title, isrcs = listOfNotNull(isrc))
    )

    private fun song(fileTidalId: String) = inserted.single { it.path.substringAfterLast('/').startsWith(fileTidalId) }

    @Test
    fun `licensed copies from another release are filed on the original album with its positions and recordings`() =
        runBlocking {
            val manson = "Marilyn Manson"
            val deluxe = "The High End of Low (Deluxe)"
            val germany = "Arma-goddamn-motherfuckin-geddon (Germany Version)"
            val barcode = "0602527012346"
            val devourRecording = UUID.randomUUID()
            val armaRecording = UUID.randomUUID()
            val remixRecording = UUID.randomUUID()
            val copyGuess = UUID.fromString("e9bd289e-a120-4a6f-8c4f-a62c90c08b27")

            coEvery { tidalService.getTrackById("35752941", any()) } returns
                tidalTrack("35752941", "Devour", "USUM70900001", "35752940", deluxe, manson)
            coEvery { tidalService.getTrackById("35752945", any()) } returns
                tidalTrack("35752945", "Arma-goddamn-motherfuckin-geddon", "USUM70900005", "35752940", deluxe, manson)
            coEvery { tidalService.getTrackById("35752956", any()) } returns
                tidalTrack(
                    "35752956", "Arma-Goddamn-Motherfuckin-Geddon (Teddybears remix)", "USUM70900016",
                    "35752940", deluxe, manson
                )
            coEvery { tidalService.getAlbumsByIds(listOf("35752940"), any()) } returns listOf(
                IMetadataService.Album(
                    id = "35752940", title = deluxe, artists = listOf(manson), trackCount = 21,
                    releaseDate = LocalDate.of(2009, 5, 20), barcode = barcode
                )
            )

            val release = MusicBrainzRelease(
                id = UUID.randomUUID(),
                title = deluxe,
                date = "2009-05-20",
                barcode = barcode,
                artistCredit = listOf(MusicBrainzArtistCredit(name = manson)),
                media = listOf(
                    MusicBrainzMedia(
                        trackCount = 15,
                        tracks = (1..15).map { position ->
                            when (position) {
                                1 -> mbTrack(1, "Devour", devourRecording, "USUM70900001")
                                5 -> mbTrack(5, "Arma\u2010goddamn\u2010motherfuckin\u2010geddon", armaRecording, "USUM70900005")
                                else -> mbTrack(position, "Track $position", UUID.randomUUID())
                            }
                        }
                    ),
                    MusicBrainzMedia(
                        trackCount = 6,
                        tracks = (1..6).map { position ->
                            if (position == 1) {
                                mbTrack(1, "Arma\u2010Goddamn\u2010Motherfuckin\u2010Geddon (Teddybears remix)", remixRecording, "USUM70900016")
                            } else mbTrack(position, "Bonus $position", UUID.randomUUID())
                        }
                    ),
                ),
            )
            coEvery { musicBrainzService.searchReleaseByBarcode(barcode, any()) } returns release
            coEvery { musicBrainzService.getRelease(release.id) } returns release

            val catalog = FakeTidalCatalog(
                availability = mapOf("35752941" to true, "35752945" to false, "35752956" to false),
                albums = mapOf(
                    "35752940" to listOf(
                        track(35752945, "Arma-goddamn-motherfuckin-geddon", false, 35752940, deluxe, trackNumber = 5, volumeNumber = 1),
                        track(35752956, "Arma-Goddamn-Motherfuckin-Geddon (Teddybears remix)", false, 35752940, deluxe, trackNumber = 1, volumeNumber = 2),
                    )
                ),
                byIsrc = mapOf(
                    "USUM70900005" to listOf(
                        track(2834679, "Arma-goddamn-motherfuckin-geddon", true, 2834678, germany, "USUM70900005", 240, manson),
                    ),
                    "USUM70900016" to listOf(
                        track(2834680, "Arma-Goddamn-Motherfuckin-Geddon (Teddybears remix)", true, 2834678, germany, "USUM70900016", 240, manson),
                    ),
                ),
            )

            val files = listOf(
                download(35752940, "35752941", "Devour", manson, deluxe, 1, "USUM70900001"),
                download(2834678, "2834679 (Explicit)", "Arma-goddamn-motherfuckin-geddon", manson, germany, 1, "USUM70900005"),
                download(
                    2834678, "2834680", "Arma-Goddamn-Motherfuckin-Geddon (Teddybears remix)", manson, germany, 2,
                    "USUM70900016", recordingId = copyGuess
                ),
            )

            val importer = Importer(files, catalog)
            importer.run(
                listOf("https://tidal.com/track/35752941", "https://tidal.com/track/35752945", "https://tidal.com/track/35752956")
            )

            assertEquals(
                listOf("test-dl", "https://tidal.com/track/35752941", "https://tidal.com/track/2834679", "https://tidal.com/track/2834680"),
                importer.command?.toList()
            )
            assertEquals(3, inserted.size)

            val devour = song("35752941")
            val arma = song("35752945")
            val remix = song("35752956")

            assertEquals(setOf("tidal:35752940"), inserted.map { it.album.originalId }.toSet())
            assertEquals(1, inserted.map { it.album }.distinct().size, "all three tracks are on one album")
            assertFalse(arma.album.name.contains("Germany"), arma.album.name)
            assertEquals(devour.album.name, arma.album.name)
            assertEquals(barcode, arma.album.barcode)
            assertEquals(release.id, arma.album.musicBrainzId)

            assertEquals(1 to 1, devour.trackNumber to devour.discNumber)
            assertEquals(5 to 1, arma.trackNumber to arma.discNumber)
            assertEquals(1 to 2, remix.trackNumber to remix.discNumber)

            assertEquals(devourRecording, devour.musicBrainzId)
            assertEquals(armaRecording, arma.musicBrainzId)
            assertEquals(remixRecording, remix.musicBrainzId)

            assertEquals("https://tidal.com/track/35752945", arma.originalUrl)
            assertEquals("https://tidal.com/track/35752956", remix.originalUrl)
            assertEquals(tempDir.resolve("35752940/35752945 (Explicit).flac").absolutePathString(), arma.path)
            assertEquals(tempDir.resolve("35752940/35752956.flac").absolutePathString(), remix.path)
            assertFalse(tempDir.resolve("2834678/2834679 (Explicit).flac").exists(), "the copy is moved, not left behind")

            assertTrue(importer.log.any { it.contains("(track 1/21, disc 2 of ") }, importer.log.joinToString("\n"))
        }

    /** The track id of the licensed copy of [id] on the DE edition 86866458. */
    private fun copyOf(id: Long) = id + 716_000

    private fun ferdinandCatalog(vararg blocked: Pair<Long, Int>) = FakeTidalCatalog(
        availability = (listOf("86150476" to true) + blocked.map { (id, _) -> id.toString() to false }).toMap(),
        albums = mapOf(
            "86150473" to blocked.map { (id, position) ->
                track(id, "Song $position", false, 86150473, "Ferdinand", trackNumber = position, volumeNumber = 1)
            }
        ),
        byIsrc = blocked.associate { (id, position) ->
            "DEA62180020$position" to listOf(
                track(copyOf(id), "Song $position", true, 86866458, "Ferdinand", "DEA62180020$position", 240, "Left Boy")
            )
        },
    )

    @Test
    fun `an album whose tracks all come from another edition keeps the original album id, later imports join it`() =
        runBlocking {
            val leftBoy = "Left Boy"
            listOf("86150474" to 1, "86150475" to 2, "86150476" to 3).forEach { (id, position) ->
                coEvery { tidalService.getTrackById(id, any()) } returns
                    tidalTrack(id, "Song $position", "DEA62180020$position", "86150473", "Ferdinand", leftBoy)
            }
            coEvery { tidalService.getAlbumsByIds(listOf("86150473"), any()) } returns listOf(
                IMetadataService.Album(
                    id = "86150473", title = "Ferdinand", artists = listOf(leftBoy), trackCount = 27,
                    releaseDate = LocalDate.of(2018, 2, 16), barcode = "0602527987651"
                )
            )

            val copies = listOf(86150474L to 1, 86150475L to 2)
            val files = copies.map { (id, position) ->
                download(86866458, copyOf(id).toString(), "Song $position", leftBoy, "Ferdinand", position, "DEA62180020$position")
            }
            Importer(files, ferdinandCatalog(*copies.toTypedArray()))
                .run(listOf("https://tidal.com/track/86150474", "https://tidal.com/track/86150475"))

            assertEquals(2, inserted.size)
            assertEquals(setOf("tidal:86150473"), inserted.map { it.album.originalId }.toSet())
            assertEquals(listOf(1, 2), inserted.map { it.trackNumber }.sorted())
            assertEquals(
                setOf("https://tidal.com/track/86150474", "https://tidal.com/track/86150475"),
                inserted.map { it.originalUrl }.toSet()
            )
            assertTrue(inserted.all { Path.of(it.path).parent == tempDir.resolve("86150473") })
            val firstRun = inserted.first().album
            inserted.clear()

            // A later run with a track that is streamable as it is: same album identity.
            val later = download(86150473, "86150476", "Song 3", leftBoy, "Ferdinand", 3, "DEA621800203")
            Importer(listOf(later), ferdinandCatalog()).run(listOf("https://tidal.com/track/86150476"))

            assertEquals(firstRun.originalId, inserted.single().album.originalId)
        }

    @Test
    fun `a downloaded copy that already is a library song stays in place and the original gets its own file`() =
        runBlocking {
            coEvery { tidalService.getTrackById("86150474", any()) } returns
                tidalTrack("86150474", "Song 1", "DEA621800201", "86150473", "Ferdinand", "Left Boy")
            coEvery { tidalService.getAlbumsByIds(listOf("86150473"), any()) } returns listOf(
                IMetadataService.Album(id = "86150473", title = "Ferdinand", artists = listOf("Left Boy"), trackCount = 27)
            )
            val copy = download(86866458, copyOf(86150474).toString(), "Song 1", "Left Boy", "Ferdinand", 1, "DEA621800201")
            coEvery { songService.existingFilePaths(any()) } returns setOf(copy.absolutePathString())

            Importer(listOf(copy), ferdinandCatalog(86150474L to 1)).run(listOf("https://tidal.com/track/86150474"))

            val original = tempDir.resolve("86150473/86150474.flac")
            assertTrue(copy.exists(), "the library song's file is kept")
            assertTrue(original.exists())
            assertEquals(original.absolutePathString(), inserted.single().path)
            assertEquals("https://tidal.com/browse/track/${copyOf(86150474)}", AudioFileIO.read(copy.toFile()).originalUrl)
            assertEquals("tidal:86150473", inserted.single().album.originalId)
        }

    companion object {
        @BeforeAll
        @JvmStatic
        fun mockGlobals() {
            mockkObject(MetadataService.Companion, ApiClient)
        }

        @AfterAll
        @JvmStatic
        fun unmockGlobals() {
            unmockkObject(MetadataService.Companion, ApiClient)
        }
    }
}
