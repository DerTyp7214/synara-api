package dev.dertyp.services

import dev.dertyp.DbDialect
import dev.dertyp.TestDatabase
import dev.dertyp.core.ChangeNotifier
import dev.dertyp.data.StatsRange
import dev.dertyp.data.TopOrder
import dev.dertyp.db.*
import dev.dertyp.plugins.HookBus
import dev.dertyp.services.sync.ListenBrainzService
import dev.dertyp.testing.*
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.koin.test.KoinTest
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.*

class ListeningStatsSongGroupsTest : KoinTest {
    private lateinit var database: Database
    private lateinit var service: ListeningStatsService

    private val nowUtc: ZonedDateTime = ZonedDateTime.of(2025, 6, 15, 12, 0, 0, 0, ZoneOffset.UTC)
    private val nowMs = nowUtc.toInstant().toEpochMilli()

    private fun setup(dialect: DbDialect) {
        startKoin {
            modules(module {
                single<HookBus> { mockk(relaxed = true) }
                single { mockk<SongService>() }
                single { ListenService() }
                single { mockk<ChangeNotifier>(relaxed = true) }
                single { mockk<ListenBrainzService>(relaxed = true) }
            })
        }
        database = TestDatabase.connect(
            dialect, "listening_stats_song_groups_test",
            UserTable,
            ImageTable,
            AlbumTable,
            ArtistTable,
            AlbumArtistTable,
            ArtistAliasTable,
            SongTable, SongVariantTable,
            SongArtistTable,
            MBArtistTable,
            MBRecordingTable,
            MBRecordingArtistCreditTable,
            MBReleaseGroupTable,
            MBReleaseGroupCoverTable,
            MBReleaseTable,
            MBRecordingIsrcTable,
            SongMusicBrainzTable,
            AlbumMusicBrainzTable,
            ArtistMusicBrainzTable,
            ListenBrainzUserTable,
            UserListenBrainzLinkTable,
            ListenTable,
            ListenShareTable,
            ListenLinkTable,
            ListenSongRedirectTable,
        )
        service = ListeningStatsService()
    }

    @AfterEach
    fun tearDown() {
        stopKoin()
        TestDatabase.cleanUp()
    }

    private fun at(daysAgo: Long, hour: Int = 12): Long =
        nowUtc.minusDays(daysAgo).withHour(hour).toInstant().toEpochMilli()

    private fun epochMs(year: Int, month: Int, day: Int): Long =
        ZonedDateTime.of(year, month, day, 12, 0, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli()

    private fun insertListen(at: Long, userId: UUID, songId: UUID, playedMs: Long = 240_000) {
        ListenTable.insert {
            it[ListenTable.userId] = userId
            it[ListenTable.songId] = songId
            it[listenedAt] = at
            it[listenSource] = ListenSource.LOCAL
            it[msPlayed] = playedMs
        }
    }

    private fun listens(userId: UUID, songId: UUID, firstDaysAgo: Long, count: Int, playedMs: Long = 240_000) {
        repeat(count) { insertListen(at(firstDaysAgo + it), userId, songId, playedMs) }
    }

    private suspend fun stats(
        userId: UUID,
        range: StatsRange = StatsRange.ALL_TIME,
        topOrder: TopOrder = TopOrder.LISTEN_COUNT,
    ) = service.stats(userId, range, "UTC", 10, topOrder, nowMs)

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `songs sharing an ISRC form one entry with summed counts and their own counts as versions`(dialect: DbDialect): Unit =
        runBlocking {
            setup(dialect)
            val user = transaction(database) { insertUser() }
            val (single, albumTrack, other) = transaction(database) {
                val artist = insertArtist("Artist")
                val singleAlbum = insertAlbum("Single")
                val fullAlbum = insertAlbum("Full Album")
                val single = insertSong(singleAlbum, "Hit", 240_000, "USABC2500001")
                val albumTrack = insertSong(fullAlbum, "Hit", 240_000, "USABC2500001")
                val other = insertSong(fullAlbum, "Other", 240_000)
                listOf(single, albumTrack, other).forEach { linkSongArtist(it, artist) }
                listens(user, single, 1, 3, playedMs = 150_000)
                listens(user, albumTrack, 10, 2, playedMs = 240_000)
                listens(user, other, 20, 4, playedMs = 130_000)
                Triple(single, albumTrack, other)
            }

            val byCount = stats(user)

            assertEquals(listOf(single, other), byCount.topSongs.map { it.songId })
            val group = byCount.topSongs.first()
            assertEquals(5L, group.listenCount)
            assertEquals(930_000L, group.listenedMs)
            assertEquals(
                listOf(Triple(single, 3L, 450_000L), Triple(albumTrack, 2L, 480_000L)),
                group.versions.map { Triple(it.songId, it.listenCount, it.listenedMs) },
            )
            assertTrue(group.versions.all { it.versions.isEmpty() })
            assertEquals("Single", group.albumName)
            assertTrue(byCount.topSongs[1].versions.isEmpty())
            assertEquals(4L, byCount.topSongs[1].listenCount)

            assertEquals(2, byCount.uniqueSongs)
            assertEquals(listOf("Artist" to 9L), byCount.topArtists.map { it.name to it.listenCount })
            assertEquals(
                setOf("Single" to 3L, "Full Album" to 6L),
                byCount.topAlbums.map { it.name to it.listenCount }.toSet(),
            )

            val byTime = stats(user, topOrder = TopOrder.LISTENED_MS)
            val timeGroup = byTime.topSongs.first()
            assertEquals(albumTrack, timeGroup.songId)
            assertEquals("Full Album", timeGroup.albumName)
            assertEquals(5L, timeGroup.listenCount)
            assertEquals(930_000L, timeGroup.listenedMs)
            assertEquals(listOf(albumTrack, single), timeGroup.versions.map { it.songId })
            assertEquals(other, byTime.topSongs[1].songId)
        }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `ISRCs group regardless of case and songs without a shared ISRC stay single`(dialect: DbDialect): Unit =
        runBlocking {
            setup(dialect)
            val user = transaction(database) { insertUser() }
            val (upper, lower, unique, noIsrc) = transaction(database) {
                val album = insertAlbum()
                val upper = insertSong(album, "Upper", 240_000, "GBXYZ2400001")
                val lower = insertSong(album, "Lower", 240_000, " gbxyz2400001 ")
                val unique = insertSong(album, "Unique", 240_000, "GBXYZ2400002")
                val noIsrc = insertSong(album, "None", 240_000)
                listens(user, upper, 1, 4)
                listens(user, lower, 10, 3)
                listens(user, unique, 20, 2)
                listens(user, noIsrc, 30, 1)
                listOf(upper, lower, unique, noIsrc)
            }

            val result = stats(user)

            assertEquals(listOf(upper, unique, noIsrc), result.topSongs.map { it.songId })
            assertEquals(listOf(7L, 2L, 1L), result.topSongs.map { it.listenCount })
            assertEquals(listOf(upper, lower), result.topSongs[0].versions.map { it.songId })
            assertTrue(result.topSongs[1].versions.isEmpty())
            assertTrue(result.topSongs[2].versions.isEmpty())
            assertEquals(3, result.uniqueSongs)
        }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a group whose older member predates the range is not a discovery`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val user = transaction(database) { insertUser() }
        val ids = transaction(database) {
            val album = insertAlbum()
            val older = insertSong(album, "Older", 240_000, "DEAAA2400001")
            val newer = insertSong(album, "Newer", 240_000, "DEAAA2400001")
            val fresh = insertSong(album, "Fresh", 240_000)
            val firstPair = insertSong(album, "First", 240_000, "DEAAA2400002")
            val secondPair = insertSong(album, "Second", 240_000, "DEAAA2400002")
            insertListen(epochMs(2025, 1, 10), user, older)
            insertListen(at(1), user, newer)
            insertListen(at(2), user, fresh)
            insertListen(at(3), user, firstPair)
            insertListen(at(4), user, firstPair)
            insertListen(at(5), user, secondPair)
            listOf(older, newer, fresh, firstPair, secondPair)
        }
        val (_, newer, fresh, firstPair, secondPair) = ids

        val result = stats(user, StatsRange.MONTH)

        assertEquals(2, result.discoveries.discoveredSongCount)
        assertEquals(listOf(firstPair, fresh), result.discoveries.songs.map { it.songId })
        val pair = result.discoveries.songs.first()
        assertEquals(3L, pair.listenCount)
        assertEquals(at(5), pair.firstListenedAt)
        assertEquals(
            listOf(firstPair to at(4), secondPair to at(5)),
            pair.versions.map { it.songId to it.firstListenedAt },
        )
        assertEquals(at(2), result.discoveries.songs[1].firstListenedAt)

        val inRangeGroup = result.topSongs.single { it.songId == newer }
        assertEquals(1L, inRangeGroup.listenCount)
        assertTrue(inRangeGroup.versions.isEmpty())
        assertEquals(3, result.uniqueSongs)
    }
}
