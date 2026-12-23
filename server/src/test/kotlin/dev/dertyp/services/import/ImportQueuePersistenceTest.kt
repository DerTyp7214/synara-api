package dev.dertyp.services.import

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import dev.dertyp.DbDialect
import dev.dertyp.TestDatabase
import dev.dertyp.core.getUser
import dev.dertyp.data.InsertablePlaylist
import dev.dertyp.data.User
import dev.dertyp.data.UserInfo
import dev.dertyp.db.*
import dev.dertyp.plugins.IImporter
import dev.dertyp.plugins.JobInfo
import dev.dertyp.plugins.JobStatus
import dev.dertyp.plugins.PluginManager
import dev.dertyp.services.*
import dev.dertyp.services.jobs.JobService
import dev.dertyp.services.metadata.CachedMusicBrainzService
import dev.dertyp.services.metadata.IMetadataService
import dev.dertyp.services.sync.SyncService
import dev.dertyp.testing.entityEventsModule
import dev.dertyp.testing.noLyricsCandidates
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationEnvironment
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.koin.test.KoinTest
import java.util.Date
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class ImportQueuePersistenceTest : KoinTest {
    private class Server(val imports: ImportService, val jobs: JobService) {
        fun pendingUrls(): List<List<String>> = imports.importJobs()
            .filter { it.info.status == JobStatus.PENDING }
            .map { (it.entry as UrlImportQueueEntry).urls }

        fun jobInfos(): List<JobInfo> = imports.importJobs().map { it.info }
    }

    private lateinit var database: Database
    private lateinit var songService: SongService
    private lateinit var userPlaylistService: UserPlaylistService
    private val importerProxy = mockk<ImporterProxy>(relaxed = true)
    private val pluginManager = mockk<PluginManager>(relaxed = true)
    private val imported = mutableListOf<List<String>>()
    private val user = User(UUID.randomUUID(), "importer")
    private lateinit var albumId: UUID
    private var sqlitePool: HikariDataSource? = null

    private fun setup(dialect: DbDialect) {
        val migrated = TestDatabase.connectMigrated(dialect, "import_queue")
        database = when (dialect) {
            DbDialect.POSTGRES -> migrated
            DbDialect.SQLITE -> {
                val pool = HikariDataSource(HikariConfig().apply {
                    jdbcUrl = migrated.url
                    maximumPoolSize = 1
                })
                sqlitePool = pool
                Database.connect(pool)
            }
        }
        startKoin {
            modules(module {
                includes(entityEventsModule())
                single { mockk<ApplicationEnvironment>(relaxed = true) }
                single { mockk<CachedMusicBrainzService>(relaxed = true) }
                single { mockk<ImageService>(relaxed = true) }
                single { mockk<RedisSearchService>(relaxed = true) }
                single { noLyricsCandidates() }
                single { SongService() }
                single { UserPlaylistService() }
            })
        }
        songService = getKoin().get()
        userPlaylistService = getKoin().get()
        transaction(database) {
            UserTable.insert {
                it[id] = user.id
                it[username] = user.username
                it[passwordHash] = "hash"
            }
            albumId = AlbumTable.insertAndGetId { it[name] = "Album" }.value
        }
        onImport { ProcessExecutionResult(0, "ok", "") }
    }

    @AfterEach
    fun tearDown() {
        unmockkAll()
        stopKoin()
        sqlitePool?.close()
        TestDatabase.cleanUp()
    }

    private fun onImport(block: suspend (List<String>) -> ProcessExecutionResult) {
        coEvery { importerProxy.importContent(any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            val urls = firstArg<List<String>>().toList()
            synchronized(imported) { imported += urls }
            block(urls)
        }
    }

    private fun server(): Server {
        val jobs = JobService()
        val imports = ImportService(
            importerProxy, songService, FavSyncService(), mockk(), pluginManager, jobs, ImportQueueStore(),
            userPlaylistService
        )
        return Server(imports, jobs)
    }

    private fun track(id: Int) = "https://tidal.com/track/$id"

    private fun entry(vararg ids: Int) =
        UrlImportQueueEntry(urls = ids.map { track(it) }.toMutableList(), byUser = user.id, type = Type.SONG)

    private fun song(id: Int): UUID = transaction(database) {
        SongTable.insertAndGetId {
            it[title] = "Song $id"
            it[SongTable.albumId] = this@ImportQueuePersistenceTest.albumId
            it[originalUrl] = track(id)
            it[filePath] = "/library/$id.flac"
        }.value
    }

    private fun storedAttempts(): List<Int> = transaction(database) {
        ImportQueueTable.select(ImportQueueTable.attempts)
            .orderBy(ImportQueueTable.position, SortOrder.ASC)
            .map { it[ImportQueueTable.attempts] }
    }

    private fun playlistSongs(playlistId: UUID): List<Pair<Long, UUID>> = transaction(database) {
        UserPlaylistSongTable.selectAll()
            .where { UserPlaylistSongTable.playlistId eq playlistId }
            .orderBy(UserPlaylistSongTable.addedAt, SortOrder.ASC)
            .map { it[UserPlaylistSongTable.addedAt] to it[UserPlaylistSongTable.songId].value }
    }

    private fun likedAt(songId: UUID): Long? = transaction(database) {
        UserSongTable.select(UserSongTable.updatedAt)
            .where { UserSongTable.songId eq songId }
            .andWhere { UserSongTable.isFavourite eq true }
            .singleOrNull()?.get(UserSongTable.updatedAt)
    }

    private suspend fun eventually(condition: () -> Boolean) =
        withTimeout(10.seconds) { while (!condition()) delay(5.milliseconds) }

    private suspend fun Server.finishAll() =
        eventually { jobInfos().none { it.status == JobStatus.PENDING || it.status == JobStatus.RUNNING } }

    private suspend fun playlist() =
        userPlaylistService.getOrAddPlaylist(user.id, null, InsertablePlaylist("Mix"))

    private fun slots(vararg slots: Pair<Int, Long>) =
        slots.map { (id, addedAt) -> ImportCompletion.AddToPlaylist.Slot(track(id), addedAt) }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `the queue is restored in order after a restart`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val before = server()
        before.imports.addToQueue(entry(1))
        before.imports.addToQueue(entry(2, 3), entry(4))
        val ids = before.jobInfos().map { it.id }

        val after = server()
        after.imports.addToQueue(entry(5))
        after.imports.startService()
        after.finishAll()

        assertEquals(listOf(listOf(1), listOf(2, 3), listOf(4), listOf(5)).map { it.map(::track) }, imported.toList())
        assertEquals(ids, after.jobInfos().map { it.id }.take(3))
        assertEquals(4, after.jobInfos().size)
        eventually { storedAttempts().isEmpty() }
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `an entry keeps its position over several restarts`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        server().imports.addToQueue(entry(1), entry(2))
        val second = server()
        second.imports.addToQueue(entry(3))

        val third = server()
        val gate = CompletableDeferred<Unit>()
        onImport { gate.await(); ProcessExecutionResult(0, "ok", "") }
        third.imports.startService()
        eventually { imported.isNotEmpty() }

        assertEquals(listOf(listOf(track(2)), listOf(track(3))), third.pendingUrls())
        gate.complete(Unit)
        third.finishAll()
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `an interrupted entry is kept on stop, runs again and is dropped after three attempts`(
        dialect: DbDialect
    ): Unit = runBlocking {
        setup(dialect)
        onImport { awaitCancellation() }
        server().imports.addToQueue(entry(1))

        repeat(3) { attempt ->
            val server = server()
            server.imports.startService()
            eventually { imported.size == attempt + 1 }
            server.imports.stopService()
            assertTrue(server.jobs.cancel(server.jobInfos().single().id))
            server.finishAll()
            server.imports.stopService()
            assertEquals(listOf(attempt + 1), storedAttempts())
        }

        val last = server()
        last.imports.startService()
        assertEquals(emptyList<JobInfo>(), last.jobInfos())
        assertEquals(emptyList<Int>(), storedAttempts())
        assertEquals(3, imported.size)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `an entry that fails because the server stops is kept`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val gate = CompletableDeferred<Unit>()
        onImport { gate.await(); ProcessExecutionResult(1, "", "killed") }
        val server = server()
        server.imports.startService()
        server.imports.addToQueue(entry(1), entry(2))
        eventually { imported.isNotEmpty() }
        server.imports.stopService()
        gate.complete(Unit)
        eventually { server.jobInfos().any { it.status == JobStatus.FAILED } }
        server.imports.stopService()

        assertEquals(listOf(1, 0), storedAttempts())
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `an entry is removed on success, failure and cancel`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        onImport { urls ->
            when (urls.single()) {
                track(1) -> ProcessExecutionResult(0, "ok", "")
                track(2) -> ProcessExecutionResult(1, "", "broken")
                track(3) -> throw IllegalStateException("broken")
                else -> awaitCancellation()
            }
        }
        val server = server()
        server.imports.addToQueue(entry(6))
        assertTrue(server.jobs.cancel(server.jobInfos().single().id, UserInfo(user.id, user.username, null, false, emptyList())))
        eventually { storedAttempts().isEmpty() }

        server.imports.startService()
        server.imports.addToQueue(entry(1), entry(2), entry(3), entry(4), entry(5))
        eventually { imported.size == 4 }
        eventually { storedAttempts().size == 2 }

        server.jobs.cancel(server.jobInfos().single { it.status == JobStatus.PENDING }.id)
        eventually { storedAttempts().size == 1 }
        server.jobs.cancel(server.jobInfos().single { it.status == JobStatus.RUNNING }.id)
        eventually { storedAttempts().isEmpty() }
        server.finishAll()

        server.imports.addToQueue(entry(4))
        assertEquals(1, storedAttempts().size)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `album tracks, retries and the completion survive the round trip`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val tracks = listOf(
            IMetadataService.Track("1", "One", listOf("Artist"), duration = 3.seconds, images = emptyList()),
            IMetadataService.Track("2", "Two", listOf("Artist"), duration = 4.seconds, images = emptyList()),
        )
        val album = IMetadataService.Album(id = "a", title = "Album", tracks = tracks.asFlow(), barcode = "123")
        val completion = ImportCompletion.AddToPlaylist(UUID.randomUUID(), slots(1 to 10L, 1 to 11L))
        val store = ImportQueueStore()
        store.insert(UUID.randomUUID(), entry(1, 2).copy(maxRetries = 17, metadata = album), completion)
        store.insert(UUID.randomUUID(), FavouriteImportQueueEntry(ImportFavType.tracks, maxRetries = 9), null)

        val (restored, favourite) = ImportQueueStore().load()

        val restoredEntry = restored.entry as UrlImportQueueEntry
        val restoredAlbum = restoredEntry.metadata as IMetadataService.Album
        assertEquals(17, restoredEntry.maxRetries)
        assertEquals(listOf(track(1), track(2)), restoredEntry.urls)
        assertEquals(user.id, restoredEntry.byUser)
        assertEquals("123", restoredAlbum.barcode)
        assertEquals(tracks, restoredAlbum.tracks.toList())
        assertEquals(completion, restored.completion)
        assertEquals(9, favourite.entry.maxRetries)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `an unreadable entry does not block the rest`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        server().imports.addToQueue(entry(1), entry(2))
        transaction(database) {
            ImportQueueTable.update({ ImportQueueTable.position eq 1L }) { it[ImportQueueTable.entry] = "{broken" }
        }

        val server = server()
        server.imports.startService()
        server.finishAll()

        assertEquals(listOf(listOf(track(2))), imported.toList())
        eventually { storedAttempts().isEmpty() }
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `songs already in the library are not imported again but still fill their slots`(
        dialect: DbDialect
    ): Unit = runBlocking {
        setup(dialect)
        val playlistId = playlist()
        val before = server()
        before.imports.addToQueue(entry(1), ImportCompletion.AddToPlaylist(playlistId, slots(1 to 10L, 1 to 20L)))
        before.imports.addToQueue(entry(2))
        before.imports.addToQueue(entry(3, 4))
        val first = song(1)
        song(2)
        song(3)

        val server = server()
        server.imports.startService()
        server.finishAll()

        assertEquals(listOf(listOf(track(4))), imported.toList())
        assertEquals(listOf(10L to first, 20L to first), playlistSongs(playlistId))
        eventually { storedAttempts().isEmpty() }
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a url queued by another entry still fills its slot`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val songs = mutableMapOf<String, UUID>()
        onImport { urls ->
            urls.forEach { songs[it] = song(it.substringAfterLast("/").toInt()) }
            ProcessExecutionResult(0, "ok", "")
        }
        val playlistId = playlist()
        val server = server()
        server.imports.addToQueue(entry(1, 2))
        server.imports.addToQueue(entry(1, 2), ImportCompletion.AddToPlaylist(playlistId, slots(2 to 10L, 1 to 20L)))
        server.imports.addToQueue(entry(1, 2))
        assertEquals(listOf(listOf(track(1), track(2)), emptyList()), server.pendingUrls())

        server.imports.startService()
        server.finishAll()

        assertEquals(1, imported.size)
        assertEquals(listOf(10L to songs[track(2)], 20L to songs[track(1)]), playlistSongs(playlistId))
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a partly failed entry adds the finished songs once, a retry adds the rest`(
        dialect: DbDialect
    ): Unit = runBlocking {
        setup(dialect)
        val songs = mutableMapOf<Int, UUID>()
        onImport {
            if (songs.isEmpty()) {
                songs[2] = song(2)
                ProcessExecutionResult(1, "", "one track failed")
            } else {
                songs[1] = song(1)
                ProcessExecutionResult(0, "ok", "")
            }
        }
        val playlistId = playlist()
        val server = server()
        server.imports.startService()
        server.imports.addToQueue(entry(1, 2), ImportCompletion.AddToPlaylist(playlistId, slots(1 to 10L, 2 to 20L)))
        server.finishAll()
        assertEquals(JobStatus.FAILED, server.jobInfos().single().status)
        assertEquals(listOf(20L to songs[2]), playlistSongs(playlistId))

        server.imports.retryErrors()
        server.finishAll()
        assertEquals(listOf(10L to songs[1], 20L to songs[2]), playlistSongs(playlistId))
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `an importer that throws still adds the finished songs`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val songs = mutableListOf<UUID>()
        onImport {
            songs += song(1)
            throw IllegalStateException("connection lost")
        }
        val playlistId = playlist()
        val server = server()
        server.imports.startService()
        server.imports.addToQueue(entry(1, 2), ImportCompletion.AddToPlaylist(playlistId, slots(1 to 10L, 2 to 20L)))
        server.finishAll()

        assertEquals(JobStatus.FAILED, server.jobInfos().single().status)
        assertEquals(listOf(10L to songs.single()), playlistSongs(playlistId))
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a deleted playlist is ignored`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val playlistId = playlist()
        song(1)
        val server = server()
        server.imports.addToQueue(entry(1), ImportCompletion.AddToPlaylist(playlistId, slots(1 to 10L)))
        assertTrue(userPlaylistService.delete(playlistId))

        server.imports.startService()
        server.finishAll()

        assertEquals(JobStatus.SUCCEEDED, server.jobInfos().single().status)
        assertEquals(emptyList<Pair<Long, UUID>>(), playlistSongs(playlistId))
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `liked songs keep their date and an earlier like is left alone`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val new = song(1)
        val known = song(2)
        songService.setLiked(known, user.id, true, Date(5_000).toInstant())
        val completion = ImportCompletion.LikeSongs(
            user.id,
            listOf(1 to 1_000L, 2 to 2_000L, 3 to 3_000L).map { (id, likedAt) ->
                ImportCompletion.LikeSongs.LikedUrl(track(id), likedAt)
            }
        )
        val server = server()
        server.imports.addToQueue(entry(1, 2, 3), completion)
        server.imports.startService()
        server.finishAll()

        assertEquals(1_000L, likedAt(new))
        assertEquals(5_000L, likedAt(known))
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `favourites sync likes existing songs and queues the missing ones with their date`(
        dialect: DbDialect
    ): Unit = runBlocking {
        setup(dialect)
        val existing = song(1)
        val importer = mockk<IImporter>(relaxed = true) {
            every { id } returns "tidal"
            every { enabled } returns true
        }
        every { pluginManager.getAllImporters() } returns listOf(importer)
        every { importerProxy.getImporter(any()) } returns importer
        val call = mockk<ApplicationCall>(relaxed = true)
        mockkStatic("dev.dertyp.core.CallKt")
        coEvery { call.getUser() } returns user
        val liked = (1..46).map { ISyncService.LikedSong("$it", "Song $it", Date(it * 1_000L), false) }
        val sync = mockk<SyncService> {
            coEvery { getAccessToken() } returns mockk()
            coEvery { getLikedSongs(any(), any()) } returns liked.asFlow()
        }
        mockkObject(SyncService.Companion)
        every { SyncService.getInstance(any<User>(), any(), any()) } returns sync
        val downloaded = mutableMapOf<Int, UUID>()
        onImport { urls ->
            urls.map { it.substringAfterLast("/").toInt() }.forEach { downloaded[it] = song(it) }
            ProcessExecutionResult(0, "ok", "")
        }

        val server = server()
        server.imports.startService()
        server.imports.syncFavourites(call, ignoreService = true).join()
        server.finishAll()

        assertEquals(listOf(20, 20, 5), imported.map { it.size })
        assertNotNull(likedAt(existing))
        assertEquals((2..46).associateWith { it * 1_000L }, downloaded.mapValues { (_, id) -> likedAt(id) })
        assertNotNull(FavSyncService().getLatestFavSync(user, ISyncService.SyncServiceType.tidal))
        coVerify(exactly = 0) { importer.importIds(any(), any(), any(), any()) }
    }
}
