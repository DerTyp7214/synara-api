package dev.dertyp.services.sync

import dev.dertyp.DbDialect
import dev.dertyp.TestDatabase
import dev.dertyp.core.ChangeNotifier
import dev.dertyp.data.ChangeTopic
import dev.dertyp.data.LinkedListenGroupKey
import dev.dertyp.data.ListenGroupSource
import dev.dertyp.db.*
import dev.dertyp.plugins.HookBus
import dev.dertyp.services.ListenService
import dev.dertyp.services.SongService
import dev.dertyp.testing.*
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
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
import java.util.*

class ListenBrainzServiceTest : KoinTest {
    private lateinit var database: Database
    private lateinit var service: ListenBrainzService
    private val changeNotifier = mockk<ChangeNotifier>(relaxed = true)

    private fun setup(dialect: DbDialect) {
        startKoin {
            modules(module {
                single<HookBus> { mockk(relaxed = true) }
                single { mockk<SongService>() }
                single { ListenService() }
                single { changeNotifier }
            })
        }
        database = TestDatabase.connect(
            dialect, "listenbrainz_test",
            UserTable,
            ImageTable,
            AnimatedImageTable,
            AlbumTable,
            SongTable, SongVariantTable,
            MBRecordingTable,
            MBRecordingIsrcTable,
            SongMusicBrainzTable,
            ListenBrainzUserTable,
            UserListenBrainzLinkTable,
            ListenTable,
            ListenShareTable,
            ListenLinkTable,
            ListenSongRedirectTable,
        )
        service = ListenBrainzService()
    }

    @AfterEach
    fun tearDown() {
        stopKoin()
        TestDatabase.cleanUp()
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `rematchUnmatched links unmatched listens via stored overrides`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val mbid = UUID.randomUUID()
        val msid = UUID.randomUUID()
        val (lb, song1, song2) = transaction(database) {
            val userId = UUID.randomUUID()
            UserTable.insert {
                it[id] = userId
                it[username] = "user_$userId"
                it[passwordHash] = "x"
            }
            val lbId = UUID.randomUUID()
            ListenBrainzUserTable.insert {
                it[id] = lbId
                it[username] = "lb_$lbId"
            }
            UserListenBrainzLinkTable.insert {
                it[UserListenBrainzLinkTable.userId] = userId
                it[listenBrainzUserId] = lbId
            }
            val albumId = UUID.randomUUID()
            AlbumTable.insert {
                it[id] = albumId
                it[name] = "Album"
            }
            fun insertSong(): UUID {
                val sid = UUID.randomUUID()
                SongTable.insert {
                    it[SongTable.filePath] = "/music/${UUID.randomUUID()}.flac"
                    it[id] = sid
                    it[title] = "Song"
                    it[SongTable.albumId] = albumId
                }
                return sid
            }

            val song1 = insertSong()
            val song2 = insertSong()

            ListenLinkTable.insert {
                it[ListenLinkTable.userId] = userId
                it[songId] = song1
                it[recordingMbid] = mbid
                it[createdAt] = 1
            }
            ListenLinkTable.insert {
                it[ListenLinkTable.userId] = userId
                it[songId] = song2
                it[recordingMsid] = msid
                it[createdAt] = 2
            }

            fun insertListen(at: Long, rMbid: UUID? = null, rMsid: UUID? = null) {
                ListenTable.insert {
                    it[listenBrainzUserId] = lbId
                    it[recordingMbid] = rMbid
                    it[recordingMsid] = rMsid
                    it[listenedAt] = at
                    it[listenSource] = ListenSource.LISTENBRAINZ
                }
            }
            insertListen(100, rMbid = mbid)
            insertListen(200, rMsid = msid)
            insertListen(300, rMbid = UUID.randomUUID())

            Triple(lbId, song1, song2)
        }

        val updated = service.rematchUnmatched(lb)

        assertEquals(2, updated)
        transaction(database) {
            val byMbid = ListenTable.selectAll().where { ListenTable.recordingMbid eq mbid }.single()
            assertEquals(song1, byMbid[ListenTable.songId]?.value)
            val byMsid = ListenTable.selectAll().where { ListenTable.recordingMsid eq msid }.single()
            assertEquals(song2, byMsid[ListenTable.songId]?.value)
            val unrelated = ListenTable.selectAll().where { ListenTable.listenedAt eq 300L }.single()
            assertEquals(null, unrelated[ListenTable.songId])
        }
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `unlinking and re-matching announce the ListenBrainz status of the linked users`(dialect: DbDialect) =
        runBlocking {
            setup(dialect)
            val mbid = UUID.randomUUID()
            val (user, linkedUser, otherUser, lb) = transaction(database) {
                val u = insertUser()
                val linked = insertUser()
                val other = insertUser()
                val lb = insertLbUser()
                linkListenBrainzUser(u, lb)
                linkListenBrainzUser(linked, lb)
                val song = insertSong(insertAlbum())
                ListenLinkTable.insert {
                    it[ListenLinkTable.userId] = u
                    it[songId] = song
                    it[recordingMbid] = mbid
                    it[createdAt] = 1
                }
                ListenTable.insert {
                    it[listenBrainzUserId] = lb
                    it[recordingMbid] = mbid
                    it[listenedAt] = 100
                    it[listenSource] = ListenSource.LISTENBRAINZ
                }
                listOf(u, linked, other, lb)
            }

            assertEquals(1, service.rematchUnmatched(lb))
            verify(exactly = 1) { changeNotifier.notify(user, ChangeTopic.LISTENBRAINZ_STATUS) }
            verify(exactly = 1) { changeNotifier.notify(linkedUser, ChangeTopic.LISTENBRAINZ_STATUS) }

            service.unlink(user)
            verify(exactly = 2) { changeNotifier.notify(user, ChangeTopic.LISTENBRAINZ_STATUS) }
            verify(exactly = 1) { changeNotifier.notify(linkedUser, ChangeTopic.LISTENBRAINZ_STATUS) }
            verify(exactly = 0) { changeNotifier.notify(otherUser, any()) }
        }
    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `listens arriving after a relink resolve to the new song`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val mbid = UUID.randomUUID()
        val msid = UUID.randomUUID()
        val (user, lb, songA, songB) = transaction(database) {
            val u = insertUser()
            val lbId = insertLbUser()
            linkListenBrainzUser(u, lbId)
            val album = insertAlbum()
            val a = insertSong(album, title = "A")
            val b = insertSong(album, title = "B")
            ListenLinkTable.insert {
                it[ListenLinkTable.userId] = u
                it[songId] = a
                it[recordingMbid] = mbid
                it[recordingMsid] = msid
                it[createdAt] = 1
            }
            ListenTable.insert {
                it[listenBrainzUserId] = lbId
                it[songId] = a
                it[recordingMbid] = mbid
                it[recordingMsid] = msid
                it[listenedAt] = 100
                it[listenSource] = ListenSource.LISTENBRAINZ
            }
            listOf(u, lbId, a, b)
        }

        ListenService().relinkSong(
            user, songA, songB,
            listOf(LinkedListenGroupKey(ListenGroupSource.LISTENBRAINZ, recordingMbid = mbid)),
        )
        transaction(database) {
            fun insertNew(at: Long, rMbid: UUID?, rMsid: UUID?) {
                ListenTable.insert {
                    it[listenBrainzUserId] = lb
                    it[recordingMbid] = rMbid
                    it[recordingMsid] = rMsid
                    it[listenedAt] = at
                    it[listenSource] = ListenSource.LISTENBRAINZ
                }
            }
            insertNew(200, mbid, null)
            insertNew(300, null, msid)
        }

        assertEquals(2, service.rematchUnmatched(lb))

        transaction(database) {
            val songs = ListenTable.selectAll().map { it[ListenTable.songId]?.value }
            assertEquals(listOf(songB, songB, songB), songs)
        }
    }

    private fun insertTokenAccount(token: String?, userId: UUID? = null): UUID {
        val lbId = UUID.randomUUID()
        ListenBrainzUserTable.insert {
            it[id] = lbId
            it[username] = "lb_$lbId"
            it[ListenBrainzUserTable.token] = token
        }
        userId?.let { linkListenBrainzUser(it, lbId) }
        return lbId
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `apiToken prefers the caller's token, falls back to another stored one and is null without any`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val (withoutToken, blankToken, unlinked) = transaction(database) {
            val withoutToken = insertUser().also { insertTokenAccount(null, it) }
            val blankToken = insertUser().also { insertTokenAccount("  ", it) }
            Triple(withoutToken, blankToken, insertUser())
        }

        assertNull(service.apiToken(withoutToken))
        assertNull(service.apiToken(blankToken))
        assertNull(service.apiToken(unlinked))

        transaction(database) { insertTokenAccount("other-token") }

        assertEquals("other-token", service.apiToken(withoutToken))
        assertEquals("other-token", service.apiToken(blankToken))
        assertEquals("other-token", service.apiToken(unlinked))

        val owner = transaction(database) { insertUser().also { insertTokenAccount("own-token", it) } }

        assertEquals("own-token", service.apiToken(owner))
    }
}
