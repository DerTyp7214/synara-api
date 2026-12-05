package dev.dertyp.services

import dev.dertyp.DbDialect
import dev.dertyp.TestDatabase
import dev.dertyp.core.db.dbQuery
import dev.dertyp.data.RecommendationWindow
import dev.dertyp.data.UserSong
import dev.dertyp.db.*
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.jdbc.insert
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlin.math.abs
import kotlin.time.Duration.Companion.days

class RecommendationServingServiceTest {
    private val testAlbumId = UUID.randomUUID()
    private val userId = UUID.randomUUID()
    private val listenService = mockk<ListenService>()

    private fun userSong(id: UUID) = UserSong(
        id = id,
        title = "Song",
        artists = emptyList(),
        album = null,
        duration = 0,
        explicit = false,
        path = "",
    )

    private fun setup(dialect: DbDialect) = runBlocking {
        TestDatabase.connect(
            dialect, "recommendation_serving_test",
            AlbumTable, SongTable, UserTable, UserSongTable, SongAudioEmbeddingTable, SongAudioFeatureTable,
            SongEmbeddingTable
        )
        val songService = spyk(SongService())
        coEvery { songService.byIds(any<List<UUID>>(), any<UUID>()) } answers {
            firstArg<List<UUID>>().map { userSong(it) }
        }
        startKoin {
            modules(module {
                single { songService }
                single { listenService }
            })
        }
        coEvery { listenService.songIdsHeardSince(any(), any()) } returns emptySet()
        dbQuery {
            AlbumTable.insert {
                it[AlbumTable.id] = testAlbumId
                it[AlbumTable.name] = "Album"
            }
            UserTable.insert {
                it[UserTable.id] = userId
                it[UserTable.username] = "user"
                it[UserTable.passwordHash] = "x"
            }
        }
    }

    private suspend fun user(): UUID {
        val id = UUID.randomUUID()
        dbQuery {
            UserTable.insert {
                it[UserTable.id] = id
                it[UserTable.username] = "user_$id"
                it[UserTable.passwordHash] = "x"
            }
        }
        return id
    }

    private suspend fun like(owner: UUID, song: UUID, superLiked: Boolean) {
        dbQuery {
            UserSongTable.insert {
                it[UserSongTable.userId] = owner
                it[UserSongTable.songId] = song
                it[UserSongTable.isFavourite] = true
                it[UserSongTable.superLikedAt] = if (superLiked) 1_000L else null
            }
        }
    }

    @AfterEach
    fun tearDown() {
        stopKoin()
        TestDatabase.cleanUp()
    }

    private fun pack(vararg values: Float): ByteArray {
        val buffer = ByteBuffer.allocate(values.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        values.forEach { buffer.putFloat(it) }
        return buffer.array()
    }

    private suspend fun song(): UUID {
        val id = UUID.randomUUID()
        dbQuery {
            SongTable.insert {
                it[SongTable.filePath] = "/music/${UUID.randomUUID()}.flac"
                it[SongTable.id] = id
                it[SongTable.albumId] = testAlbumId
            }
        }
        return id
    }

    private suspend fun audio(vector: ByteArray, peak: ByteArray? = null, model: String = "effnet_v2"): UUID {
        val id = song()
        dbQuery {
            SongAudioEmbeddingTable.insert {
                it[SongAudioEmbeddingTable.songId] = id
                it[SongAudioEmbeddingTable.vector] = vector
                it[SongAudioEmbeddingTable.peakVector] = peak
                it[SongAudioEmbeddingTable.dim] = vector.size / 4
                it[SongAudioEmbeddingTable.modelVersion] = model
                it[SongAudioEmbeddingTable.updatedAt] = 1L
            }
        }
        return id
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `similar songs rank the blended vectors of the dominant model and skip older embeddings`(
        dialect: DbDialect
    ): Unit = runBlocking {
        setup(dialect)
        val seed = audio(pack(1f, 0f, 0f, 0f))
        val peakMatch = audio(pack(0f, 1f, 0f, 0f), peak = pack(1f, 0f, 0f, 0f))
        val close = audio(pack(0.9f, 0f, 0.44f, 0f))
        val far = audio(pack(0f, 0f, 0f, 1f))
        audio(pack(1f, 0f), model = "musicnn_v1")

        val result = RecommendationServingService().similarSongs(listOf(seed), userId, 10)

        assertEquals(listOf(close, peakMatch, far), result.map { it.id })
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `without audio embeddings the trained song vectors are ranked`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val ids = List(3) { song() }
        val vectors = listOf(pack(1f, 0f), pack(0.8f, 0.6f), pack(0f, 1f))
        dbQuery {
            ids.zip(vectors).forEach { (id, vector) ->
                SongEmbeddingTable.insert {
                    it[SongEmbeddingTable.songId] = id
                    it[SongEmbeddingTable.vector] = vector
                    it[SongEmbeddingTable.dim] = 2
                    it[SongEmbeddingTable.modelVersion] = "hybrid_v1"
                    it[SongEmbeddingTable.updatedAt] = 1L
                }
            }
        }

        val result = RecommendationServingService().similarSongs(listOf(ids[0]), userId, 10)

        assertEquals(listOf(ids[1], ids[2]), result.map { it.id })
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `the mix covers both taste clusters of the recent listens`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val trapSeeds = List(6) { i -> audio(pack(1f, 0.01f * i, 0f, 0f, 0f, 0f)) }
        val metalSeeds = List(2) { i -> audio(pack(0f, 0f, 0f, 1f, 0.01f * i, 0f)) }
        val trap = List(6) { i -> audio(pack(1f, 0f, 0.05f * (i + 1), 0f, 0f, 0f)) }
        val metal = List(6) { i -> audio(pack(0f, 0f, 0f, 1f, 0f, 0.05f * (i + 1))) }
        coEvery { listenService.recentSeedWeights(userId, any()) } returns
            (trapSeeds + metalSeeds).associateWith { 1f }

        val result = RecommendationServingService().mix(userId, RecommendationWindow.WEEK, 4).map { it.id }

        assertEquals(listOf(trap[0], trap[1], metal[0], trap[2]), result)
    }

    private class Library(
        val trapSeeds: List<UUID>,
        val metalSeeds: List<UUID>,
        val trap: List<UUID>,
        val metal: List<UUID>,
    )

    private suspend fun twoStyleLibrary(): Library {
        val library = Library(
            List(6) { i -> audio(pack(1f, 0.01f * i, 0f, 0f, 0f, 0f, 0f)) },
            List(2) { i -> audio(pack(0f, 0f, 0f, 1f, 0.01f * i, 0f, 0f)) },
            List(6) { i -> audio(pack(1f, 0f, 0.05f * (i + 1), 0f, 0f, 0f, 0f)) },
            List(6) { i -> audio(pack(0f, 0f, 0f, 1f, 0f, 0.05f * (i + 1), 0f)) },
        )
        (library.trapSeeds + library.metalSeeds).forEach { like(userId, it, superLiked = true) }
        return library
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `the super-like mix is seeded only by the user's super-likes and covers both styles`(
        dialect: DbDialect
    ): Unit = runBlocking {
        setup(dialect)
        val library = twoStyleLibrary()
        val stranger = user()
        val favourites = List(4) { i -> audio(pack(0f, 0f, 0f, 0f, 0f, 0f, 1f + 0.01f * i)) }
        val strangerSuperLikes = List(4) { i -> audio(pack(0f, 0.01f * i, 0f, 0f, 0f, 0f, 1f)) }
        favourites.forEach { like(userId, it, superLiked = false) }
        strangerSuperLikes.forEach { like(stranger, it, superLiked = true) }

        val result = RecommendationServingService().superLikeMix(userId, 4).map { it.id }

        assertEquals(listOf(library.trap[0], library.trap[1], library.metal[0], library.trap[2]), result)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `the super-like mix leaves out super-liked songs and songs heard in the last seven days`(
        dialect: DbDialect
    ): Unit = runBlocking {
        setup(dialect)
        val library = twoStyleLibrary()
        val heard = setOf(library.trap[0], library.metal[1])
        coEvery { listenService.songIdsHeardSince(userId, any()) } returns heard

        val before = System.currentTimeMillis()
        val result = RecommendationServingService().superLikeMix(userId, 100).map { it.id }

        assertEquals(listOf(library.trap[1], library.trap[2], library.metal[0], library.trap[3]), result.take(4))
        assertEquals((library.trap + library.metal - heard).toSet(), result.toSet())
        assertTrue(result.none { it in library.trapSeeds || it in library.metalSeeds })
        coVerify {
            listenService.songIdsHeardSince(userId, match { abs(it - (before - 7.days.inWholeMilliseconds)) < 60_000 })
        }
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `the super-like mix is empty without super-likes`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val favourite = audio(pack(1f, 0f, 0f))
        audio(pack(0.9f, 0.1f, 0f))
        like(userId, favourite, superLiked = false)

        assertEquals(emptyList<UUID>(), RecommendationServingService().superLikeMix(userId, 10).map { it.id })
    }
}
