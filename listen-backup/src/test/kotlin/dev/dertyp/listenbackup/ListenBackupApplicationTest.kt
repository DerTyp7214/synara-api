package dev.dertyp.listenbackup

import io.ktor.client.call.body
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.sqlite.SQLiteDataSource
import java.io.File
import java.util.UUID

class ListenBackupApplicationTest {
    private val dbFile = File.createTempFile("listen_backup", ".db")
    private val store = ListenBackupStore(SQLiteDataSource().apply { url = "jdbc:sqlite:${dbFile.absolutePath}" })

    @AfterEach
    fun tearDown() {
        dbFile.delete()
    }

    private fun ApplicationTestBuilder.jsonClient() = createClient {
        install(ContentNegotiation) { json() }
    }

    private fun listen(id: UUID, msPlayed: Long?, updatedAt: Long) = BackupListen(
        id = id,
        userId = UUID.randomUUID(),
        songId = null,
        recordingMbid = null,
        recordingMsid = null,
        releaseMbid = null,
        isrcs = "ABC",
        artistMbids = null,
        trackName = "Track",
        artistName = "Artist",
        releaseName = null,
        listenedAt = 1000L,
        msPlayed = msPlayed,
        updatedAt = updatedAt,
    )

    @Test
    fun `rejects uploads without a valid key and upserts by id`() = testApplication {
        application { backupModule(store, "secret") }
        val client = createClient {
            install(ContentNegotiation) { json() }
        }
        val serverId = UUID.randomUUID()
        val listenId = UUID.randomUUID()
        val batch = ListenBackupBatch(serverId, listOf(listen(listenId, 100L, 1L)))

        val unauthorized = client.post(ListenBackupProtocol.LISTENS_PATH) {
            contentType(ContentType.Application.Json)
            setBody(batch)
        }
        assertEquals(HttpStatusCode.Unauthorized, unauthorized.status)

        val wrongKey = client.get(ListenBackupProtocol.STATUS_PATH) {
            header(ListenBackupProtocol.KEY_HEADER, "nope")
        }
        assertEquals(HttpStatusCode.Unauthorized, wrongKey.status)

        val first = client.post(ListenBackupProtocol.LISTENS_PATH) {
            header(ListenBackupProtocol.KEY_HEADER, "secret")
            contentType(ContentType.Application.Json)
            setBody(batch)
        }
        assertEquals(HttpStatusCode.OK, first.status)
        assertEquals(1, first.body<ListenBackupBatchResult>().received)

        val second = client.post(ListenBackupProtocol.LISTENS_PATH) {
            header(ListenBackupProtocol.KEY_HEADER, "secret")
            contentType(ContentType.Application.Json)
            setBody(
                ListenBackupBatch(
                    serverId,
                    listOf(listen(listenId, 250L, 2L), listen(UUID.randomUUID(), null, 3L))
                )
            )
        }
        assertEquals(2, second.body<ListenBackupBatchResult>().received)

        val health = client.get(ListenBackupProtocol.HEALTH_PATH).body<ListenBackupHealth>()
        assertEquals(2L, health.listenCount)

        val status = client.get(ListenBackupProtocol.STATUS_PATH) {
            header(ListenBackupProtocol.KEY_HEADER, "secret")
            parameter(ListenBackupProtocol.SERVER_ID_PARAM, serverId.toString())
        }.body<ListenBackupStatus>()
        assertEquals(serverId, status.serverId)
        assertEquals(2L, status.listenCount)
        assertEquals(3L, status.maxUpdatedAt)
        assertNotNull(status.lastReceivedAt)

        val other = client.get(ListenBackupProtocol.STATUS_PATH) {
            header(ListenBackupProtocol.KEY_HEADER, "secret")
            parameter(ListenBackupProtocol.SERVER_ID_PARAM, UUID.randomUUID().toString())
        }.body<ListenBackupStatus>()
        assertEquals(0L, other.listenCount)
    }

    @Test
    fun `listens are paged by updatedAt and id per server`() = testApplication {
        application { backupModule(store, "secret") }
        val client = jsonClient()
        val serverId = UUID.randomUUID()
        val otherServerId = UUID.randomUUID()
        val listens = listOf(
            listen(UUID.randomUUID(), 1L, 10L),
            listen(UUID.randomUUID(), 2L, 20L),
            listen(UUID.randomUUID(), 3L, 20L),
            listen(UUID.randomUUID(), 4L, 20L),
            listen(UUID.randomUUID(), 5L, 30L),
        )
        store.upsert(ListenBackupBatch(serverId, listens))
        store.upsert(ListenBackupBatch(otherServerId, listOf(listen(UUID.randomUUID(), 9L, 15L))))

        val unauthorized = client.get(ListenBackupProtocol.LISTENS_PATH) {
            parameter(ListenBackupProtocol.SERVER_ID_PARAM, serverId.toString())
        }
        assertEquals(HttpStatusCode.Unauthorized, unauthorized.status)

        val missingServer = client.get(ListenBackupProtocol.LISTENS_PATH) {
            header(ListenBackupProtocol.KEY_HEADER, "secret")
        }
        assertEquals(HttpStatusCode.BadRequest, missingServer.status)

        val pages = mutableListOf<ListenBackupPage>()
        var afterUpdatedAt: Long? = null
        var afterId: UUID? = null
        do {
            val page = client.get(ListenBackupProtocol.LISTENS_PATH) {
                header(ListenBackupProtocol.KEY_HEADER, "secret")
                parameter(ListenBackupProtocol.SERVER_ID_PARAM, serverId.toString())
                parameter(ListenBackupProtocol.LIMIT_PARAM, 2)
                afterUpdatedAt?.let { parameter(ListenBackupProtocol.AFTER_UPDATED_AT_PARAM, it) }
                afterId?.let { parameter(ListenBackupProtocol.AFTER_ID_PARAM, it.toString()) }
            }.body<ListenBackupPage>()
            pages += page
            page.listens.lastOrNull()?.let {
                afterUpdatedAt = it.updatedAt
                afterId = it.id
            }
        } while (page.hasMore)

        assertEquals(listOf(2, 2, 1), pages.map { it.listens.size })
        assertEquals(listOf(true, true, false), pages.map { it.hasMore })
        val pagedIds = pages.flatMap { page -> page.listens.map { it.id } }
        assertEquals(listens.map { it.id }.toSet(), pagedIds.toSet())
        assertEquals(listens.size, pagedIds.size)
        val stamps = pages.flatMap { page -> page.listens.map { it.updatedAt } }
        assertEquals(stamps.sorted(), stamps)
        assertEquals(listens.first { it.updatedAt == 30L }, pages.last().listens.single())

        val afterLast = client.get(ListenBackupProtocol.LISTENS_PATH) {
            header(ListenBackupProtocol.KEY_HEADER, "secret")
            parameter(ListenBackupProtocol.SERVER_ID_PARAM, serverId.toString())
            parameter(ListenBackupProtocol.AFTER_UPDATED_AT_PARAM, 30L)
        }.body<ListenBackupPage>()
        assertTrue(afterLast.listens.isEmpty())
        assertFalse(afterLast.hasMore)

        val other = client.get(ListenBackupProtocol.LISTENS_PATH) {
            header(ListenBackupProtocol.KEY_HEADER, "secret")
            parameter(ListenBackupProtocol.SERVER_ID_PARAM, otherServerId.toString())
        }.body<ListenBackupPage>()
        assertEquals(listOf(9L), other.listens.map { it.msPlayed })
        assertFalse(other.hasMore)
    }

    @Test
    fun `servers are listed with their listen counts`() = testApplication {
        application { backupModule(store, "secret") }
        val client = jsonClient()
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()
        store.upsert(ListenBackupBatch(first, listOf(listen(UUID.randomUUID(), 1L, 10L), listen(UUID.randomUUID(), 2L, 40L))))
        store.upsert(ListenBackupBatch(second, listOf(listen(UUID.randomUUID(), 3L, 25L))))

        val unauthorized = client.get(ListenBackupProtocol.SERVERS_PATH)
        assertEquals(HttpStatusCode.Unauthorized, unauthorized.status)

        val servers = client.get(ListenBackupProtocol.SERVERS_PATH) {
            header(ListenBackupProtocol.KEY_HEADER, "secret")
        }.body<List<ListenBackupServer>>().associateBy { it.serverId }

        assertEquals(setOf(first, second), servers.keys)
        assertEquals(2L, servers.getValue(first).listenCount)
        assertEquals(40L, servers.getValue(first).maxUpdatedAt)
        assertNotNull(servers.getValue(first).lastReceivedAt)
        assertEquals(1L, servers.getValue(second).listenCount)
        assertEquals(25L, servers.getValue(second).maxUpdatedAt)
    }
}
