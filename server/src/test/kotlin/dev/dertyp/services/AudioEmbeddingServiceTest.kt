package dev.dertyp.services

import dev.dertyp.ApiClient
import dev.dertyp.DbDialect
import dev.dertyp.TestDatabase
import dev.dertyp.config.ServerConfig
import dev.dertyp.core.ApplicationScope
import dev.dertyp.core.db.dbQuery
import dev.dertyp.db.*
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.config.MapApplicationConfig
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

class AudioEmbeddingServiceTest {
    private val testAlbumId = UUID.randomUUID()
    private var embedCalls = 0

    private val embedResponse = """
        {
          "modelVersion": "effnet_v2",
          "dim": 3,
          "results": [
            {
              "path": "/music/full.flac",
              "vector": [1.0, 0.0, 0.0],
              "peakVector": [0.0, 1.0, 0.0],
              "peakStartMs": 42000,
              "features": {
                "introToPeakSubDelta": 12.5,
                "peakSubDominance": 0.4,
                "hiHatOnsetDensity": 6.0,
                "midrangeScoop": null
              },
              "unknownField": true
            },
            {
              "path": "/music/bare.flac",
              "vector": [0.0, 0.0, 1.0],
              "peakVector": null,
              "peakStartMs": null,
              "features": null
            },
            {
              "path": "/music/failed.flac",
              "vector": null
            }
          ]
        }
    """.trimIndent()

    private fun setup(dialect: DbDialect) {
        TestDatabase.connect(
            dialect, "audio_embedding_test",
            AlbumTable, SongTable, SongAudioEmbeddingTable, SongAudioFeatureTable
        )
        startKoin {
            modules(module {
                single { ServerConfig(MapApplicationConfig("audioEmbed.url" to "http://embed")) }
            })
        }
        val client = HttpClient(MockEngine { request ->
            when (request.url.encodedPath) {
                "/health" -> respond(
                    """{"status":"ok","modelVersion":"effnet_v2"}""",
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                )

                "/embed" -> {
                    embedCalls++
                    respond(
                        embedResponse,
                        HttpStatusCode.OK,
                        headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                    )
                }

                else -> respondError(HttpStatusCode.NotFound)
            }
        }) {
            install(ContentNegotiation) { json(ApplicationScope.json) }
        }
        mockkObject(ApiClient)
        every { ApiClient.instance } returns client
    }

    @AfterEach
    fun tearDown() {
        unmockkAll()
        stopKoin()
        TestDatabase.cleanUp()
    }

    private suspend fun song(path: String): UUID {
        val id = UUID.randomUUID()
        dbQuery {
            SongTable.insert {
                it[SongTable.id] = id
                it[SongTable.title] = path
                it[SongTable.albumId] = testAlbumId
                it[SongTable.filePath] = path
            }
        }
        return id
    }

    private suspend fun album() = dbQuery {
        AlbumTable.insert {
            it[AlbumTable.id] = testAlbumId
            it[AlbumTable.name] = "Album"
        }
    }

    private suspend fun embedding(songId: UUID, modelVersion: String) = dbQuery {
        SongAudioEmbeddingTable.insert {
            it[SongAudioEmbeddingTable.songId] = songId
            it[SongAudioEmbeddingTable.vector] = pack(floatArrayOf(1f, 0f))
            it[SongAudioEmbeddingTable.dim] = 2
            it[SongAudioEmbeddingTable.modelVersion] = modelVersion
            it[SongAudioEmbeddingTable.updatedAt] = 1L
        }
    }

    private fun pack(values: FloatArray): ByteArray {
        val buffer = ByteBuffer.allocate(values.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        values.forEach { buffer.putFloat(it) }
        return buffer.array()
    }

    private fun unpack(bytes: ByteArray): FloatArray {
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(bytes.size / 4) { buffer.float }
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `songs without an embedding or with another model version are selected for embedding`(
        dialect: DbDialect
    ): Unit = runBlocking {
        setup(dialect)
        album()
        val missing = song("/music/missing.flac")
        val stale = song("/music/stale.flac")
        val current = song("/music/current.flac")
        val noFile = song("")
        embedding(stale, "musicnn_v1")
        embedding(current, "effnet_v2")
        embedding(noFile, "musicnn_v1")
        val service = AudioEmbeddingService()

        val todo = service.getUnembeddedSongs(service.currentModelVersion())

        assertEquals("effnet_v2", service.currentModelVersion())
        assertEquals(setOf(missing, stale), todo.map { it.id }.toSet())
        assertEquals(setOf("/music/missing.flac", "/music/stale.flac"), todo.map { it.path }.toSet())
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `the embed response stores whole track and peak vectors, the peak start and the features`(
        dialect: DbDialect
    ): Unit = runBlocking {
        setup(dialect)
        album()
        val full = song("/music/full.flac")
        val bare = song("/music/bare.flac")
        val failed = song("/music/failed.flac")
        embedding(bare, "musicnn_v1")
        dbQuery {
            SongAudioFeatureTable.insert {
                it[songId] = bare
                it[peakSubDominance] = 0.9
                it[modelVersion] = "musicnn_v1"
                it[updatedAt] = 1L
            }
        }
        val service = AudioEmbeddingService()

        val stored = service.embedAndStore(service.getUnembeddedSongs("effnet_v2"))

        assertEquals(2, stored)
        assertEquals(1, embedCalls)
        dbQuery {
            val embeddings = SongAudioEmbeddingTable.selectAll().associateBy { it[SongAudioEmbeddingTable.songId].value }
            assertEquals(setOf(full, bare), embeddings.keys)

            val fullRow = embeddings.getValue(full)
            assertArrayEquals(floatArrayOf(1f, 0f, 0f), unpack(fullRow[SongAudioEmbeddingTable.vector]))
            assertArrayEquals(floatArrayOf(0f, 1f, 0f), unpack(fullRow[SongAudioEmbeddingTable.peakVector]!!))
            assertEquals(42000, fullRow[SongAudioEmbeddingTable.peakStartMs])
            assertEquals(3, fullRow[SongAudioEmbeddingTable.dim])
            assertEquals("effnet_v2", fullRow[SongAudioEmbeddingTable.modelVersion])

            val bareRow = embeddings.getValue(bare)
            assertArrayEquals(floatArrayOf(0f, 0f, 1f), unpack(bareRow[SongAudioEmbeddingTable.vector]))
            assertNull(bareRow[SongAudioEmbeddingTable.peakVector])
            assertNull(bareRow[SongAudioEmbeddingTable.peakStartMs])
            assertEquals("effnet_v2", bareRow[SongAudioEmbeddingTable.modelVersion])

            val features = SongAudioFeatureTable.selectAll().toList()
            assertEquals(listOf(full), features.map { it[SongAudioFeatureTable.songId].value })
            val row = features.single()
            assertEquals(12.5, row[SongAudioFeatureTable.introToPeakSubDelta])
            assertEquals(0.4, row[SongAudioFeatureTable.peakSubDominance])
            assertEquals(6.0, row[SongAudioFeatureTable.hiHatOnsetDensity])
            assertNull(row[SongAudioFeatureTable.midrangeScoop])
            assertEquals("effnet_v2", row[SongAudioFeatureTable.modelVersion])
            assertEquals(0L, SongAudioEmbeddingTable.selectAll().where { SongAudioEmbeddingTable.songId eq failed }.count())
        }
    }
}
