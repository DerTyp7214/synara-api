package dev.dertyp.services.recommendation

import dev.dertyp.DbDialect
import dev.dertyp.TestDatabase
import dev.dertyp.db.*
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

class TasteLibraryTest {
    private lateinit var database: Database
    private val testAlbumId = UUID.randomUUID()

    @AfterEach
    fun tearDown() {
        TestDatabase.cleanUp()
    }

    private fun setup(dialect: DbDialect) {
        database = TestDatabase.connect(
            dialect, "taste_library_test",
            AlbumTable, SongTable, UserTable, UserSongTable, SongAudioEmbeddingTable, SongAudioFeatureTable,
            SongEmbeddingTable
        )
        transaction(database) {
            AlbumTable.insert {
                it[AlbumTable.id] = testAlbumId
                it[AlbumTable.name] = "Album"
            }
        }
    }

    private fun pack(vararg values: Float): ByteArray {
        val buffer = ByteBuffer.allocate(values.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        values.forEach { buffer.putFloat(it) }
        return buffer.array()
    }

    private fun user(): UUID = UUID.randomUUID().also { id ->
        transaction(database) {
            UserTable.insert {
                it[UserTable.id] = id
                it[UserTable.username] = "user_$id"
                it[UserTable.passwordHash] = "x"
            }
        }
    }

    private fun song(vector: ByteArray? = null, peak: ByteArray? = null, model: String = "effnet_v2"): UUID =
        UUID.randomUUID().also { id ->
            transaction(database) {
                SongTable.insert {
                    it[SongTable.filePath] = "/music/${UUID.randomUUID()}.flac"
                    it[SongTable.id] = id
                    it[SongTable.albumId] = testAlbumId
                }
                if (vector != null) {
                    SongAudioEmbeddingTable.insert {
                        it[SongAudioEmbeddingTable.songId] = id
                        it[SongAudioEmbeddingTable.vector] = vector
                        it[SongAudioEmbeddingTable.peakVector] = peak
                        it[SongAudioEmbeddingTable.dim] = vector.size / 4
                        it[SongAudioEmbeddingTable.modelVersion] = model
                        it[SongAudioEmbeddingTable.updatedAt] = 1L
                    }
                }
            }
        }

    private fun like(owner: UUID, song: UUID, superLiked: Boolean) {
        transaction(database) {
            UserSongTable.insert {
                it[UserSongTable.userId] = owner
                it[UserSongTable.songId] = song
                it[UserSongTable.isFavourite] = true
                it[UserSongTable.superLikedAt] = if (superLiked) 1_000L else null
            }
        }
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `loads the dominant model's vectors, peak vectors and features with the user's super-likes`(
        dialect: DbDialect
    ) {
        setup(dialect)
        val owner = user()
        val stranger = user()
        val withFeatures = song(pack(1f, 0f), pack(0f, 1f))
        val plain = song(pack(0.6f, 0.8f))
        song(pack(1f, 0f, 0f), model = "musicnn_v1")
        val favourite = song(pack(0f, 1f))
        transaction(database) {
            SongAudioFeatureTable.insert {
                it[SongAudioFeatureTable.songId] = withFeatures
                it[SongAudioFeatureTable.introToPeakSubDelta] = 3.0
                it[SongAudioFeatureTable.peakSubDominance] = 0.4
                it[SongAudioFeatureTable.hiHatOnsetDensity] = null
                it[SongAudioFeatureTable.midrangeScoop] = 1.5
                it[SongAudioFeatureTable.modelVersion] = "effnet_v2"
                it[SongAudioFeatureTable.updatedAt] = 1L
            }
        }
        like(owner, withFeatures, superLiked = true)
        like(owner, favourite, superLiked = false)
        like(stranger, plain, superLiked = true)

        val library = TasteLibrary.load(database, owner, null)

        assertEquals("effnet_v2", library.model)
        assertEquals(setOf(withFeatures, plain, favourite), library.songs.map { it.id }.toSet())
        val loaded = library.songs.single { it.id == withFeatures }
        assertArrayEquals(floatArrayOf(1f, 0f), loaded.vector)
        assertArrayEquals(floatArrayOf(0f, 1f), loaded.peak)
        assertEquals(listOf(3.0, 0.4, 1.5), loaded.features!!.filterNot { it.isNaN() })
        assertTrue(loaded.features!![2].isNaN())
        assertNull(library.songs.single { it.id == plain }.features)
        assertEquals(listOf(withFeatures), library.superLiked)
    }
}
