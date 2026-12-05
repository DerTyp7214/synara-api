package dev.dertyp.migrations

import dev.dertyp.DbDialect
import dev.dertyp.TestDatabase
import dev.dertyp.config.ServerConfig
import dev.dertyp.core.db.SchemaTables
import dev.dertyp.data.TimecodeTagType
import dev.dertyp.db.*
import dev.dertyp.services.DatabaseManager
import io.ktor.server.config.MapApplicationConfig
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.exceptions.ExposedSQLException
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.exists
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.util.UUID

class SongPathMergeTest {
    private data class Like(
        val user: UUID,
        val song: UUID,
        val favourite: Boolean,
        val superLikedAt: Long?,
        val createdAt: Long,
        val updatedAt: Long,
    )

    private val userA = UUID.randomUUID()
    private val userB = UUID.randomUUID()
    private val testAlbum = UUID.randomUUID()
    private val artistX = UUID.randomUUID()
    private val artistY = UUID.randomUUID()
    private val playlistA = UUID.randomUUID()
    private val playlistB = UUID.randomUUID()
    private val userPlaylist = UUID.randomUUID()
    private val oldest = UUID.randomUUID()
    private val second = UUID.randomUUID()
    private val artistless = UUID.randomUUID()
    private val orphanKept = UUID.randomUUID()
    private val orphanDuplicate = UUID.randomUUID()
    private val tieKept = UUID.fromString("10000000-0000-4000-8000-000000000000")
    private val tieDuplicate = UUID.fromString("20000000-0000-4000-8000-000000000000")
    private val single = UUID.randomUUID()
    private val listenA = UUID.randomUUID()
    private val listenB = UUID.randomUUID()
    private val removed = setOf(second, artistless, orphanDuplicate, tieDuplicate)
    private val managers = mutableListOf<DatabaseManager>()

    @AfterEach
    fun tearDown() {
        managers.forEach { it.close() }
        TestDatabase.cleanUp()
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `an upgrade merges the songs that share a path before the path becomes unique`(dialect: DbDialect) {
        val database = TestDatabase.connectMigrated(dialect, "song_path_merge", upTo = "1.119")
        transaction(database) { seed() }

        val manager = manager(database, dialect)
        manager.init()

        assertEquals(
            setOf(
                SongPathMerge.Merged(oldest, setOf(second, artistless), setOf(userA, userB), setOf(userB)),
                SongPathMerge.Merged(orphanKept, setOf(orphanDuplicate), setOf(userA), emptySet()),
                SongPathMerge.Merged(tieKept, setOf(tieDuplicate), emptySet(), emptySet()),
            ),
            manager.mergedSongPaths.toSet()
        )
        transaction(database) {
            assertEquals(
                mapOf(
                    "/music/a.flac" to oldest,
                    "/music/b.flac" to orphanKept,
                    "/music/c.flac" to tieKept,
                    "/music/d.flac" to single,
                ),
                SongTable.select(SongTable.filePath, SongTable.id)
                    .associate { it[SongTable.filePath] to it[SongTable.id].value }
            )
            assertEquals(
                setOf(oldest to artistX, orphanKept to artistY, single to artistY),
                SongArtistTable.selectAll()
                    .map { it[SongArtistTable.songId].value to it[SongArtistTable.artistId].value }
                    .toSet()
            )
            assertEquals(
                setOf(
                    Like(userA, oldest, true, 300L, 1L, 40L),
                    Like(userB, oldest, true, null, 7L, 8L),
                    Like(userA, orphanKept, false, 900L, 3L, 4L),
                ),
                UserSongTable.selectAll().map {
                    Like(
                        it[UserSongTable.userId].value,
                        it[UserSongTable.songId].value,
                        it[UserSongTable.isFavourite],
                        it[UserSongTable.superLikedAt],
                        it[UserSongTable.createdAt],
                        it[UserSongTable.updatedAt],
                    )
                }.toSet()
            )
            assertEquals(
                mapOf(listenA to (oldest to oldest), listenB to (oldest to null)),
                ListenTable.selectAll().associate {
                    it[ListenTable.id].value to (it[ListenTable.songId]?.value to it[ListenTable.playedSongId]?.value)
                }
            )
            assertEquals(
                setOf(Triple(playlistA, oldest, 0), Triple(playlistB, oldest, 5), Triple(playlistB, orphanKept, 6)),
                PlaylistSongTable.selectAll().map {
                    Triple(it[PlaylistSongTable.playlistId].value, it[PlaylistSongTable.songId].value, it[PlaylistSongTable.position])
                }.toSet()
            )
            assertEquals(
                listOf(oldest to 1L, oldest to 2L),
                UserPlaylistSongTable.selectAll()
                    .orderBy(UserPlaylistSongTable.addedAt, SortOrder.ASC)
                    .map { it[UserPlaylistSongTable.songId].value to it[UserPlaylistSongTable.addedAt] }
            )
            assertEquals(
                mapOf(oldest to "kept", orphanKept to "orphan duplicate"),
                SongEmbeddingTable.selectAll().associate { it[SongEmbeddingTable.songId].value to it[SongEmbeddingTable.modelVersion] }
            )
            assertEquals(
                mapOf(oldest to "second", orphanKept to "orphan kept"),
                SongAudioFeatureTable.selectAll()
                    .associate { it[SongAudioFeatureTable.songId].value to it[SongAudioFeatureTable.modelVersion] }
            )
            assertEquals(
                listOf(userB to oldest),
                TimecodeTagTable.selectAll().map { it[TimecodeTagTable.userId].value to it[TimecodeTagTable.songId].value }
            )
            val leftovers = SchemaTables.all.flatMap { it.foreignKeys }
                .filter { it.targetTable == SongTable }
                .flatMap { it.from }
                .filter { it.table.exists() }
                .associate { column ->
                    "${column.table.tableName}.${column.name}" to
                        column.table.selectAll().count { (it[column] as EntityID<*>?)?.value in removed }
                }
                .filterValues { it > 0 }
            assertEquals(emptyMap<String, Int>(), leftovers)
        }
        assertThrows(ExposedSQLException::class.java) {
            transaction(database) { song(UUID.randomUUID(), "/music/a.flac", 9000L) }
        }
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `an upgrade without songs sharing a path merges nothing`(dialect: DbDialect) {
        val database = TestDatabase.connectMigrated(dialect, "song_path_merge_none", upTo = "1.119")
        transaction(database) {
            album()
            song(oldest, "/music/a.flac", 1000L)
            song(second, "/music/b.flac", 2000L)
        }

        val manager = manager(database, dialect)
        manager.init()

        assertEquals(emptyList<SongPathMerge.Merged>(), manager.mergedSongPaths)
        transaction(database) {
            assertEquals(setOf(oldest, second), SongTable.select(SongTable.id).map { it[SongTable.id].value }.toSet())
        }
    }

    private fun manager(database: Database, dialect: DbDialect): DatabaseManager {
        val settings = when (dialect) {
            DbDialect.POSTGRES -> listOf(
                "storage.driverClassName" to "org.postgresql.Driver",
                "storage.jdbcURL" to database.url,
                "storage.user" to TestDatabase.postgresContainer.username,
                "storage.password" to TestDatabase.postgresContainer.password,
            )

            DbDialect.SQLITE -> listOf(
                "storage.driverClassName" to "org.sqlite.JDBC",
                "storage.jdbcURL" to database.url,
                "storage.user" to "",
                "storage.password" to "",
            )
        }
        return DatabaseManager(ServerConfig(MapApplicationConfig(*settings.toTypedArray()))).also { managers += it }
    }

    private fun album() {
        AlbumTable.insert {
            it[id] = testAlbum
            it[name] = "Album"
        }
    }

    private fun song(songId: UUID, path: String, insertedAt: Long) {
        SongTable.insert {
            it[id] = songId
            it[title] = "Song"
            it[albumId] = testAlbum
            it[filePath] = path
            it[inserted] = insertedAt
        }
    }

    private fun seed() {
        listOf(userA, userB).forEach { user ->
            UserTable.insert {
                it[id] = user
                it[username] = "user_$user"
                it[passwordHash] = "hash"
            }
        }
        album()
        listOf(artistX, artistY).forEach { artist ->
            ArtistTable.insert {
                it[id] = artist
                it[name] = "Artist $artist"
            }
        }

        song(oldest, "/music/a.flac", 1000L)
        song(second, "/music/a.flac", 2000L)
        song(artistless, "/music/a.flac", 3000L)
        song(orphanKept, "/music/b.flac", 1000L)
        song(orphanDuplicate, "/music/b.flac", 2000L)
        song(tieDuplicate, "/music/c.flac", 1000L)
        song(tieKept, "/music/c.flac", 1000L)
        song(single, "/music/d.flac", 1000L)

        listOf(oldest to artistX, second to artistY, orphanDuplicate to artistY, single to artistY).forEach { (song, artist) ->
            SongArtistTable.insert {
                it[songId] = song
                it[artistId] = artist
            }
        }

        listOf(
            Like(userA, oldest, false, 500L, 10L, 20L),
            Like(userA, second, true, 300L, 5L, 40L),
            Like(userA, artistless, false, null, 1L, 1L),
            Like(userB, artistless, true, null, 7L, 8L),
            Like(userA, orphanDuplicate, false, 900L, 3L, 4L),
        ).forEach { like ->
            UserSongTable.insert {
                it[userId] = like.user
                it[songId] = like.song
                it[isFavourite] = like.favourite
                it[superLikedAt] = like.superLikedAt
                it[createdAt] = like.createdAt
                it[updatedAt] = like.updatedAt
            }
        }

        ListenTable.insert {
            it[id] = listenA
            it[userId] = userA
            it[songId] = second
            it[playedSongId] = artistless
            it[listenedAt] = 100L
        }
        ListenTable.insert {
            it[id] = listenB
            it[userId] = userB
            it[songId] = oldest
            it[listenedAt] = 200L
        }

        listOf(playlistA, playlistB).forEach { playlist ->
            PlaylistTable.insert {
                it[id] = playlist
                it[name] = "Playlist $playlist"
            }
        }
        listOf(
            Triple(playlistA, oldest, 0),
            Triple(playlistA, second, 1),
            Triple(playlistB, artistless, 5),
            Triple(playlistB, orphanDuplicate, 6),
        ).forEach { (playlist, song, index) ->
            PlaylistSongTable.insert {
                it[playlistId] = playlist
                it[songId] = song
                it[position] = index
            }
        }

        UserPlaylistTable.insert {
            it[id] = userPlaylist
            it[name] = "Mine"
            it[description] = ""
            it[creator] = userA
        }
        listOf(second to 1L, artistless to 2L).forEach { (song, added) ->
            UserPlaylistSongTable.insert {
                it[playlistId] = userPlaylist
                it[songId] = song
                it[addedAt] = added
            }
        }

        TimecodeTagTable.insert {
            it[userId] = userB
            it[songId] = second
            it[type] = TimecodeTagType.NOTE
            it[timestampMs] = 1000L
        }

        listOf(oldest to "kept", second to "second", orphanDuplicate to "orphan duplicate").forEach { (song, model) ->
            SongEmbeddingTable.insert {
                it[songId] = song
                it[vector] = byteArrayOf(1)
                it[dim] = 1
                it[modelVersion] = model
                it[updatedAt] = 1L
            }
        }
        listOf(second to "second", artistless to "artistless", orphanKept to "orphan kept", orphanDuplicate to "orphan duplicate")
            .forEach { (song, model) ->
                SongAudioFeatureTable.insert {
                    it[songId] = song
                    it[modelVersion] = model
                    it[updatedAt] = 1L
                }
            }
    }
}
