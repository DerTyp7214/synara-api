package dev.dertyp.services

import dev.dertyp.DbDialect
import dev.dertyp.TestDatabase
import dev.dertyp.audio.SynaraIdTag
import dev.dertyp.configureTagOptions
import dev.dertyp.data.AudioInfo
import dev.dertyp.data.InsertableAlbum
import dev.dertyp.data.InsertableSong
import dev.dertyp.db.*
import dev.dertyp.plugins.PluginManager
import dev.dertyp.services.metadata.CachedMusicBrainzService
import dev.dertyp.services.metadata.MusicBrainzCacheService
import dev.dertyp.services.metadata.MusicBrainzService
import dev.dertyp.testing.entityChangeTables
import dev.dertyp.testing.entityEventsModule
import dev.dertyp.testing.noLyricsCandidates
import io.ktor.server.application.ApplicationEnvironment
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.bytedeco.ffmpeg.global.avcodec
import org.bytedeco.ffmpeg.global.avutil
import org.bytedeco.javacv.FFmpegFrameRecorder
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.koin.test.KoinTest
import java.io.File
import java.nio.ShortBuffer
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.time.Duration.Companion.minutes

class SongSynaraIdTest : KoinTest {
    @TempDir
    lateinit var directory: File

    private lateinit var database: Database
    private val artistService = mockk<ArtistService>(relaxed = true)
    private val albumService = mockk<AlbumService>(relaxed = true)
    private val imageService = mockk<ImageService>(relaxed = true)
    private val artistId = UUID.randomUUID()
    private val albumId = UUID.randomUUID()

    private val allTables = arrayOf(
        *entityChangeTables,
        ArtistTable, AlbumTable, SongTable, SongVariantTable, SongTitleTagTable, AlbumTitleTagTable, SongArtistTable,
        SongMusicBrainzTable, SongAudioDataTable, ImageTable, GenreTable,
        UserTable, AlbumMusicBrainzTable, ArtistMusicBrainzTable,
        ArtistAliasTable, ArtistMemberTable, AlbumArtistTable,
        PlaylistTable, UserSongTable, UserPlaylistTable,
        SongGenreTable, ArtistGenreTable, AlbumGenreTable,
        PlaylistSongTable, UserPlaylistSongTable, UserPlaylistShareTable,
        SyncedLyricsTable, ImageMetadataTable, RecentReleaseTable,
        FollowedArtistTable, TranscodedSongTable, CustomMigrationTable,
        ScheduledTaskLogTable, ArtistSplitAliasTable, SyncServiceTable,
        SongProviderTable,
        CollectionTable, CollectionSongTable, CollectionAlbumTable, CollectionArtistTable, CollectionPlaylistTable,
        *allMusicBrainzTables
    )

    private fun setup(dialect: DbDialect) {
        configureTagOptions()
        database = TestDatabase.connect(dialect, "song_synara_id", *allTables)

        startKoin {
            modules(module {
                includes(entityEventsModule())
                single { mockk<ApplicationEnvironment>(relaxed = true) }
                single { mockk<MusicBrainzService>(relaxed = true) }
                single { mockk<CachedMusicBrainzService>(relaxed = true) }
                single { mockk<MusicBrainzCacheService>(relaxed = true) }
                single { artistService }
                single { albumService }
                single { mockk<GenreService>(relaxed = true) }
                single { imageService }
                single { mockk<PluginManager>(relaxed = true) }
                single { LibraryMergeService() }
                single { SongService() }
                single { SynaraIdService() }
                single { LibraryFileDeleter() }
                single { mockk<RedisSearchService>(relaxed = true) }
                single { noLyricsCandidates() }
            })
        }

        transaction(database) {
            ArtistTable.insert {
                it[id] = artistId
                it[name] = "Test Artist"
            }
            AlbumTable.insert {
                it[id] = albumId
                it[name] = "Test Album"
            }
        }

        coEvery { artistService.getOrBulkCreate(any()) } answers {
            firstArg<List<String>>().associateWith { listOf(artistId) }
        }
        coEvery { albumService.getOrBulkCreate(any(), any()) } answers {
            firstArg<List<InsertableAlbum>>().associateWith { albumId }
        }
    }

    @AfterEach
    fun tearDown() {
        stopKoin()
        TestDatabase.cleanUp()
    }

    private fun flac(name: String): File {
        val file = File(directory, "$name.flac")
        val recorder = FFmpegFrameRecorder(file.absolutePath, 2).apply {
            audioCodec = avcodec.AV_CODEC_ID_FLAC
            format = "flac"
            sampleFormat = avutil.AV_SAMPLE_FMT_S16
            sampleRate = 44100
            start()
        }
        recorder.recordSamples(44100, 2, ShortBuffer.allocate(4410 * 2))
        recorder.stop()
        recorder.release()
        return file
    }

    private fun insertable(file: File, title: String) = InsertableSong(
        title = title,
        artists = listOf("Test Artist"),
        album = InsertableAlbum(name = "Test Album", artists = listOf("Test Artist")),
        path = file.absolutePath,
        duration = 3.minutes.inWholeMilliseconds,
        explicit = false,
        audio = AudioInfo("flac", 44100, 16, 1000, file.length(), 2)
    )

    private fun songIds(): Map<String, UUID> = transaction(database) {
        SongTable.selectAll().associate { it[SongTable.filePath] to it[SongTable.id].value }
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a file with a known id is indexed into an empty library under that id`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val file = flac("kept")
        val id = UUID.randomUUID()
        SynaraIdTag.write(file, id)

        val result = SongService().createBatch(listOf(insertable(file, "Kept Song")))

        assertEquals(setOf(id), result.keys)
        assertEquals(mapOf(file.absolutePath to id), songIds())
        assertEquals(id, SynaraIdTag.read(file))
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a file without an id gets the id of its new song written`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val file = flac("untagged")

        SongService().createBatch(listOf(insertable(file, "Untagged Song")))

        val id = songIds().getValue(file.absolutePath)
        assertEquals(id, SynaraIdTag.read(file))
        val storedSize = transaction(database) { SongTable.selectAll().single()[SongTable.fileSize] }
        assertEquals(file.length(), storedSize)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `an id already used by another song is replaced by a fresh one`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val original = flac("original")
        val id = UUID.randomUUID()
        SynaraIdTag.write(original, id)
        SongService().createBatch(listOf(insertable(original, "Original Song")))

        val copy = File(directory, "copy.flac")
        original.copyTo(copy)
        SongService().createBatch(listOf(insertable(copy, "Copied Song")))

        val ids = songIds()
        assertEquals(id, ids.getValue(original.absolutePath))
        val copyId = ids.getValue(copy.absolutePath)
        assertNotEquals(id, copyId)
        assertEquals(copyId, SynaraIdTag.read(copy))
        assertEquals(id, SynaraIdTag.read(original))
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `two new files with the same id in one batch keep it only once`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val first = flac("first")
        val second = flac("second")
        val id = UUID.randomUUID()
        SynaraIdTag.write(first, id)
        SynaraIdTag.write(second, id)

        SongService().createBatch(listOf(insertable(first, "First Song"), insertable(second, "Second Song")))

        val ids = songIds()
        assertEquals(2, ids.size)
        assertEquals(1, ids.values.count { it == id })
        ids.forEach { (path, songId) -> assertEquals(songId, SynaraIdTag.read(File(path))) }
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `the backfill writes the song id into an untagged file and skips it on the next run`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val file = flac("existing")
        val songId = UUID.randomUUID()
        val originalSize = file.length()
        transaction(database) {
            SongTable.insert {
                it[id] = songId
                it[title] = "Existing Song"
                it[SongTable.albumId] = this@SongSynaraIdTest.albumId
                it[filePath] = file.absolutePath
                it[fileSize] = originalSize
            }
        }
        val service = SynaraIdService()

        val targets = service.targets()
        assertEquals(listOf(SynaraIdTarget(songId, file.absolutePath, atmos = false)), targets)
        assertEquals(true, service.tag(targets.single()))
        assertEquals(songId, SynaraIdTag.read(file))
        val storedSize = transaction(database) { SongTable.selectAll().single()[SongTable.fileSize] }
        assertEquals(file.length(), storedSize)

        assertEquals(false, service.tag(service.targets().single()))
    }
}
