package dev.dertyp.services

import dev.dertyp.DbDialect
import dev.dertyp.TestDatabase
import dev.dertyp.core.ChangeNotifier
import dev.dertyp.data.LinkUnmatchedTrackRequest
import dev.dertyp.data.LinkedListenGroupKey
import dev.dertyp.data.ListenGroupSource
import dev.dertyp.data.StatsRange
import dev.dertyp.data.TopOrder
import dev.dertyp.db.*
import dev.dertyp.plugins.HookBus
import dev.dertyp.services.sync.ListenBrainzService
import dev.dertyp.testing.*
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.koin.test.KoinTest
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.*

class ListeningStatsServiceTest : KoinTest {
    private lateinit var database: Database
    private lateinit var service: ListeningStatsService
    private val listenBrainzService = mockk<ListenBrainzService>(relaxed = true)

    private val nowUtc: ZonedDateTime = ZonedDateTime.of(2025, 6, 15, 12, 0, 0, 0, ZoneOffset.UTC)
    private val nowMs = nowUtc.toInstant().toEpochMilli()

    private fun setup(dialect: DbDialect) {
        startKoin {
            modules(module {
                single<HookBus> { mockk(relaxed = true) }
                single { mockk<SongService>() }
                single { ListenService() }
                single { mockk<ChangeNotifier>(relaxed = true) }
                single { listenBrainzService }
            })
        }
        database = TestDatabase.connect(
            dialect, "listening_stats_test",
            UserTable,
            ImageTable,
            AlbumTable,
            ArtistTable,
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

    private fun at(daysAgo: Long, hour: Int = 12, minute: Int = 0): Long =
        nowUtc.minusDays(daysAgo).withHour(hour).withMinute(minute).toInstant().toEpochMilli()

    private fun epochMs(year: Int, month: Int, day: Int, hour: Int = 0): Long =
        ZonedDateTime.of(year, month, day, hour, 0, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli()

    private fun insertListen(
        at: Long,
        userId: UUID? = null,
        lbUserId: UUID? = null,
        songId: UUID? = null,
        recordingMbid: UUID? = null,
        recordingMsid: UUID? = null,
        releaseMbid: UUID? = null,
        isrcs: String? = null,
        artistMbids: String? = null,
        trackName: String? = null,
        artistName: String? = null,
        releaseName: String? = null,
        playedMs: Long? = null,
    ) {
        ListenTable.insert {
            it[ListenTable.userId] = userId
            it[listenBrainzUserId] = lbUserId
            it[ListenTable.songId] = songId
            it[ListenTable.recordingMbid] = recordingMbid
            it[ListenTable.recordingMsid] = recordingMsid
            it[ListenTable.releaseMbid] = releaseMbid
            it[ListenTable.isrcs] = isrcs
            it[ListenTable.artistMbids] = artistMbids
            it[ListenTable.trackName] = trackName
            it[ListenTable.artistName] = artistName
            it[ListenTable.releaseName] = releaseName
            it[listenedAt] = at
            it[listenSource] = if (lbUserId != null) ListenSource.LISTENBRAINZ else ListenSource.LOCAL
            it[msPlayed] = playedMs
        }
    }

    private suspend fun stats(
        userId: UUID,
        range: StatsRange = StatsRange.ALL_TIME,
        timezone: String = "UTC",
        topLimit: Int = 10,
        topOrder: TopOrder = TopOrder.LISTEN_COUNT,
    ) = service.stats(userId, range, timezone, topLimit, topOrder, nowMs)

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `the same play captured by both scrobblers counts once`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val user = transaction(database) {
            val u = insertUser()
            val lb = insertLbUser()
            linkListenBrainzUser(u, lb)
            val song = insertSong(insertAlbum())
            insertListen(at(1), lbUserId = lb, songId = song)
            insertListen(at(1) + 1000, userId = u, songId = song)
            u
        }

        val result = stats(user)

        assertEquals(1L, result.listenCount)
        assertEquals(1, result.uniqueSongs)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `cross-source duplicates collapse via recording MBID and ISRC`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val user = transaction(database) {
            val u = insertUser()
            val lb = insertLbUser()
            linkListenBrainzUser(u, lb)
            val album = insertAlbum()
            val mbid = UUID.randomUUID()
            insertListen(at(1), lbUserId = lb, songId = insertSong(album), recordingMbid = mbid)
            insertListen(at(1) + 500, userId = u, songId = insertSong(album), recordingMbid = mbid)
            insertListen(at(2), lbUserId = lb, songId = insertSong(album), isrcs = "US1111111111,US2222222222")
            insertListen(at(2) + 500, userId = u, songId = insertSong(album), isrcs = "US2222222222")
            u
        }

        val result = stats(user)

        assertEquals(2L, result.listenCount)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `an own scrobble replaces its earlier ListenBrainz copy`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val (user, localSong) = transaction(database) {
            val u = insertUser()
            val lb = insertLbUser()
            linkListenBrainzUser(u, lb)
            val album = insertAlbum()
            val lbSong = insertSong(album, title = "LB Song", durationMs = 229_133)
            val localSong = insertSong(album, title = "Local Song", durationMs = 229_133)
            val mbid = UUID.randomUUID()
            insertListen(
                at(1),
                lbUserId = lb,
                songId = lbSong,
                recordingMbid = mbid,
                isrcs = "US1111111111",
                playedMs = 229_133
            )
            insertListen(
                at(1) + 83,
                userId = u,
                songId = localSong,
                recordingMbid = mbid,
                isrcs = "US1111111111",
                playedMs = 229_000
            )
            u to localSong
        }

        val result = stats(user)

        assertEquals(1L, result.listenCount)
        assertEquals(229_000L, result.listenedMs)
        assertEquals(localSong, result.topSongs.single().songId)
        assertEquals(229_000L, result.topSongs.single().listenedMs)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `an own scrobble is kept over a later ListenBrainz copy`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val (user, localSong) = transaction(database) {
            val u = insertUser()
            val lb = insertLbUser()
            linkListenBrainzUser(u, lb)
            val album = insertAlbum()
            val localSong = insertSong(album, title = "Local Song", durationMs = 157_020)
            val lbSong = insertSong(album, title = "LB Song", durationMs = 157_020)
            val mbid = UUID.randomUUID()
            insertListen(at(1), userId = u, songId = localSong, recordingMbid = mbid, playedMs = 146_000)
            insertListen(at(1) + 1000, lbUserId = lb, songId = lbSong, recordingMbid = mbid, playedMs = 157_020)
            u to localSong
        }

        val result = stats(user)

        assertEquals(1L, result.listenCount)
        assertEquals(localSong, result.topSongs.single().songId)
        assertEquals(146_000L, result.topSongs.single().listenedMs)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a ListenBrainz listen without an own twin is kept`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val (user, lbSong) = transaction(database) {
            val u = insertUser()
            val lb = insertLbUser()
            linkListenBrainzUser(u, lb)
            val lbSong = insertSong(insertAlbum(), title = "LB Song", durationMs = 200_000)
            insertListen(at(1), lbUserId = lb, songId = lbSong, playedMs = 200_000)
            u to lbSong
        }

        val result = stats(user)

        assertEquals(1L, result.listenCount)
        assertEquals(lbSong, result.topSongs.single().songId)
        assertEquals(200_000L, result.topSongs.single().listenedMs)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `two own scrobbles of the same play keep the first`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val user = transaction(database) {
            val u = insertUser()
            val song = insertSong(insertAlbum(), durationMs = 240_000)
            insertListen(at(1), userId = u, songId = song, playedMs = 200_000)
            insertListen(at(1) + 500, userId = u, songId = song, playedMs = 190_000)
            u
        }

        val result = stats(user)

        assertEquals(1L, result.listenCount)
        assertEquals(200_000L, result.listenedMs)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `the last duplicate chain is counted`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val user = transaction(database) {
            val u = insertUser()
            val lb = insertLbUser()
            linkListenBrainzUser(u, lb)
            val song = insertSong(insertAlbum(), durationMs = 240_000)
            insertListen(at(2), userId = u, songId = song, playedMs = 200_000)
            insertListen(at(1), lbUserId = lb, songId = song, playedMs = 240_000)
            insertListen(at(1) + 83, userId = u, songId = song, playedMs = 210_000)
            u
        }

        val result = stats(user)

        assertEquals(2L, result.listenCount)
        assertEquals(410_000L, result.listenedMs)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `unmatched listens count and are not deduped by shared null songId`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val user = transaction(database) {
            val u = insertUser()
            val lb = insertLbUser()
            linkListenBrainzUser(u, lb)
            insertListen(at(1), lbUserId = lb, trackName = "Track A", artistName = "Artist A")
            insertListen(at(1) + 500, lbUserId = lb, trackName = "Track B", artistName = "Artist B")
            u
        }

        val result = stats(user)

        assertEquals(2L, result.listenCount)
        assertEquals(2, result.uniqueSongs)
        assertEquals(setOf("Track A", "Track B"), result.topSongs.map { it.title }.toSet())
        assertEquals(listOf(null, null), result.topSongs.map { it.songId })
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `unmatched listens group by normalized name and prefer MBID grouping`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val user = transaction(database) {
            val u = insertUser()
            val lb = insertLbUser()
            linkListenBrainzUser(u, lb)
            insertListen(at(1), lbUserId = lb, trackName = "My Track", artistName = "My Artist")
            insertListen(at(2), lbUserId = lb, trackName = "my track ", artistName = "MY ARTIST")
            val mbid = UUID.randomUUID()
            insertListen(at(3), lbUserId = lb, trackName = "Other Name", recordingMbid = mbid)
            insertListen(at(4), lbUserId = lb, trackName = "Different Name", recordingMbid = mbid)
            u
        }

        val result = stats(user)

        assertEquals(4L, result.listenCount)
        assertEquals(2, result.uniqueSongs)
        val named = result.topSongs.single { it.title == "my track" }
        assertEquals(2L, named.listenCount)
        assertNull(named.songId)
        val byMbid = result.topSongs.single { it.title == "Different Name" }
        assertEquals(2L, byMbid.listenCount)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `day boundaries follow the requested timezone`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val user = transaction(database) {
            val u = insertUser()
            val song = insertSong(insertAlbum())
            insertListen(at(1, hour = 23, minute = 30), userId = u, songId = song)
            u
        }

        assertEquals(0L, stats(user, StatsRange.DAY, "UTC").listenCount)
        assertEquals(1L, stats(user, StatsRange.DAY, "Europe/Berlin").listenCount)
        assertEquals(0L, stats(user, StatsRange.DAY, "Not/AZone").listenCount)
        assertEquals("Z", stats(user, StatsRange.DAY, "Not/AZone").timezone)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `comparison reports previous range count and percent change`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val user = transaction(database) {
            val u = insertUser()
            val song = insertSong(insertAlbum())
            insertListen(at(3), userId = u, songId = song)
            insertListen(at(4), userId = u, songId = song)
            insertListen(at(5), userId = u, songId = song)
            insertListen(at(10), userId = u, songId = song)
            insertListen(at(11), userId = u, songId = song)
            u
        }

        val result = stats(user, StatsRange.WEEK)

        assertEquals(3L, result.listenCount)
        assertEquals(2L, result.comparison?.previousCount)
        assertEquals(50.0, result.comparison?.percentChange)
        assertNull(stats(user, StatsRange.ALL_TIME).comparison)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `empty previous range yields null percent change`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val user = transaction(database) {
            val u = insertUser()
            insertListen(at(0, hour = 10), userId = u, songId = insertSong(insertAlbum()))
            u
        }

        val result = stats(user, StatsRange.DAY)

        assertEquals(1L, result.listenCount)
        assertEquals(0L, result.comparison?.previousCount)
        assertNull(result.comparison?.percentChange)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `last week covers the previous full calendar week`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val user = transaction(database) {
            val u = insertUser()
            val song = insertSong(insertAlbum())
            insertListen(at(20), userId = u, songId = song)
            insertListen(at(14, hour = 23), userId = u, songId = song)
            insertListen(at(13, hour = 0), userId = u, songId = song)
            insertListen(at(10), userId = u, songId = song)
            insertListen(at(7, hour = 23), userId = u, songId = song)
            insertListen(at(6, hour = 0), userId = u, songId = song)
            insertListen(at(0), userId = u, songId = song)
            u
        }

        val result = stats(user, StatsRange.LAST_WEEK)

        assertEquals(3L, result.listenCount)
        assertEquals(2L, result.comparison?.previousCount)
        assertEquals(50.0, result.comparison?.percentChange)
        assertEquals(epochMs(2025, 6, 2), result.rangeStart)
        assertEquals(epochMs(2025, 6, 9), result.rangeEnd)
        assertEquals(epochMs(2025, 5, 26), result.comparison?.previousStart)
        assertEquals(result.rangeStart, result.comparison?.previousEnd)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `last month covers the previous full calendar month`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val user = transaction(database) {
            val u = insertUser()
            val song = insertSong(insertAlbum())
            insertListen(at(46, hour = 23), userId = u, songId = song)
            insertListen(at(45, hour = 0), userId = u, songId = song)
            insertListen(at(30), userId = u, songId = song)
            insertListen(at(15, hour = 23), userId = u, songId = song)
            insertListen(at(14, hour = 0), userId = u, songId = song)
            insertListen(at(0), userId = u, songId = song)
            u
        }

        val result = stats(user, StatsRange.LAST_MONTH)

        assertEquals(3L, result.listenCount)
        assertEquals(1L, result.comparison?.previousCount)
        assertEquals(epochMs(2025, 5, 1), result.rangeStart)
        assertEquals(epochMs(2025, 6, 1), result.rangeEnd)
        assertEquals(epochMs(2025, 4, 1), result.comparison?.previousStart)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `last year covers the previous full calendar year`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val user = transaction(database) {
            val u = insertUser()
            val song = insertSong(insertAlbum())
            insertListen(epochMs(2023, 12, 31, hour = 23), userId = u, songId = song)
            insertListen(epochMs(2024, 1, 1), userId = u, songId = song)
            insertListen(epochMs(2024, 7, 1), userId = u, songId = song)
            insertListen(epochMs(2024, 12, 31, hour = 23), userId = u, songId = song)
            insertListen(epochMs(2025, 1, 1), userId = u, songId = song)
            insertListen(at(0), userId = u, songId = song)
            u
        }

        val result = stats(user, StatsRange.LAST_YEAR)

        assertEquals(3L, result.listenCount)
        assertEquals(1L, result.comparison?.previousCount)
        assertEquals(epochMs(2024, 1, 1), result.rangeStart)
        assertEquals(epochMs(2025, 1, 1), result.rangeEnd)
        assertEquals(epochMs(2023, 1, 1), result.comparison?.previousStart)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `top lists resolve library metadata and credit all artists`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val user = transaction(database) {
            val u = insertUser()
            val album = insertAlbum("Best Album")
            val song = insertSong(album, title = "Best Song")
            linkSongArtist(song, insertArtist("Artist One"))
            linkSongArtist(song, insertArtist("Artist Two"))
            insertListen(at(1), userId = u, songId = song)
            insertListen(at(2), userId = u, songId = song)
            insertListen(at(3), userId = u, songId = song)
            u
        }

        val result = stats(user)

        val topSong = result.topSongs.single()
        assertEquals("Best Song", topSong.title)
        assertEquals("Artist One, Artist Two", topSong.artistName)
        assertEquals("Best Album", topSong.albumName)
        assertEquals(3L, topSong.listenCount)
        assertEquals(
            setOf("Artist One" to 3L, "Artist Two" to 3L),
            result.topArtists.map { it.name to it.listenCount }.toSet()
        )
        assertEquals("Best Album" to 3L, result.topAlbums.single().let { it.name to it.listenCount })
        assertEquals(1, result.uniqueSongs)
        assertEquals(2, result.uniqueArtists)
        assertEquals(1, result.uniqueAlbums)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `song artist name uses MusicBrainz join phrases when available`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val user = transaction(database) {
            val u = insertUser()
            val song = insertSong(insertAlbum(), title = "Collab")
            linkSongArtist(song, insertArtist("Artist One"))
            linkSongArtist(song, insertArtist("Artist Two"))

            val recordingId = UUID.randomUUID()
            MBRecordingTable.insert {
                it[id] = recordingId
                it[title] = "Collab"
            }
            val mbArtistOne = UUID.randomUUID()
            val mbArtistTwo = UUID.randomUUID()
            MBArtistTable.insert {
                it[id] = mbArtistOne
                it[name] = "Artist One"
                it[sortName] = "One, Artist"
            }
            MBArtistTable.insert {
                it[id] = mbArtistTwo
                it[name] = "Artist Two"
                it[sortName] = "Two, Artist"
            }
            MBRecordingArtistCreditTable.insert {
                it[MBRecordingArtistCreditTable.recordingId] = recordingId
                it[artistId] = mbArtistOne
                it[name] = "Artist One"
                it[joinPhrase] = " feat. "
                it[position] = 0
            }
            MBRecordingArtistCreditTable.insert {
                it[MBRecordingArtistCreditTable.recordingId] = recordingId
                it[artistId] = mbArtistTwo
                it[name] = "Artist Two"
                it[position] = 1
            }
            SongMusicBrainzTable.insert {
                it[songId] = song
                it[musicBrainzId] = recordingId
            }

            insertListen(at(1), userId = u, songId = song)
            u
        }

        val result = stats(user)

        assertEquals("Artist One feat. Artist Two", result.topSongs.single().artistName)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `unmatched listens resolve library artists and albums via MBIDs`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val (user, artist, album) = transaction(database) {
            val u = insertUser()
            val lb = insertLbUser()
            linkListenBrainzUser(u, lb)
            val artist = insertArtist("Lib Artist")
            val mbArtist = UUID.randomUUID()
            MBArtistTable.insert {
                it[id] = mbArtist
                it[name] = "Lib Artist"
                it[sortName] = "Artist, Lib"
            }
            ArtistMusicBrainzTable.insert {
                it[artistId] = artist
                it[musicBrainzId] = mbArtist
            }
            val album = insertAlbum("Lib Album")
            val mbRelease = UUID.randomUUID()
            MBReleaseTable.insert {
                it[id] = mbRelease
                it[title] = "Lib Album"
            }
            AlbumMusicBrainzTable.insert {
                it[albumId] = album
                it[musicBrainzId] = mbRelease
            }
            val song = insertSong(album, title = "Lib Song")
            linkSongArtist(song, artist)
            insertListen(
                at(1),
                lbUserId = lb,
                trackName = "Foreign Track",
                artistName = "Some Spelling",
                artistMbids = mbArtist.toString(),
                releaseMbid = mbRelease,
                releaseName = "Some Album Spelling",
            )
            insertListen(at(2), userId = u, songId = song)
            Triple(u, artist, album)
        }

        val result = stats(user)

        assertEquals(2L, result.listenCount)
        val topArtist = result.topArtists.single()
        assertEquals(artist, topArtist.artistId)
        assertEquals("Lib Artist", topArtist.name)
        assertEquals(2L, topArtist.listenCount)
        val topAlbum = result.topAlbums.single()
        assertEquals(album, topAlbum.albumId)
        assertEquals("Lib Album", topAlbum.name)
        assertEquals(2L, topAlbum.listenCount)
        assertEquals(1, result.uniqueArtists)
        assertEquals(1, result.uniqueAlbums)
        assertEquals(2, result.uniqueSongs)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `unmatched entries surface MusicBrainz release group covers`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val (user, imageId) = transaction(database) {
            val u = insertUser()
            val lb = insertLbUser()
            linkListenBrainzUser(u, lb)
            val imageId = UUID.randomUUID()
            ImageTable.insert {
                it[id] = imageId
                it[path] = "cover.jpg"
                it[imageHash] = "hash"
                it[origin] = "https://coverartarchive.org/release-group/x/front"
            }
            val groupId = UUID.randomUUID()
            MBReleaseGroupTable.insert {
                it[id] = groupId
                it[title] = "Foreign Album"
            }
            MBReleaseGroupCoverTable.insert {
                it[releaseGroupId] = groupId
                it[MBReleaseGroupCoverTable.imageId] = imageId
            }
            val releaseId = UUID.randomUUID()
            MBReleaseTable.insert {
                it[id] = releaseId
                it[title] = "Foreign Album"
                it[releaseGroupId] = groupId
            }
            insertListen(
                at(1),
                lbUserId = lb,
                trackName = "Foreign Track",
                releaseMbid = releaseId,
                releaseName = "Foreign Album",
            )
            u to imageId
        }

        val result = stats(user)

        assertEquals(imageId, result.topSongs.single().coverId)
        val topAlbum = result.topAlbums.single()
        assertNull(topAlbum.albumId)
        assertEquals(imageId, topAlbum.coverId)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `unmatched entries expose their recording ids`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val mbid = UUID.randomUUID()
        val msid = UUID.randomUUID()
        val user = transaction(database) {
            val u = insertUser()
            val lb = insertLbUser()
            linkListenBrainzUser(u, lb)
            insertListen(at(1), lbUserId = lb, trackName = "With Ids", recordingMbid = mbid, recordingMsid = msid)
            insertListen(at(2), lbUserId = lb, trackName = "Names Only", artistName = "Someone")
            u
        }

        val result = stats(user)

        val withIds = result.topSongs.single { it.title == "With Ids" }
        assertEquals(mbid, withIds.recordingMbid)
        assertEquals(msid, withIds.recordingMsid)
        val namesOnly = result.topSongs.single { it.title == "Names Only" }
        assertNull(namesOnly.recordingMbid)
        assertNull(namesOnly.recordingMsid)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `linking an unmatched track merges it into the library song`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val mbid = UUID.randomUUID()
        val (user, song) = transaction(database) {
            val u = insertUser()
            val lb = insertLbUser()
            linkListenBrainzUser(u, lb)
            val song = insertSong(insertAlbum(), title = "Lib Song")
            insertListen(
                at(1),
                lbUserId = lb,
                trackName = "Foreign Name",
                recordingMbid = mbid,
                recordingMsid = UUID.randomUUID()
            )
            insertListen(at(2), lbUserId = lb, trackName = "Foreign Name", recordingMbid = mbid)
            insertListen(at(3), userId = u, songId = song)
            u to song
        }

        assertEquals(2, stats(user).topSongs.size)

        val link = service.linkUnmatched(user, LinkUnmatchedTrackRequest(songId = song, recordingMbid = mbid))
        assertEquals(2, link.linkedListens)

        val merged = stats(user).topSongs.single()
        assertEquals(song, merged.songId)
        assertEquals(3L, merged.listenCount)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `streaks track current and longest runs of listening days`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val user = transaction(database) {
            val u = insertUser()
            val song = insertSong(insertAlbum())
            for (daysAgo in longArrayOf(0, 1, 2, 6, 7, 8, 9)) {
                insertListen(at(daysAgo), userId = u, songId = song)
            }
            u
        }

        val result = stats(user)

        assertEquals(3, result.streaks.currentStreakDays)
        assertEquals(4, result.streaks.longestStreakDays)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `the in-range streak ignores a longer run outside the range`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val user = transaction(database) {
            val u = insertUser()
            val song = insertSong(insertAlbum())
            for (daysAgo in (20L..30L) + longArrayOf(0, 1, 2).toList()) {
                insertListen(at(daysAgo), userId = u, songId = song)
            }
            u
        }

        val result = stats(user, StatsRange.MONTH)

        assertEquals(11, result.streaks.longestStreakDays)
        assertEquals(3, result.streaks.longestStreakInRangeDays)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a run crossing the range start counts with its full length`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val user = transaction(database) {
            val u = insertUser()
            val song = insertSong(insertAlbum())
            for (daysAgo in 12L..17L) {
                insertListen(at(daysAgo), userId = u, songId = song)
            }
            u
        }

        val result = stats(user, StatsRange.MONTH)

        assertEquals(6, result.streaks.longestStreakDays)
        assertEquals(6, result.streaks.longestStreakInRangeDays)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a run crossing the range end counts with its full length`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val user = transaction(database) {
            val u = insertUser()
            val song = insertSong(insertAlbum())
            for (daysAgo in 12L..17L) {
                insertListen(at(daysAgo), userId = u, songId = song)
            }
            u
        }

        val result = stats(user, StatsRange.LAST_MONTH)

        assertEquals(6, result.streaks.longestStreakDays)
        assertEquals(6, result.streaks.longestStreakInRangeDays)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a run touching the range only through an unqualified listen does not qualify`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val user = transaction(database) {
            val u = insertUser()
            val song = insertSong(insertAlbum(), durationMs = 200_000)
            for (daysAgo in 15L..20L) {
                insertListen(at(daysAgo), userId = u, songId = song)
            }
            insertListen(at(14), userId = u, songId = song, playedMs = 1_000)
            insertListen(at(1), userId = u, songId = song)
            u
        }

        val result = stats(user, StatsRange.MONTH)

        assertEquals(6, result.streaks.longestStreakDays)
        assertEquals(1, result.streaks.longestStreakInRangeDays)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `unqualified listens do not extend the in-range streak`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val user = transaction(database) {
            val u = insertUser()
            val song = insertSong(insertAlbum(), durationMs = 200_000)
            for (daysAgo in longArrayOf(0, 1)) {
                insertListen(at(daysAgo), userId = u, songId = song)
            }
            for (daysAgo in longArrayOf(2, 3, 4)) {
                insertListen(at(daysAgo), userId = u, songId = song, playedMs = 1_000)
            }
            u
        }

        val result = stats(user, StatsRange.MONTH)

        assertEquals(2, result.streaks.longestStreakDays)
        assertEquals(2, result.streaks.longestStreakInRangeDays)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a run ending yesterday still counts as the current streak`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val user = transaction(database) {
            val u = insertUser()
            val song = insertSong(insertAlbum())
            insertListen(at(1), userId = u, songId = song)
            insertListen(at(2), userId = u, songId = song)
            u
        }

        assertEquals(2, stats(user).streaks.currentStreakDays)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `discoveries only include songs and artists first heard within the range`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val user = transaction(database) {
            val u = insertUser()
            val album = insertAlbum()
            val oldSong = insertSong(album, title = "Old Song")
            linkSongArtist(oldSong, insertArtist("Old Artist"))
            val newSong = insertSong(album, title = "New Song")
            linkSongArtist(newSong, insertArtist("New Artist"))
            insertListen(at(40), userId = u, songId = oldSong)
            insertListen(at(2), userId = u, songId = oldSong)
            insertListen(at(3), userId = u, songId = newSong)
            u
        }

        val result = stats(user, StatsRange.WEEK)

        assertEquals(setOf("Old Song", "New Song"), result.topSongs.map { it.title }.toSet())
        assertEquals(listOf("New Song"), result.discoveries.songs.map { it.title })
        assertEquals(listOf("New Artist"), result.discoveries.artists.map { it.name })
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `listen clock buckets hours and weekdays in the requested timezone`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val user = transaction(database) {
            val u = insertUser()
            insertListen(at(0, hour = 10, minute = 30), userId = u, songId = insertSong(insertAlbum()))
            u
        }

        val result = stats(user, StatsRange.DAY, "Europe/Berlin")

        assertEquals(1L, result.listenClock.hourOfDay[12])
        assertEquals(1L, result.listenClock.dayOfWeek[6])
        assertEquals(23L, result.listenClock.hourOfDay.count { it == 0L }.toLong())
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `only the requesting user's listens are aggregated`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val user = transaction(database) {
            val u = insertUser()
            val other = insertUser()
            val otherLb = insertLbUser()
            linkListenBrainzUser(other, otherLb)
            val song = insertSong(insertAlbum())
            insertListen(at(1), userId = other, songId = song)
            insertListen(at(2), lbUserId = otherLb, songId = song)
            u
        }

        val result = stats(user)

        assertEquals(0L, result.listenCount)
        assertEquals(0, result.uniqueSongs)
        assertEquals(0, result.streaks.currentStreakDays)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `short plays are not counted as listens but their time is`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val user = transaction(database) {
            val u = insertUser()
            val song = insertSong(insertAlbum(), durationMs = 240_000)
            insertListen(at(0, hour = 10), userId = u, songId = song, playedMs = 30_000)
            u
        }

        val result = stats(user)

        assertEquals(0L, result.listenCount)
        assertEquals(30_000L, result.listenedMs)
        assertEquals(0, result.uniqueSongs)
        assertEquals(emptyList<Any>(), result.topSongs)
        assertEquals(0, result.streaks.currentStreakDays)
        assertEquals(0L, result.listenClock.hourOfDay[10])
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `plays qualify by half the song or three minutes`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val user = transaction(database) {
            val u = insertUser()
            val album = insertAlbum()
            val short = insertSong(album, title = "Short", durationMs = 240_000)
            val long = insertSong(album, title = "Long", durationMs = 600_000)
            insertListen(at(1), userId = u, songId = short, playedMs = 120_000)
            insertListen(at(2), userId = u, songId = long, playedMs = 180_000)
            insertListen(at(3), userId = u, songId = long, playedMs = 179_000)
            u
        }

        val result = stats(user)

        assertEquals(2L, result.listenCount)
        assertEquals(479_000L, result.listenedMs)
        assertEquals(setOf("Short", "Long"), result.topSongs.map { it.title }.toSet())
        assertEquals(359_000L, result.topSongs.first { it.title == "Long" }.listenedMs)
        assertEquals(1L, result.topSongs.first { it.title == "Long" }.listenCount)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `plays without a played duration count the whole song`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val user = transaction(database) {
            val u = insertUser()
            val lb = insertLbUser()
            linkListenBrainzUser(u, lb)
            val song = insertSong(insertAlbum(), durationMs = 240_000)
            insertListen(at(1), userId = u, songId = song)
            insertListen(at(2), lbUserId = lb, trackName = "Unmatched", artistName = "Nobody")
            insertListen(at(3), lbUserId = lb, trackName = "Unmatched", artistName = "Nobody", playedMs = 30_000)
            u
        }

        val result = stats(user)

        assertEquals(2L, result.listenCount)
        assertEquals(270_000L, result.listenedMs)
        assertEquals(30_000L, result.topSongs.first { it.title == "Unmatched" }.listenedMs)
        assertEquals(30_000L, result.topArtists.first { it.name == "Nobody" }.listenedMs)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `listened time fans out to artists and albums and the previous range`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val user = transaction(database) {
            val u = insertUser()
            val album = insertAlbum("Album X")
            val artist = insertArtist("Artist X")
            val song = insertSong(album, durationMs = 200_000)
            linkSongArtist(song, artist)
            insertListen(at(0, hour = 9), userId = u, songId = song)
            insertListen(at(0, hour = 10), userId = u, songId = song, playedMs = 20_000)
            insertListen(at(1), userId = u, songId = song, playedMs = 10_000)
            insertListen(at(1, hour = 8), userId = u, songId = song)
            u
        }

        val result = stats(user, range = StatsRange.DAY)

        assertEquals(1L, result.listenCount)
        assertEquals(220_000L, result.listenedMs)
        assertEquals(220_000L, result.topArtists.single().listenedMs)
        assertEquals(220_000L, result.topAlbums.single().listenedMs)
        assertEquals(1L, result.comparison!!.previousCount)
        assertEquals(210_000L, result.comparison!!.previousListenedMs)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `top lists rank by time listened when requested`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val user = transaction(database) {
            val u = insertUser()
            val albumA = insertAlbum("Album A")
            val albumB = insertAlbum("Album B")
            val artistA = insertArtist("Artist A")
            val artistB = insertArtist("Artist B")
            val songA = insertSong(albumA, title = "Many", durationMs = 240_000)
            val songB = insertSong(albumB, title = "Long", durationMs = 1_200_000)
            linkSongArtist(songA, artistA)
            linkSongArtist(songB, artistB)
            insertListen(at(1), userId = u, songId = songA, playedMs = 180_000)
            insertListen(at(2), userId = u, songId = songA, playedMs = 180_000)
            insertListen(at(3), userId = u, songId = songA, playedMs = 180_000)
            insertListen(at(4), userId = u, songId = songB, playedMs = 1_200_000)
            u
        }

        val byCount = stats(user)
        assertEquals(listOf("Many", "Long"), byCount.topSongs.map { it.title })
        assertEquals(listOf("Artist A", "Artist B"), byCount.topArtists.map { it.name })
        assertEquals(listOf("Album A", "Album B"), byCount.topAlbums.map { it.name })
        assertEquals(listOf("Many", "Long"), byCount.discoveries.songs.map { it.title })

        val byTime = stats(user, topOrder = TopOrder.LISTENED_MS)
        assertEquals(listOf("Long", "Many"), byTime.topSongs.map { it.title })
        assertEquals(listOf("Artist B", "Artist A"), byTime.topArtists.map { it.name })
        assertEquals(listOf("Album B", "Album A"), byTime.topAlbums.map { it.name })
        assertEquals(listOf("Long", "Many"), byTime.discoveries.songs.map { it.title })
        assertEquals(listOf("Artist B", "Artist A"), byTime.discoveries.artists.map { it.name })
        assertEquals(1L, byTime.topSongs[0].listenCount)
        assertEquals(1_200_000L, byTime.topSongs[0].listenedMs)
        assertEquals(3L, byTime.topSongs[1].listenCount)
        assertEquals(540_000L, byTime.topSongs[1].listenedMs)
        assertEquals(4L, byTime.listenCount)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `time-ordered top lists include entries with only short plays`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val user = transaction(database) {
            val u = insertUser()
            val album = insertAlbum()
            val artist = insertArtist("Skipper")
            val song = insertSong(album, title = "Skipped", durationMs = 240_000)
            linkSongArtist(song, artist)
            insertListen(at(1), userId = u, songId = song, playedMs = 30_000)
            insertListen(at(2), userId = u, songId = song, playedMs = 30_000)
            insertListen(at(3), userId = u, trackName = "Unmatched", artistName = "Nobody", playedMs = 20_000)
            u
        }

        val byCount = stats(user)
        assertEquals(emptyList<Any>(), byCount.topSongs)
        assertEquals(emptyList<Any>(), byCount.topArtists)
        assertEquals(emptyList<Any>(), byCount.topAlbums)

        val byTime = stats(user, topOrder = TopOrder.LISTENED_MS)
        assertEquals(listOf("Skipped", "Unmatched"), byTime.topSongs.map { it.title })
        assertEquals(listOf(0L, 0L), byTime.topSongs.map { it.listenCount })
        assertEquals(listOf(60_000L, 20_000L), byTime.topSongs.map { it.listenedMs })
        assertEquals(listOf("Skipper", "Nobody"), byTime.topArtists.map { it.name })
        assertEquals(60_000L, byTime.topAlbums.single().listenedMs)
        assertEquals(0L, byTime.listenCount)
        assertEquals(0, byTime.uniqueSongs)
        assertEquals(emptyList<Any>(), byTime.discoveries.songs)
    }
    private fun relinkScenario(targetMbid: UUID?): Triple<UUID, UUID, UUID> = transaction(database) {
        val u = insertUser()
        val lb = insertLbUser()
        linkListenBrainzUser(u, lb)
        val album = insertAlbum()
        val from = insertSong(album, title = "From")
        val to = insertSong(album, title = "To")
        if (targetMbid != null) {
            MBRecordingTable.insert {
                it[id] = targetMbid
                it[title] = "To"
            }
            SongMusicBrainzTable.insert {
                it[songId] = to
                it[musicBrainzId] = targetMbid
            }
        }
        insertListen(at(1), lbUserId = lb, songId = from, recordingMbid = UUID.randomUUID(), recordingMsid = msidOne)
        insertListen(at(2), lbUserId = lb, songId = from, recordingMbid = UUID.randomUUID(), recordingMsid = msidTwo)
        Triple(u, from, to)
    }

    private val msidOne = UUID.randomUUID()
    private val msidTwo = UUID.randomUUID()

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `relinkSong submits the moved MSIDs to ListenBrainz for a target with an MBID`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val targetMbid = UUID.randomUUID()
        val (user, from, to) = relinkScenario(targetMbid)

        val result = service.relinkSong(user, from, to, null)

        assertEquals(2, result.linkedListens)
        coVerify(exactly = 1) {
            listenBrainzService.submitManualMapping(user, targetMbid, match { it.toSet() == setOf(msidOne, msidTwo) && it.size == 2 })
        }
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `relinkSong submits nothing for a target without an MBID`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val (user, from, to) = relinkScenario(null)

        val result = service.relinkSong(user, from, to, listOf(LinkedListenGroupKey(ListenGroupSource.LISTENBRAINZ)))
        assertEquals(0, result.linkedListens)

        assertEquals(2, service.relinkSong(user, from, to, null).linkedListens)
        coVerify(exactly = 0) { listenBrainzService.submitManualMapping(any(), any(), any()) }
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `listens of a linked partner are aggregated`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val (user, partner) = transaction(database) {
            val u = insertUser()
            val partner = insertUser()
            val stranger = insertUser()
            val partnerLb = insertLbUser()
            linkListenBrainzUser(partner, partnerLb)
            linkListenShare(u, partner)
            val album = insertAlbum()
            val song = insertSong(album)
            insertListen(at(1), userId = u, songId = song)
            insertListen(at(2), userId = partner, songId = insertSong(album))
            insertListen(at(3), lbUserId = partnerLb, songId = insertSong(album))
            insertListen(at(4), userId = stranger, songId = insertSong(album))
            u to partner
        }

        assertEquals(3L, stats(user).listenCount)
        assertEquals(3, stats(user).uniqueSongs)
        assertEquals(3L, stats(partner).listenCount)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `the same song played by both partners within the dedup window counts once`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val user = transaction(database) {
            val u = insertUser()
            val partner = insertUser()
            linkListenShare(u, partner)
            val song = insertSong(insertAlbum())
            insertListen(at(1), userId = u, songId = song)
            insertListen(at(1) + 1000, userId = partner, songId = song)
            insertListen(at(1) + 60_000, userId = partner, songId = song)
            u
        }

        assertEquals(2L, stats(user).listenCount)
    }
}
