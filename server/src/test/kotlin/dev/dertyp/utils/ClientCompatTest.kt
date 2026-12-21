package dev.dertyp.utils

import dev.dertyp.core.ClientFeature
import dev.dertyp.core.ClientInfo
import dev.dertyp.core.wire.fixtures.LegacyLyricsFixture
import dev.dertyp.data.Album
import dev.dertyp.data.ApiVersion
import dev.dertyp.data.Discoveries
import dev.dertyp.data.ListenClock
import dev.dertyp.data.ListeningStats
import dev.dertyp.data.ListeningStreaks
import dev.dertyp.data.ListenedSong
import dev.dertyp.data.NowPlaying
import dev.dertyp.data.PaginatedResponse
import dev.dertyp.data.PlaybackState
import dev.dertyp.data.QueueItem
import dev.dertyp.data.RecentListens
import dev.dertyp.data.ReleaseType
import dev.dertyp.data.SongLyricsInfo
import dev.dertyp.data.RepeatMode
import dev.dertyp.data.Song
import dev.dertyp.data.TitleTag
import dev.dertyp.data.TitleTagKind
import dev.dertyp.data.TopSongEntry
import dev.dertyp.data.UserSong
import dev.dertyp.services.models.LyricsSyncLevel
import dev.dertyp.services.models.RecentRelease
import dev.dertyp.ui.UiSchemaVersion
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.UUID

class ClientCompatTest {
    private lateinit var lyricsFixture: LegacyLyricsFixture

    @BeforeEach
    fun startLyricsFixture() {
        lyricsFixture = LegacyLyricsFixture()
    }

    @AfterEach
    fun closeLyricsFixture() {
        lyricsFixture.close()
    }

    interface SongApi {
        suspend fun one(): UserSong?
        suspend fun oneSuspending(): UserSong?
        suspend fun list(): List<UserSong>
        suspend fun page(): PaginatedResponse<UserSong>
        suspend fun map(): Map<String, UserSong?>
        suspend fun nowPlaying(): NowPlaying
        suspend fun queueEntry(): PlaybackState.QueueEntry.WithSong
        suspend fun queueItem(): QueueItem
        suspend fun recentListens(): RecentListens
        suspend fun playbackState(): PlaybackState
        suspend fun plain(): Song
        suspend fun text(): String
        suspend fun failing(): UserSong?
        fun flow(): Flow<Song>
    }

    private val userSong = UserSong(
        id = UUID.randomUUID(),
        title = "Title",
        artists = emptyList(),
        album = null,
        duration = 1000,
        explicit = false,
        path = "path"
    )
    private val song = Song(
        id = UUID.randomUUID(),
        title = "Title",
        artists = emptyList(),
        album = null,
        duration = 1000,
        explicit = false,
        path = "path"
    )

    private val fake = object : SongApi {
        override suspend fun one() = userSong
        override suspend fun oneSuspending(): UserSong? {
            yield(); return userSong
        }

        override suspend fun list() = listOf(userSong, userSong)
        override suspend fun page() = PaginatedResponse(listOf(userSong), page = 2, total = 10)
        override suspend fun map() = mapOf("a" to userSong, "b" to null)
        override suspend fun nowPlaying() = NowPlaying(userSong, 42)
        override suspend fun queueEntry() = PlaybackState.QueueEntry.WithSong(userSong, 7)
        override suspend fun queueItem() = QueueItem(songId = userSong.id, queueId = 1, position = 0, song = userSong)
        override suspend fun recentListens() =
            RecentListens(NowPlaying(userSong, 42), listOf(ListenedSong(userSong, 99)))

        override suspend fun playbackState() = PlaybackState(
            queue = listOf(
                PlaybackState.QueueEntry.FromSource(UUID.randomUUID(), 1),
                PlaybackState.QueueEntry.WithSong(userSong, 2)
            ),
            currentIndex = 1,
            isPlaying = true,
            positionMs = 500,
            isShuffled = false,
            repeatMode = RepeatMode.OFF,
        )

        override suspend fun plain() = song
        override suspend fun text() = "unchanged"
        override suspend fun failing(): UserSong? = throw IllegalStateException("boom")
        override fun flow() = flowOf(song, song)
    }

    private class BlankTitleShaper : ResponseShaper(ClientInfo.LEGACY) {
        override val isNoop: Boolean get() = false
        override fun shapeSong(song: Song) = song.copy(title = "")
        override fun shapeUserSong(song: UserSong) = song.copy(title = "")
    }

    private val wrapped = fake.withClientCompat(SongApi::class.java, BlankTitleShaper())

    @Test
    fun `shapes every supported return shape`() = runBlocking {
        assertEquals("", wrapped.one()!!.title)
        assertEquals("", wrapped.oneSuspending()!!.title)
        assertEquals(listOf("", ""), wrapped.list().map { it.title })
        val page = wrapped.page()
        assertEquals("", page.data.single().title)
        assertEquals(2, page.page)
        assertEquals(10, page.total)
        val map = wrapped.map()
        assertEquals("", map["a"]!!.title)
        assertEquals(null, map["b"])
        val nowPlaying = wrapped.nowPlaying()
        assertEquals("", nowPlaying.song.title)
        assertEquals(42, nowPlaying.startedAt)
        val entry = wrapped.queueEntry()
        assertEquals("", entry.song.title)
        assertEquals(7, entry.queueId)
        val recentListens = wrapped.recentListens()
        assertEquals("", recentListens.nowPlaying!!.song.title)
        assertEquals(42, recentListens.nowPlaying!!.startedAt)
        assertEquals("", recentListens.recent.single().song.title)
        assertEquals(99, recentListens.recent.single().listenedAt)
        val playbackState = wrapped.playbackState()
        assertEquals("", (playbackState.queue[1] as PlaybackState.QueueEntry.WithSong).song.title)
        assertEquals(1, playbackState.queue.first().queueId)
        assertEquals(1, playbackState.currentIndex)
        assertEquals(500, playbackState.positionMs)
        assertEquals("", wrapped.plain().title)
        assertEquals(listOf("", ""), wrapped.flow().toList().map { it.title })
    }

    @Test
    fun `shape recurses into QueueItem's song`() = runBlocking {
        val entry = wrapped.queueItem()
        assertEquals("", entry.song!!.title)
        assertEquals(1L, entry.queueId)
    }

    @Test
    fun `leaves unrelated values and exceptions untouched`() = runBlocking {
        assertEquals("unchanged", wrapped.text())
        val e = assertThrows<IllegalStateException> { runBlocking { wrapped.failing() } }
        assertEquals("boom", e.message)
    }

    @Test
    fun `current clients are not proxied`() {
        val current = fake.withClientCompat(
            SongApi::class.java,
            ResponseShaper(ClientInfo(ApiVersion.CURRENT, uiSchemaVersion = UiSchemaVersion.CURRENT))
        )
        assertSame(fake, current)
        assertNotSame(fake, fake.withClientCompat(SongApi::class.java, ResponseShaper(ClientInfo(ApiVersion.CURRENT))))
        assertNotSame(fake, wrapped)
    }

    @Test
    fun `only rules for unsupported features are active`() {
        assertEquals(false, ResponseShaper(ClientInfo(2)).isNoop)
        assertEquals(false, ResponseShaper(ClientInfo(3)).isNoop)
        assertEquals(false, ResponseShaper(ClientInfo(4)).isNoop)
        assertEquals(false, ResponseShaper(ClientInfo(5, uiSchemaVersion = UiSchemaVersion.CURRENT)).isNoop)
        assertEquals(
            true,
            ResponseShaper(ClientInfo(ApiVersion.CURRENT, uiSchemaVersion = UiSchemaVersion.CURRENT)).isNoop
        )
        assertEquals(true, ResponseShaper(ClientInfo(2), rules = emptyList()).isNoop)
        assertEquals(true, ResponseShaper(ClientInfo(6), rules = listOf(TitleTagsCompat)).isNoop)
        assertEquals(false, ResponseShaper(ClientInfo(5), rules = listOf(TitleTagsCompat)).isNoop)
    }

    @Test
    fun `title tags are flattened for clients below api version 6`() = runBlocking {
        val tags = listOf(TitleTag(TitleTagKind.FEAT, "feat. X"), TitleTag(TitleTagKind.REMIX, "Skrillex Remix"))
        val taggedUserSong = userSong.copy(title = "Song", tags = tags)
        val taggedSong = song.copy(title = "Song", tags = tags)
        val api = object : SongApi by fake {
            override suspend fun one() = taggedUserSong
            override suspend fun plain() = taggedSong
            override suspend fun nowPlaying() = NowPlaying(taggedUserSong, 42)
            override suspend fun recentListens() =
                RecentListens(NowPlaying(taggedUserSong, 42), listOf(ListenedSong(taggedUserSong, 99)))
        }

        val v5 = api.withClientCompat(
            SongApi::class.java,
            ResponseShaper(ClientInfo(5, uiSchemaVersion = UiSchemaVersion.CURRENT))
        )
        assertEquals("Song (feat. X) (Skrillex Remix)", v5.one()!!.title)
        assertEquals(emptyList<TitleTag>(), v5.one()!!.tags)
        assertEquals("Song (feat. X) (Skrillex Remix)", v5.plain().title)
        assertEquals(emptyList<TitleTag>(), v5.plain().tags)
        assertEquals("Song (feat. X) (Skrillex Remix)", v5.nowPlaying().song.title)
        assertEquals("Song (feat. X) (Skrillex Remix)", v5.recentListens().recent.single().song.title)

        val current = api.withClientCompat(SongApi::class.java, ResponseShaper(ClientInfo(ApiVersion.CURRENT)))
        assertEquals("Song", current.one()!!.title)
        assertEquals(tags, current.one()!!.tags)
        assertEquals("Song", current.plain().title)
        assertEquals(tags, current.plain().tags)
    }

    interface AlbumApi {
        suspend fun one(): Album?
        suspend fun list(): List<Album>
        suspend fun page(): PaginatedResponse<Album>
        suspend fun song(): UserSong
        suspend fun plain(): Song
        fun flow(): Flow<Album>
    }

    @Test
    fun `album tags are flattened for clients below api version 9`() = runBlocking {
        val tags = listOf(TitleTag(TitleTagKind.VERSION, "Deluxe Edition"), TitleTag(TitleTagKind.REMASTER, "2011 Remaster"))
        val album = Album(
            id = UUID.randomUUID(),
            name = "Album",
            artists = emptyList(),
            releaseDate = null,
            totalDuration = 1000,
            tags = tags,
        )
        val api = object : AlbumApi {
            override suspend fun one() = album
            override suspend fun list() = listOf(album)
            override suspend fun page() = PaginatedResponse(listOf(album), total = 1)
            override suspend fun song() = userSong.copy(album = album)
            override suspend fun plain() = song.copy(album = album)
            override fun flow() = flowOf(album)
        }
        val full = "Album (Deluxe Edition) (2011 Remaster)"

        val v8 = api.withClientCompat(AlbumApi::class.java, ResponseShaper(ClientInfo(8)))
        assertEquals(full, v8.one()!!.name)
        assertEquals(emptyList<TitleTag>(), v8.one()!!.tags)
        assertEquals(full, v8.list().single().name)
        assertEquals(full, v8.page().data.single().name)
        assertEquals(emptyList<TitleTag>(), v8.page().data.single().tags)
        assertEquals(full, v8.song().album!!.name)
        assertEquals(emptyList<TitleTag>(), v8.song().album!!.tags)
        assertEquals(full, v8.plain().album!!.name)
        assertEquals(full, v8.flow().toList().single().name)

        val current = api.withClientCompat(AlbumApi::class.java, ResponseShaper(ClientInfo(ApiVersion.CURRENT)))
        assertEquals("Album", current.one()!!.name)
        assertEquals(tags, current.one()!!.tags)
        assertEquals(tags, current.song().album!!.tags)
    }

    private fun versionedAlbum(name: String, tags: List<TitleTag> = emptyList(), versions: List<Album> = emptyList()) = Album(
        id = UUID.randomUUID(),
        name = name,
        artists = emptyList(),
        releaseDate = null,
        totalDuration = 1000,
        tags = tags,
        versions = versions,
    )

    private val deluxe = TitleTag(TitleTagKind.VERSION, "Deluxe Edition")
    private val remaster = TitleTag(TitleTagKind.REMASTER, "2011 Remaster")

    private fun groupedAlbums() = listOf(
        versionedAlbum(
            "A",
            versions = listOf(versionedAlbum("A", listOf(deluxe)), versionedAlbum("A", listOf(remaster))),
        ),
        versionedAlbum("B"),
    )

    private val flatAlbumNames = listOf("A", "A (Deluxe Edition)", "A (2011 Remaster)", "B")

    @Test
    fun `clients below api version 9 get one album entry per edition with tags in the name`() = runBlocking {
        val shaped = ResponseShaper(ClientInfo(8)).shape(PaginatedResponse(groupedAlbums(), total = 2)) as PaginatedResponse<*>

        val albums = shaped.data.map { it as Album }
        assertEquals(flatAlbumNames, albums.map { it.name })
        assertTrue(albums.all { it.versions.isEmpty() && it.tags.isEmpty() })
        assertEquals(4, shaped.total)
    }

    @Test
    fun `a plain album list is flattened for clients below api version 9`() = runBlocking {
        val shaped = ResponseShaper(ClientInfo(8)).shape(groupedAlbums()) as List<*>
        val albums = shaped.map { it as Album }

        assertEquals(flatAlbumNames, albums.map { it.name })
        assertTrue(albums.all { it.versions.isEmpty() })
    }

    @Test
    fun `a single album with versions has them emptied for clients below api version 9`() = runBlocking {
        val shaped = ResponseShaper(ClientInfo(8)).shape(groupedAlbums().first()) as Album

        assertEquals("A", shaped.name)
        assertTrue(shaped.versions.isEmpty())
    }

    @Test
    fun `current clients keep the folded album editions`() = runBlocking {
        val page = PaginatedResponse(groupedAlbums(), total = 2)
        assertEquals(page, ResponseShaper(ClientInfo(ApiVersion.CURRENT)).shape(page))
        assertEquals(page.data, ResponseShaper(ClientInfo(ApiVersion.CURRENT)).shape(page.data))
    }

    private fun recentRelease(title: String) = RecentRelease(
        releaseId = UUID.randomUUID(),
        artistId = UUID.randomUUID(),
        artistName = "Artist",
        title = title,
        releaseDate = null,
        type = ReleaseType.Album
    )

    private val foldedReleases = PaginatedResponse(
        listOf(
            recentRelease("Album").copy(
                versions = listOf(
                    recentRelease("Album (Explicit)"),
                    recentRelease("Album (Deluxe)")
                )
            )
        ),
        total = 1,
    )

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `legacy clients get one entry per edition of a release`() = runBlocking {
        val shaped = ResponseShaper(ClientInfo(6)).shape(foldedReleases) as PaginatedResponse<RecentRelease>

        assertEquals(listOf("Album", "Album (Explicit)", "Album (Deluxe)"), shaped.data.map { it.title })
        assertTrue(shaped.data.all { it.versions.isEmpty() })
        assertEquals(3, shaped.total)
    }

    @Test
    fun `current clients keep the folded editions`() = runBlocking {
        assertEquals(foldedReleases, ResponseShaper(ClientInfo(ApiVersion.CURRENT)).shape(foldedReleases))
    }

    interface StatsApi {
        suspend fun stats(): ListeningStats
    }

    private fun topSong(title: String, listenCount: Long, firstListenedAt: Long? = null) = TopSongEntry(
        songId = UUID.randomUUID(),
        title = title,
        artistName = "Artist",
        albumName = title,
        coverId = null,
        listenCount = listenCount,
        listenedMs = listenCount * 1000,
        firstListenedAt = firstListenedAt,
    )

    private fun songGroup(title: String, vararg members: TopSongEntry) = members.first().copy(
        title = title,
        listenCount = members.sumOf { it.listenCount },
        listenedMs = members.sumOf { it.listenedMs },
        firstListenedAt = members.mapNotNull { it.firstListenedAt }.minOrNull(),
        versions = members.toList(),
    )

    private val single = topSong("Single", 3)
    private val albumTrack = topSong("Album Track", 2)
    private val solo = topSong("Solo", 4)
    private val newSingle = topSong("New Single", 2, firstListenedAt = 200)
    private val newAlbumTrack = topSong("New Album Track", 1, firstListenedAt = 100)
    private val newSolo = topSong("New Solo", 1, firstListenedAt = 300)

    private val groupedStats = ListeningStats(
        range = null,
        timezone = "UTC",
        rangeStart = 0,
        rangeEnd = 1000,
        listenCount = 9,
        comparison = null,
        uniqueSongs = 2,
        uniqueArtists = 1,
        uniqueAlbums = 2,
        topSongs = listOf(songGroup("Single", single, albumTrack), solo),
        topArtists = emptyList(),
        topAlbums = emptyList(),
        listenClock = ListenClock(hourOfDay = emptyList(), dayOfWeek = emptyList()),
        streaks = ListeningStreaks(currentStreakDays = 0, longestStreakDays = 0),
        discoveries = Discoveries(
            songs = listOf(songGroup("New Single", newSingle, newAlbumTrack), newSolo),
            artists = emptyList(),
            discoveredSongCount = 2,
        ),
    )

    @Test
    fun `clients below api version 14 get every song of an ISRC group as its own entry`(): Unit = runBlocking {
        val api = object : StatsApi {
            override suspend fun stats(): ListeningStats = groupedStats
        }

        val v13 = api.withClientCompat(StatsApi::class.java, ResponseShaper(ClientInfo(13))).stats()

        assertEquals(listOf(single, albumTrack, solo), v13.topSongs)
        assertEquals(listOf(newSingle, newAlbumTrack, newSolo), v13.discoveries.songs)
        assertTrue((v13.topSongs + v13.discoveries.songs).all { it.versions.isEmpty() })
        assertEquals(listOf(200L, 100L, 300L), v13.discoveries.songs.map { it.firstListenedAt })
        assertEquals(groupedStats.copy(topSongs = v13.topSongs, discoveries = v13.discoveries), v13)
    }

    @Test
    fun `clients at api version 14 keep ISRC groups`(): Unit = runBlocking {
        assertEquals(groupedStats, ResponseShaper(ClientInfo(14)).shape(groupedStats))
        assertEquals(groupedStats, ResponseShaper(ClientInfo(ApiVersion.CURRENT)).shape(groupedStats))
    }

    @Test
    fun `default shaper is identity`() = runBlocking {
        val shaper = object : ResponseShaper(ClientInfo.LEGACY, rules = emptyList()) {
            override val isNoop: Boolean get() = false
        }
        val identity = fake.withClientCompat(SongApi::class.java, shaper)
        assertEquals(userSong, identity.one())
        assertEquals("Title", identity.nowPlaying().song.title)
    }

    private val lyricsInfo = SongLyricsInfo(available = true, syncLevel = LyricsSyncLevel.WORD, levels = setOf(LyricsSyncLevel.WORD))

    private class RecordingPrefetch : CompatRule {
        override val feature = ClientFeature.LYRICS_SERVICE
        val calls = mutableListOf<Set<UUID>>()

        override suspend fun prefetch(songIds: Set<UUID>) {
            calls += songIds.toSet()
        }
    }

    @Test
    fun `lyrics info is cleared for clients below api version 11 and kept from 11`() = runBlocking {
        val api = object : SongApi by fake {
            override suspend fun one() = userSong.copy(lyricsInfo = lyricsInfo)
            override suspend fun plain() = song.copy(lyricsInfo = lyricsInfo)
            override suspend fun page() = PaginatedResponse(listOf(userSong.copy(lyricsInfo = lyricsInfo)), total = 1)
        }
        val v10 = api.withClientCompat(SongApi::class.java, ResponseShaper(ClientInfo(10)))
        assertNull(v10.one()!!.lyricsInfo)
        assertNull(v10.plain().lyricsInfo)
        assertNull(v10.page().data.single().lyricsInfo)

        val current = api.withClientCompat(SongApi::class.java, ResponseShaper(ClientInfo(11)))
        assertEquals(lyricsInfo, current.one()!!.lyricsInfo)
        assertEquals(lyricsInfo, current.plain().lyricsInfo)
    }

    @Test
    fun `old clients always have an active rule and current clients none for songs`() {
        assertEquals(false, ResponseShaper(ClientInfo(10, uiSchemaVersion = UiSchemaVersion.CURRENT)).isNoop)
        assertEquals(false, ResponseShaper(ClientInfo(11, uiSchemaVersion = UiSchemaVersion.CURRENT)).isNoop)
        assertEquals(true, ResponseShaper(ClientInfo(ApiVersion.CURRENT, uiSchemaVersion = UiSchemaVersion.CURRENT)).isNoop)
        assertEquals(true, ResponseShaper(ClientInfo(11), rules = listOf(LegacyLyricsCompat)).isNoop)
    }

    @Test
    fun `prefetch runs once per response with every walked song`() = runBlocking {
        val rule = RecordingPrefetch()
        val shaper = ResponseShaper(ClientInfo(10), rules = listOf(rule))
        val other = userSong.copy(id = UUID.randomUUID())
        val playing = userSong.copy(id = UUID.randomUUID())

        shaper.shape(RecentListens(NowPlaying(playing, 1), listOf(ListenedSong(userSong, 2), ListenedSong(other, 3))))
        shaper.shape(PaginatedResponse(listOf(userSong, other), total = 2))
        shaper.shape(mapOf("a" to song))
        shaper.shape("no songs")

        assertEquals(
            listOf(setOf(playing.id, userSong.id, other.id), setOf(userSong.id, other.id), setOf(song.id)),
            rule.calls,
        )
    }

    @Test
    fun `a flow prefetches per emitted item`() = runBlocking {
        val rule = RecordingPrefetch()
        val second = song.copy(id = UUID.randomUUID())
        val shaped = ResponseShaper(ClientInfo(10), rules = listOf(rule)).shape(flowOf(song, second)) as Flow<*>
        shaped.toList()
        assertEquals(listOf(setOf(song.id), setOf(second.id)), rule.calls)
    }
}
