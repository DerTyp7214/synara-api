package dev.dertyp.services.sync

import dev.dertyp.DbDialect
import dev.dertyp.TestDatabase
import dev.dertyp.core.HttpClientFactory
import dev.dertyp.data.ListenBackupConfig
import dev.dertyp.db.*
import dev.dertyp.listenbackup.BackupListen
import dev.dertyp.listenbackup.ListenBackupBatch
import dev.dertyp.listenbackup.ListenBackupPage
import dev.dertyp.listenbackup.ListenBackupProtocol
import dev.dertyp.listenbackup.ListenBackupServer
import dev.dertyp.services.ListenService
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.content.TextContent
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import java.util.*
import java.util.concurrent.CopyOnWriteArrayList

class ListenBackupServiceTest {
    private lateinit var database: Database
    private lateinit var service: ListenBackupService
    private val received = CopyOnWriteArrayList<ListenBackupBatch>()
    private val receivedKeys = CopyOnWriteArrayList<String?>()
    private var failNext = false
    private val json = Json { ignoreUnknownKeys = true }
    private val remoteListens = mutableMapOf<UUID, List<BackupListen>>()
    private val pageRequests = CopyOnWriteArrayList<Map<String, String?>>()
    private lateinit var listenService: ListenService

    private fun remotePage(serverId: UUID, afterUpdatedAt: Long?, afterId: UUID?, limit: Int): ListenBackupPage {
        val ordered = remoteListens[serverId].orEmpty()
            .sortedWith(compareBy<BackupListen>({ it.updatedAt }, { it.id }))
            .filter {
                afterUpdatedAt == null || it.updatedAt > afterUpdatedAt ||
                    (it.updatedAt == afterUpdatedAt && afterId != null && it.id > afterId)
            }
        return ListenBackupPage(ordered.take(limit), ordered.size > limit)
    }

    private fun setup(dialect: DbDialect) {
        database = TestDatabase.connect(
            dialect, "listen_backup_test",
            UserTable,
            ImageTable,
            AlbumTable,
            ArtistTable,
            SongTable, SongVariantTable,
            ListenBrainzUserTable,
            ListenTable,
            ListenBackupConfigTable,
        )
        val engine = MockEngine { request ->
            receivedKeys.add(request.headers[ListenBackupProtocol.KEY_HEADER])
            when {
                failNext -> {
                    failNext = false
                    respond("boom", HttpStatusCode.InternalServerError)
                }

                request.method == HttpMethod.Get && request.url.encodedPath.endsWith(ListenBackupProtocol.LISTENS_PATH) -> {
                    val params = request.url.parameters
                    pageRequests.add(
                        listOf(
                            ListenBackupProtocol.SERVER_ID_PARAM,
                            ListenBackupProtocol.AFTER_UPDATED_AT_PARAM,
                            ListenBackupProtocol.AFTER_ID_PARAM,
                            ListenBackupProtocol.LIMIT_PARAM,
                        ).associateWith { params[it] }
                    )
                    val page = remotePage(
                        UUID.fromString(params[ListenBackupProtocol.SERVER_ID_PARAM]!!),
                        params[ListenBackupProtocol.AFTER_UPDATED_AT_PARAM]?.toLong(),
                        params[ListenBackupProtocol.AFTER_ID_PARAM]?.let { UUID.fromString(it) },
                        params[ListenBackupProtocol.LIMIT_PARAM]!!.toInt(),
                    )
                    respond(
                        json.encodeToString(page),
                        HttpStatusCode.OK,
                        headersOf("Content-Type", ContentType.Application.Json.toString()),
                    )
                }

                request.url.encodedPath.endsWith(ListenBackupProtocol.SERVERS_PATH) -> respond(
                    json.encodeToString(
                        remoteListens.map { (serverId, listens) ->
                            ListenBackupServer(serverId, listens.size.toLong(), 1234L, listens.maxOfOrNull { it.updatedAt })
                        }
                    ),
                    HttpStatusCode.OK,
                    headersOf("Content-Type", ContentType.Application.Json.toString()),
                )

                request.url.encodedPath.endsWith(ListenBackupProtocol.LISTENS_PATH) -> {
                    val body = (request.body as TextContent).text
                    val batch = json.decodeFromString<ListenBackupBatch>(body)
                    received.add(batch)
                    respond(
                        """{"received":${batch.listens.size}}""",
                        HttpStatusCode.OK,
                        headersOf("Content-Type", ContentType.Application.Json.toString()),
                    )
                }

                request.url.encodedPath.endsWith(ListenBackupProtocol.HEALTH_PATH) -> respond(
                    """{"ok":true,"listenCount":3}""",
                    HttpStatusCode.OK,
                    headersOf("Content-Type", ContentType.Application.Json.toString()),
                )

                request.url.encodedPath.endsWith(ListenBackupProtocol.STATUS_PATH) -> respond(
                    """{"serverId":null,"listenCount":3,"lastReceivedAt":null,"maxUpdatedAt":null}""",
                    HttpStatusCode.OK,
                    headersOf("Content-Type", ContentType.Application.Json.toString()),
                )

                else -> respond("not found", HttpStatusCode.NotFound)
            }
        }
        val client = HttpClient(engine) {
            install(ContentNegotiation) { json(json) }
        }
        val httpClientFactory = mockk<HttpClientFactory>()
        every { httpClientFactory.shared<HttpClientEngineConfig>(any(), any(), any(), any()) } returns client
        listenService = mockk(relaxed = true)
        startKoin {
            modules(module {
                single { httpClientFactory }
                single { listenService }
            })
        }
        service = ListenBackupService()
    }

    @AfterEach
    fun tearDown() {
        stopKoin()
        received.clear()
        receivedKeys.clear()
        failNext = false
        remoteListens.clear()
        pageRequests.clear()
        TestDatabase.cleanUp()
    }

    private fun insertUser(): UUID = transaction(database) {
        val uid = UUID.randomUUID()
        UserTable.insert {
            it[id] = uid
            it[username] = "user_$uid"
            it[passwordHash] = "x"
        }
        uid
    }

    private fun insertListen(userId: UUID, source: ListenSource, updatedAt: Long, msPlayed: Long? = 200_000L): UUID =
        transaction(database) {
            val id = UUID.randomUUID()
            ListenTable.insert {
                it[ListenTable.id] = id
                it[ListenTable.userId] = userId
                it[listenedAt] = updatedAt
                it[listenSource] = source
                it[ListenTable.msPlayed] = msPlayed
                it[ListenTable.updatedAt] = updatedAt
                it[trackName] = "Track $updatedAt"
            }
            id
        }

    private fun receivedIds(): List<UUID> = received.flatMap { batch -> batch.listens.map { it.id } }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `sync is skipped until enabled and configured`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val user = insertUser()
        insertListen(user, ListenSource.LOCAL, 1000L)

        assertEquals("disabled", service.sync { _, _ -> }["skipped"])
        service.updateConfig(ListenBackupConfig(enabled = false, url = ""))
        assertEquals("disabled", service.sync { _, _ -> }["skipped"])
        assertTrue(received.isEmpty())

        val state = service.getState()
        assertEquals(1L, state.pendingCount)
        assertFalse(state.hasKey)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `sync pushes only local listens and advances the cursor`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val user = insertUser()
        val local1 = insertListen(user, ListenSource.LOCAL, 1000L)
        val local2 = insertListen(user, ListenSource.LOCAL, 2000L)
        insertListen(user, ListenSource.LISTENBRAINZ, 3000L)

        service.updateConfig(ListenBackupConfig(enabled = true, url = "http://backup.local:8082/", key = "secret"))
        val result = service.sync { _, _ -> }

        assertEquals(2, result["sent"])
        assertEquals(setOf(local1, local2), receivedIds().toSet())
        assertTrue(receivedKeys.all { it == "secret" })
        val serverId = service.getState().serverId
        assertTrue(received.all { it.serverId == serverId })
        assertEquals(200_000L, received.first().listens.first().msPlayed)

        val state = service.getState()
        assertEquals(2000L, state.lastSyncedUpdatedAt)
        assertEquals(0L, state.pendingCount)
        assertEquals(2, state.lastSyncedCount)
        assertNull(state.lastError)
        assertNotNull(state.lastSyncAt)
        assertTrue(state.hasKey)
        assertNull(state.config.key)

        received.clear()
        assertEquals(0, service.sync { _, _ -> }["sent"])
        assertTrue(received.isEmpty())
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `locally updated listens are pushed again`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val user = insertUser()
        val local1 = insertListen(user, ListenSource.LOCAL, 1000L)
        insertListen(user, ListenSource.LOCAL, 2000L)
        service.updateConfig(ListenBackupConfig(enabled = true, url = "http://backup.local:8082"))
        service.sync { _, _ -> }
        received.clear()

        transaction(database) {
            ListenTable.update({ ListenTable.id eq local1 }) {
                it[msPlayed] = 999L
                it[updatedAt] = 5000L
            }
        }

        assertEquals(1L, service.getState().pendingCount)
        assertEquals(1, service.sync { _, _ -> }["sent"])
        assertEquals(listOf(local1), receivedIds())
        assertEquals(999L, received.single().listens.single().msPlayed)
        assertEquals(5000L, service.getState().lastSyncedUpdatedAt)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `resetCursor pushes everything again and batches respect batchSize`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val user = insertUser()
        val ids = (1..5).map { insertListen(user, ListenSource.LOCAL, it * 1000L) }
        val sameStamp = (1..3).map { insertListen(user, ListenSource.LOCAL, 9000L) }
        service.updateConfig(ListenBackupConfig(enabled = true, url = "http://backup.local:8082", batchSize = 2))

        assertEquals(8, service.sync { _, _ -> }["sent"])
        assertEquals((ids + sameStamp).toSet(), receivedIds().toSet())
        assertEquals(8, receivedIds().size)
        assertTrue(received.all { it.listens.size <= 2 })
        received.clear()

        service.resetCursor()
        assertEquals(0L, service.getState().lastSyncedUpdatedAt)
        assertEquals(8L, service.getState().pendingCount)
        assertEquals(8, service.sync { _, _ -> }["sent"])
        assertEquals((ids + sameStamp).toSet(), receivedIds().toSet())
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `receiver failure is recorded and cursor is kept`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val user = insertUser()
        insertListen(user, ListenSource.LOCAL, 1000L)
        service.updateConfig(ListenBackupConfig(enabled = true, url = "http://backup.local:8082"))

        failNext = true
        assertThrows<IllegalStateException> { service.sync { _, _ -> } }
        val failed = service.getState()
        assertTrue(failed.lastError!!.contains("500"))
        assertEquals(0L, failed.lastSyncedUpdatedAt)
        assertEquals(1L, failed.pendingCount)

        assertEquals(1, service.sync { _, _ -> }["sent"])
        assertNull(service.getState().lastError)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `updateConfig validates input and keeps the key when null`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        assertThrows<IllegalArgumentException> { service.updateConfig(ListenBackupConfig(enabled = true, url = "")) }
        assertThrows<IllegalArgumentException> {
            service.updateConfig(
                ListenBackupConfig(
                    url = "ftp://x",
                    batchSize = 10
                )
            )
        }
        assertThrows<IllegalArgumentException> {
            service.updateConfig(
                ListenBackupConfig(
                    url = "http://x",
                    batchSize = 0
                )
            )
        }

        service.updateConfig(ListenBackupConfig(enabled = true, url = "http://x", key = "k1", batchSize = 10))
        assertTrue(service.getState().hasKey)
        service.updateConfig(ListenBackupConfig(enabled = true, url = "http://y", key = null, batchSize = 10))
        assertTrue(service.getState().hasKey)
        assertEquals("http://y", service.getState().config.url)
        service.updateConfig(ListenBackupConfig(enabled = false, url = "http://y", key = "", batchSize = 10))
        assertFalse(service.getState().hasKey)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `testConnection reports remote count`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        assertFalse(service.testConnection(null).ok)

        val ok = service.testConnection(ListenBackupConfig(url = "http://backup.local:8082", key = "abc"))
        assertTrue(ok.ok)
        assertEquals(3L, ok.remoteListenCount)
        assertEquals(listOf(null, "abc"), receivedKeys)

        failNext = true
        val failed = service.testConnection(ListenBackupConfig(url = "http://backup.local:8082"))
        assertFalse(failed.ok)
        assertTrue(failed.message!!.contains("500"))
    }

    private fun insertSong(): UUID = transaction(database) {
        val songId = UUID.randomUUID()
        val albumId = AlbumTable.insert { it[name] = "Album" }[AlbumTable.id]
        SongTable.insert {
            it[id] = songId
            it[title] = "Song"
            it[this.albumId] = albumId
        }
        songId
    }

    private fun backupListen(userId: UUID?, songId: UUID?, updatedAt: Long, id: UUID = UUID.randomUUID()) =
        BackupListen(
            id = id,
            userId = userId,
            songId = songId,
            recordingMbid = UUID.randomUUID(),
            recordingMsid = null,
            releaseMbid = null,
            isrcs = "DEA000000001",
            artistMbids = null,
            trackName = "Track $updatedAt",
            artistName = "Artist",
            releaseName = "Release",
            listenedAt = updatedAt - 500L,
            msPlayed = 180_000L,
            updatedAt = updatedAt,
        )

    private fun storedListens() = transaction(database) {
        ListenTable.selectAll().associateBy { it[ListenTable.id].value }
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `restore inserts missing listens and keeps existing ones`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val user = insertUser()
        val song = insertSong()
        service.updateConfig(ListenBackupConfig(url = "http://backup.local:8082", key = "secret"))
        val serverId = service.getState().serverId
        val existingId = insertListen(user, ListenSource.LOCAL, 1000L, msPlayed = 42L)
        val missing = backupListen(user, song, 2000L)
        val goneSong = backupListen(user, UUID.randomUUID(), 3000L)
        remoteListens[serverId] = listOf(
            backupListen(user, song, 1500L, id = existingId),
            missing,
            goneSong,
        )

        val result = service.restore(null, null, false)

        assertEquals(serverId, result.sourceServerId)
        assertEquals(3, result.fetched)
        assertEquals(2, result.inserted)
        assertEquals(1, result.alreadyPresent)
        assertEquals(0, result.reassigned)
        assertEquals(0, result.skippedUnknownUser)
        assertEquals(1, result.withoutSong)
        assertFalse(result.adopted)

        val stored = storedListens()
        assertEquals(3, stored.size)
        assertEquals(42L, stored.getValue(existingId)[ListenTable.msPlayed])
        assertEquals(1000L, stored.getValue(existingId)[ListenTable.updatedAt])

        val restored = stored.getValue(missing.id)
        assertEquals(user, restored[ListenTable.userId]?.value)
        assertEquals(song, restored[ListenTable.songId]?.value)
        assertEquals(missing.listenedAt, restored[ListenTable.listenedAt])
        assertEquals(missing.msPlayed, restored[ListenTable.msPlayed])
        assertEquals(missing.recordingMbid, restored[ListenTable.recordingMbid])
        assertEquals(missing.isrcs, restored[ListenTable.isrcs])
        assertEquals(ListenSource.LOCAL, restored[ListenTable.listenSource])
        assertTrue(restored[ListenTable.updatedAt] > missing.updatedAt)

        val withoutSong = stored.getValue(goneSong.id)
        assertNull(withoutSong[ListenTable.songId])
        assertNull(withoutSong[ListenTable.playedSongId])
        assertEquals(goneSong.recordingMbid, withoutSong[ListenTable.recordingMbid])
        assertEquals(goneSong.trackName, withoutSong[ListenTable.trackName])

        assertTrue(receivedKeys.all { it == "secret" })
        assertEquals(serverId.toString(), pageRequests.single()[ListenBackupProtocol.SERVER_ID_PARAM])
        coVerify(exactly = 1) { listenService.listensChanged(match { it.toSet() == setOf(user) }) }

        val again = service.restore(null, null, false)
        assertEquals(0, again.inserted)
        assertEquals(3, again.alreadyPresent)
        coVerify(exactly = 1) { listenService.listensChanged(any()) }
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `restore skips unknown users without a target and reassigns them with one`(dialect: DbDialect): Unit =
        runBlocking {
            setup(dialect)
            val user = insertUser()
            val target = insertUser()
            service.updateConfig(ListenBackupConfig(url = "http://backup.local:8082"))
            val serverId = service.getState().serverId
            val known = backupListen(user, null, 1000L)
            val unknown = backupListen(UUID.randomUUID(), null, 2000L)
            val withoutUser = backupListen(null, null, 3000L)
            remoteListens[serverId] = listOf(known, unknown, withoutUser)

            val skipped = service.restore(null, null, false)
            assertEquals(1, skipped.inserted)
            assertEquals(2, skipped.skippedUnknownUser)
            assertEquals(0, skipped.reassigned)
            assertEquals(setOf(known.id), storedListens().keys)

            val reassigned = service.restore(null, target, false)
            assertEquals(2, reassigned.inserted)
            assertEquals(1, reassigned.alreadyPresent)
            assertEquals(2, reassigned.reassigned)
            assertEquals(0, reassigned.skippedUnknownUser)
            assertEquals(2, reassigned.withoutSong)
            val stored = storedListens()
            assertEquals(target, stored.getValue(unknown.id)[ListenTable.userId]?.value)
            assertEquals(target, stored.getValue(withoutUser.id)[ListenTable.userId]?.value)
            assertEquals(user, stored.getValue(known.id)[ListenTable.userId]?.value)
            coVerify { listenService.listensChanged(match { it.toSet() == setOf(target) }) }
        }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `restore rejects an unknown target user and requires a receiver`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        assertThrows<IllegalStateException> { service.restore(null, null, false) }
        service.updateConfig(ListenBackupConfig(url = "http://backup.local:8082"))
        assertThrows<IllegalArgumentException> { service.restore(null, UUID.randomUUID(), false) }
        assertTrue(pageRequests.isEmpty())
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `restore follows the cursor across pages`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val user = insertUser()
        service.updateConfig(ListenBackupConfig(url = "http://backup.local:8082", batchSize = 2))
        val serverId = service.getState().serverId
        val listens = listOf(
            backupListen(user, null, 1000L),
            backupListen(user, null, 2000L),
            backupListen(user, null, 2000L),
            backupListen(user, null, 2000L),
        )
        remoteListens[serverId] = listens

        val result = service.restore(null, null, false)

        assertEquals(4, result.fetched)
        assertEquals(4, result.inserted)
        assertEquals(listens.map { it.id }.toSet(), storedListens().keys)
        assertEquals(2, pageRequests.size)
        assertNull(pageRequests[0][ListenBackupProtocol.AFTER_UPDATED_AT_PARAM])
        assertEquals("2", pageRequests[0][ListenBackupProtocol.LIMIT_PARAM])
        val firstPage = listens.sortedWith(compareBy<BackupListen>({ it.updatedAt }, { it.id })).take(2)
        assertEquals(firstPage.last().updatedAt.toString(), pageRequests[1][ListenBackupProtocol.AFTER_UPDATED_AT_PARAM])
        assertEquals(firstPage.last().id.toString(), pageRequests[1][ListenBackupProtocol.AFTER_ID_PARAM])
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `restore from another server can adopt its id`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val user = insertUser()
        service.updateConfig(ListenBackupConfig(enabled = true, url = "http://backup.local:8082"))
        val ownId = service.getState().serverId
        insertListen(user, ListenSource.LOCAL, 1000L)
        service.sync { _, _ -> }
        assertEquals(1000L, service.getState().lastSyncedUpdatedAt)

        val otherId = UUID.randomUUID()
        remoteListens[otherId] = listOf(backupListen(user, null, 500L))

        val servers = service.listRemoteServers().associateBy { it.serverId }
        assertEquals(setOf(otherId), servers.keys)
        assertFalse(servers.getValue(otherId).isThisServer)
        assertEquals(1L, servers.getValue(otherId).listenCount)
        assertEquals(1234L, servers.getValue(otherId).lastReceivedAt)

        val kept = service.restore(otherId, null, false)
        assertEquals(1, kept.inserted)
        assertFalse(kept.adopted)
        assertEquals(ownId, service.getState().serverId)

        val adopted = service.restore(otherId, null, true)
        assertEquals(otherId, adopted.sourceServerId)
        assertEquals(1, adopted.alreadyPresent)
        assertTrue(adopted.adopted)
        val state = service.getState()
        assertEquals(otherId, state.serverId)
        assertEquals(0L, state.lastSyncedUpdatedAt)
        assertEquals(2L, state.pendingCount)
        assertTrue(service.listRemoteServers().single().isThisServer)

        val same = service.restore(null, null, true)
        assertEquals(otherId, same.sourceServerId)
        assertFalse(same.adopted)
    }
}
