package dev.dertyp.services.import.playlist

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import dev.dertyp.DbDialect
import dev.dertyp.TestDatabase
import dev.dertyp.core.ClientInfo
import dev.dertyp.data.ApiVersion
import dev.dertyp.data.InsertablePlaylist
import dev.dertyp.data.User
import dev.dertyp.data.UserCapability
import dev.dertyp.data.UserInfo
import dev.dertyp.db.*
import dev.dertyp.plugins.JobStatus
import dev.dertyp.plugins.PluginManager
import dev.dertyp.services.*
import dev.dertyp.services.import.*
import dev.dertyp.services.import.playlist.PlaylistImportException.Reason
import dev.dertyp.services.jobs.JobService
import dev.dertyp.services.metadata.CachedMusicBrainzService
import dev.dertyp.services.ui.*
import dev.dertyp.services.youtube.YoutubeMusicPlaylist
import dev.dertyp.services.youtube.YoutubeMusicPlaylistResult
import dev.dertyp.services.youtube.YoutubeMusicPlaylistService
import dev.dertyp.services.youtube.YoutubeMusicTrack
import dev.dertyp.services.youtube.YoutubeMusicVideoType
import dev.dertyp.testing.entityEventsModule
import dev.dertyp.testing.noLyricsCandidates
import dev.dertyp.ui.*
import io.ktor.server.application.ApplicationEnvironment
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.unmockkAll
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.fail
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.koin.test.KoinTest
import java.util.UUID
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class PlaylistImportServiceTest : KoinTest {
    private class Server(val drafts: PlaylistImportService, val imports: ImportService, val jobs: JobService)

    private lateinit var database: Database
    private lateinit var songService: SongService
    private lateinit var userPlaylistService: UserPlaylistService
    private lateinit var albumId: UUID
    private var sqlitePool: HikariDataSource? = null
    private val importerProxy = mockk<ImporterProxy>(relaxed = true)
    private val pluginManager = mockk<PluginManager>(relaxed = true)
    private val reader = spyk(YoutubeMusicPlaylistService())
    private val matcher = mockk<PlaylistTrackMatcher>()
    private val matches = mutableMapOf<String, PlaylistTrackMatch>()
    private val user = User(UUID.randomUUID(), "importer", capabilities = listOf(UserCapability.IMPORT))
    private val stranger = User(UUID.randomUUID(), "stranger", capabilities = listOf(UserCapability.IMPORT))
    private val link = "https://music.youtube.com/watch?v=abc&list=PLmix"

    private fun setup(dialect: DbDialect) {
        val migrated = TestDatabase.connectMigrated(dialect, "playlist_import")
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
            listOf(user, stranger).forEach { account ->
                UserTable.insert {
                    it[id] = account.id
                    it[username] = account.username
                    it[passwordHash] = "hash"
                }
            }
            albumId = AlbumTable.insertAndGetId { it[name] = "Album" }.value
        }
        every { matcher.importSources() } returns listOf(PlaylistMatchSource.TIDAL)
        every { matcher.videoCandidate(any()) } returns null
        coEvery { matcher.match(any(), any(), any()) } coAnswers { matches[firstArg<YoutubeMusicTrack>().videoId] ?: none }
        onImport { urls ->
            urls.forEach(::song)
            ProcessExecutionResult(0, "ok", "")
        }
    }

    @AfterEach
    fun tearDown() {
        unmockkAll()
        stopKoin()
        sqlitePool?.close()
        TestDatabase.cleanUp()
    }

    private val none = PlaylistTrackMatch(PlaylistMatchRating.NONE)

    private fun onImport(block: suspend (List<String>) -> ProcessExecutionResult) {
        coEvery { importerProxy.importContent(any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            block(firstArg<List<String>>().toList())
        }
    }

    private fun server(queueStore: ImportQueueStore = ImportQueueStore()): Server {
        val jobs = JobService()
        val imports = ImportService(
            importerProxy, songService, FavSyncService(), mockk(), pluginManager, jobs, queueStore, userPlaylistService
        )
        val drafts = PlaylistImportService(
            PlaylistImportStore(), reader, matcher, songService, userPlaylistService, imports, jobs
        )
        return Server(drafts, imports, jobs)
    }

    private fun track(id: String) =
        YoutubeMusicTrack(id, "Song $id", listOf("Artist"), 200_000, videoType = YoutubeMusicVideoType.MUSIC_VIDEO)

    private fun url(id: String) = "https://tidal.com/track/$id"

    private fun external(id: String, rating: PlaylistMatchRating = PlaylistMatchRating.CLEAR) = PlaylistMatchCandidate(
        source = PlaylistMatchSource.TIDAL,
        sourceId = id,
        title = "Song $id",
        artists = listOf("Artist"),
        url = url(id),
        importerId = "tidal",
        rating = rating,
    )

    private fun library(songId: UUID) = PlaylistMatchCandidate(
        source = PlaylistMatchSource.LIBRARY,
        sourceId = songId.toString(),
        title = "Owned",
        artists = listOf("Artist"),
        songId = songId,
        rating = PlaylistMatchRating.CLEAR,
    )

    private fun found(vararg ids: String) = found(ids.map(::track))

    private fun found(tracks: List<YoutubeMusicTrack>) {
        coEvery { reader.fetch("PLmix", any()) } returns
            YoutubeMusicPlaylistResult.Found(YoutubeMusicPlaylist("PLmix", "Mix", "About", null, tracks))
    }

    private fun matchClear(vararg ids: String) =
        ids.forEach { matches[it] = PlaylistTrackMatch(PlaylistMatchRating.CLEAR, listOf(external(it))) }

    private fun matchUncertain(vararg ids: String) = ids.forEach {
        matches[it] =
            PlaylistTrackMatch(PlaylistMatchRating.UNCERTAIN, listOf(external(it, PlaylistMatchRating.UNCERTAIN)))
    }

    private fun song(url: String): UUID = transaction(database) {
        SongTable.insertAndGetId {
            it[title] = url
            it[SongTable.albumId] = this@PlaylistImportServiceTest.albumId
            it[originalUrl] = url
            it[filePath] = "/library/${UUID.randomUUID()}.flac"
        }.value
    }

    private fun songTitles(playlistId: UUID): List<String> = transaction(database) {
        UserPlaylistSongTable.innerJoin(SongTable)
            .select(SongTable.title, UserPlaylistSongTable.addedAt)
            .where { UserPlaylistSongTable.playlistId eq playlistId }
            .orderBy(UserPlaylistSongTable.addedAt, SortOrder.ASC)
            .map { it[SongTable.title] }
    }

    private fun playlists(): Int = transaction(database) { UserPlaylistTable.selectAll().count().toInt() }

    private suspend fun eventually(condition: suspend () -> Boolean) =
        withTimeout(10.seconds) { while (!condition()) delay(5.milliseconds) }

    private suspend fun Server.draft(id: UUID): PlaylistImport = checkNotNull(drafts.find(user.id, id))

    private suspend fun Server.await(id: UUID, status: PlaylistImportStatus): PlaylistImport {
        eventually { draft(id).status == status }
        return draft(id)
    }

    private suspend fun Server.reviewed(): PlaylistImport =
        await(drafts.create(user.id, link), PlaylistImportStatus.REVIEW)

    private suspend fun Server.finishImports() = eventually {
        imports.importJobs().none { it.info.status == JobStatus.PENDING || it.info.status == JobStatus.RUNNING }
    }

    private suspend fun assertRefused(reason: Reason, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: PlaylistImportException) {
            assertEquals(reason, e.reason)
            return
        }
        fail("Expected the call to be refused with $reason")
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a playlist is read and matched and keeps everything matching needs again`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        found("a", "b", "c")
        matchClear("a")
        matchUncertain("b")
        matches["c"] = none.copy(failedSources = listOf(PlaylistMatchSource.TIDAL))

        val draft = server().reviewed()

        assertEquals("https://music.youtube.com/playlist?list=PLmix", draft.sourceUrl)
        assertEquals("Mix", draft.name)
        assertEquals(listOf("a", "b", "c").map(::track), draft.tracks.map { it.source })
        assertEquals(
            listOf(PlaylistImportTrackState.CLEAR, PlaylistImportTrackState.UNCERTAIN, PlaylistImportTrackState.NONE),
            draft.tracks.map { it.state },
        )
        assertEquals(external("a"), draft.tracks[0].chosen)
        assertNull(draft.tracks[1].chosen)
        assertEquals(matches.getValue("b").candidates, draft.tracks[1].candidates)
        assertEquals(listOf(PlaylistMatchSource.TIDAL), draft.tracks[2].failedSources)
        assertTrue(!draft.libraryOnly)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `the order stays right when the first songs arrive last`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val ids = (1..45).map { it.toString() }
        found(ids.map(::track))
        matchClear(*ids.toTypedArray())
        val owned = song("owned")
        matches["7"] = PlaylistTrackMatch(PlaylistMatchRating.CLEAR, listOf(library(owned)))
        val server = server()
        val draft = server.reviewed()
        val finished = mutableListOf<List<String>>()
        val refusals = mutableMapOf<List<String>, Int>()
        onImport { urls ->
            val refusal = refusals.merge(urls, 1, Int::plus) ?: 0
            val round = when (urls.first()) {
                url("1") -> 3
                url("22") -> 2
                else -> 1
            }
            if (refusal < round) ProcessExecutionResult(1, "", "not yet") else {
                finished += urls
                urls.forEach(::song)
                ProcessExecutionResult(0, "ok", "")
            }
        }

        val playlistId = server.drafts.submit(user.id, draft.id, "  My mix ")
        assertEquals(listOf("owned"), songTitles(playlistId))
        server.imports.startService()
        server.finishImports()
        repeat(2) {
            server.imports.retryErrors()
            server.finishImports()
        }

        assertEquals(listOf(url("42"), url("22"), url("1")), finished.map { it.first() })
        assertEquals(listOf(4, 20, 20), finished.map { it.size })
        assertEquals(ids.map { if (it == "7") "owned" else url(it) }, songTitles(playlistId))
        val playlist = checkNotNull(userPlaylistService.byId(playlistId))
        assertEquals("My mix", playlist.name)
        assertEquals("About", playlist.description)
        assertEquals(draft.sourceUrl, playlist.origin)
        assertEquals(user.id, playlist.creator)
        val imported = server.draft(draft.id)
        assertEquals(PlaylistImportStatus.IMPORTED, imported.status)
        assertEquals(playlistId, imported.playlistId)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a song that appears twice fills both places`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        found("a", "own", "b", "a", "own")
        matchClear("a", "b")
        matches["own"] = PlaylistTrackMatch(PlaylistMatchRating.CLEAR, listOf(library(song("owned"))))
        val server = server()
        val playlistId = server.drafts.submit(user.id, server.reviewed().id, "Mix")

        assertEquals(listOf(listOf(url("a"), url("b"))), server.imports.importJobs().map { (it.entry as UrlImportQueueEntry).urls })
        server.imports.startService()
        server.finishImports()

        assertEquals(listOf(url("a"), "owned", url("b"), url("a"), "owned"), songTitles(playlistId))
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `songs are queued per importer and songs that arrived since matching are added at once`(
        dialect: DbDialect
    ): Unit = runBlocking {
        setup(dialect)
        found("a", "b", "c")
        matchClear("a", "b")
        val apple = external("c").copy(
            source = PlaylistMatchSource.APPLE_MUSIC, url = "https://music.apple.com/song/3", importerId = "gamdl"
        )
        matches["c"] = PlaylistTrackMatch(PlaylistMatchRating.CLEAR, listOf(apple))
        val server = server()
        val draft = server.reviewed()
        song(url("b"))

        val playlistId = server.drafts.submit(user.id, draft.id, "Mix")

        assertEquals(listOf(url("b")), songTitles(playlistId))
        val entries = server.imports.importJobs().map { it.entry as UrlImportQueueEntry }
        assertEquals(listOf("tidal" to listOf(url("a")), "gamdl" to listOf(apple.url)), entries.map { it.importer?.id to it.urls })
        val progress = server.drafts.progress(server.draft(draft.id))
        assertEquals(listOf("b"), progress.arrived.map { it.source.videoId })
        assertEquals(listOf("a", "c"), progress.waiting.map { it.source.videoId })
        assertTrue(progress.failed.isEmpty())
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `unconfirmed, unmatched and skipped songs are not imported`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        found("a", "b", "c", "d", "e")
        matchClear("a", "d")
        matchUncertain("b", "e")
        val server = server()
        val draft = server.reviewed()
        server.drafts.skip(user.id, draft.tracks[3].id)
        server.drafts.confirm(user.id, draft.tracks[4].id)

        val playlistId = server.drafts.submit(user.id, draft.id, "Mix")
        server.imports.startService()
        server.finishImports()

        assertEquals(listOf(url("a"), url("e")), songTitles(playlistId))
        assertEquals(listOf("a", "e"), server.draft(draft.id).included.map { it.source.videoId })
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `an import that did not deliver a song is reported as failed`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        found("a", "b")
        matchClear("a", "b")
        val server = server()
        val draft = server.reviewed()
        onImport { urls ->
            song(urls.first())
            ProcessExecutionResult(1, "", "one song is missing")
        }
        server.drafts.submit(user.id, draft.id, "Mix")
        server.imports.startService()
        server.finishImports()

        val progress = server.drafts.progress(server.draft(draft.id))
        assertEquals(listOf("a"), progress.arrived.map { it.source.videoId })
        assertEquals(listOf("b"), progress.failed.map { it.source.videoId })
        assertTrue(progress.waiting.isEmpty())
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `only one of several submits creates a playlist`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        found("a")
        matchClear("a")
        val server = server()
        val other = server()
        val draft = server.reviewed()

        val results = listOf(server, other, server, other).map { target ->
            async(start = CoroutineStart.DEFAULT) {
                try {
                    target.drafts.submit(user.id, draft.id, "Mix")
                    null
                } catch (e: PlaylistImportException) {
                    e.reason
                }
            }
        }.awaitAll()

        assertEquals(1, results.count { it == null })
        assertEquals(3, results.count { it == Reason.NOT_EDITABLE })
        assertEquals(1, playlists())
        assertRefused(Reason.NOT_EDITABLE) { server.drafts.submit(user.id, draft.id, "Mix") }
        assertRefused(Reason.NOT_EDITABLE) { server.drafts.skip(user.id, draft.tracks[0].id) }
        assertRefused(Reason.NOT_EDITABLE) { server.drafts.retry(user.id, draft.id) }
        assertEquals(1, playlists())
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a submit that fails halfway can be repeated`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val ids = (1..25).map { it.toString() }
        found(ids.map(::track))
        matchClear(*ids.toTypedArray())
        val realStore = ImportQueueStore()
        var inserts = 0
        val server = server(mockk<ImportQueueStore>(relaxed = true) {
            coEvery { insert(any(), any(), any()) } coAnswers {
                if (++inserts == 2) error("queue is not writable")
                realStore.insert(firstArg(), secondArg(), thirdArg())
            }
            coEvery { load() } returns emptyList()
        })
        val draft = server.reviewed()

        assertRefused(Reason.SUBMIT_FAILED) { server.drafts.submit(user.id, draft.id, "Mix") }

        assertEquals(PlaylistImportStatus.REVIEW, server.draft(draft.id).status)
        assertNull(server.draft(draft.id).playlistId)
        assertEquals(0, playlists())

        val playlistId = server.drafts.submit(user.id, draft.id, "Mix")
        server.imports.startService()
        server.finishImports()
        assertEquals(ids.map(::url), songTitles(playlistId))
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a submit the server did not finish is taken back on startup`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        found("a")
        matchClear("a")
        val draft = server().reviewed()
        val orphan = userPlaylistService.getOrAddPlaylist(user.id, null, InsertablePlaylist("Mix"))
        transaction(database) {
            PlaylistImportTable.update({ PlaylistImportTable.id eq draft.id }) {
                it[status] = PlaylistImportStatus.SUBMITTING
                it[playlist] = orphan
            }
        }

        val restarted = server()
        assertRefused(Reason.NOT_EDITABLE) { restarted.drafts.discard(user.id, draft.id) }
        restarted.drafts.startService()

        assertEquals(PlaylistImportStatus.REVIEW, restarted.draft(draft.id).status)
        assertEquals(0, playlists())
        assertNotNull(restarted.drafts.submit(user.id, draft.id, "Mix"))
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a library song that was deleted after matching is left out`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        found("gone", "a")
        matchClear("a")
        val deleted = song("deleted")
        matches["gone"] = PlaylistTrackMatch(PlaylistMatchRating.CLEAR, listOf(library(deleted)))
        val server = server()
        val draft = server.reviewed()
        transaction(database) { SongTable.deleteWhere { id eq deleted } }

        val playlistId = server.drafts.submit(user.id, draft.id, "Mix")
        server.imports.startService()
        server.finishImports()

        assertEquals(listOf(url("a")), songTitles(playlistId))
        assertEquals(PlaylistImportTrackState.NONE, server.draft(draft.id).tracks[0].state)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a submit without a name or without songs is refused`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        found("a", "b")
        matchUncertain("a")
        val server = server()
        val draft = server.reviewed()

        assertRefused(Reason.NOTHING_TO_IMPORT) { server.drafts.submit(user.id, draft.id, "Mix") }
        assertRefused(Reason.NAME_MISSING) { server.drafts.submit(user.id, draft.id, "  ") }
        assertEquals(PlaylistImportStatus.REVIEW, server.draft(draft.id).status)
        assertEquals(0, playlists())
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a draft continues after a restart`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        found("a", "b", "c")
        matchClear("a", "b", "c")
        val reached = CompletableDeferred<Unit>()
        coEvery { matcher.match(track("b"), any(), any()) } coAnswers {
            reached.complete(Unit)
            CompletableDeferred<PlaylistTrackMatch>().await()
        }
        val before = server()
        val id = before.drafts.create(user.id, link)
        withTimeout(10.seconds) { reached.await() }
        before.drafts.stopService()
        eventually { before.jobs.jobsOf(PlaylistImportService.JOB_KIND).all { it.info.status == JobStatus.CANCELLED } }

        val stopped = before.draft(id)
        assertEquals(PlaylistImportStatus.MATCHING, stopped.status)
        assertEquals(
            listOf(PlaylistImportTrackState.CLEAR, PlaylistImportTrackState.PENDING, PlaylistImportTrackState.PENDING),
            stopped.tracks.map { it.state },
        )

        coEvery { matcher.match(track("b"), any(), any()) } returns matches.getValue("b")
        val after = server()
        after.drafts.startService()
        val continued = after.await(id, PlaylistImportStatus.REVIEW)

        assertEquals(3, continued.included.size)
        coVerify(exactly = 1) { matcher.match(track("a"), any(), any()) }
        coVerify(exactly = 1) { reader.fetch("PLmix", any()) }
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `every way reading can fail ends in its own state and can be repeated`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val server = server()
        val outcomes = mapOf(
            YoutubeMusicPlaylistResult.NotFound to PlaylistImportFailure.NOT_FOUND,
            YoutubeMusicPlaylistResult.Unavailable("HTTP 500") to PlaylistImportFailure.UNAVAILABLE,
            YoutubeMusicPlaylistResult.Found(YoutubeMusicPlaylist("PLmix", "Mix", null, null, emptyList()))
                to PlaylistImportFailure.EMPTY,
        )
        for ((result, failure) in outcomes) {
            coEvery { reader.fetch("PLmix", any()) } returns result
            val id = server.drafts.create(user.id, link)
            assertEquals(failure, server.await(id, PlaylistImportStatus.FAILED).failure)
            assertEquals(failure, server.drafts.awaitRead(user.id, id, 5.seconds)?.failure)

            found("a")
            server.drafts.retry(user.id, id)
            val repeated = server.await(id, PlaylistImportStatus.REVIEW)
            assertNull(repeated.failure)
            assertEquals(1, repeated.tracks.size)
        }
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `an unexpected error and a cancelled job end in a failed draft that continues on retry`(
        dialect: DbDialect
    ): Unit = runBlocking {
        setup(dialect)
        found("a", "b")
        matchClear("a", "b")
        coEvery { matcher.match(track("b"), any(), any()) } throws IllegalStateException("broken")
        val server = server()
        val id = server.drafts.create(user.id, link)
        assertEquals(PlaylistImportFailure.ERROR, server.await(id, PlaylistImportStatus.FAILED).failure)

        val reached = CompletableDeferred<Unit>()
        coEvery { matcher.match(track("b"), any(), any()) } coAnswers {
            reached.complete(Unit)
            CompletableDeferred<PlaylistTrackMatch>().await()
        }
        server.drafts.retry(user.id, id)
        withTimeout(10.seconds) { reached.await() }
        val job = server.jobs.jobsOf(PlaylistImportService.JOB_KIND).single { it.info.status == JobStatus.RUNNING }
        server.jobs.cancel(job.id)
        assertEquals(PlaylistImportFailure.ERROR, server.await(id, PlaylistImportStatus.FAILED).failure)

        coEvery { matcher.match(track("b"), any(), any()) } returns matches.getValue("b")
        server.drafts.retry(user.id, id)
        assertEquals(2, server.await(id, PlaylistImportStatus.REVIEW).included.size)
        coVerify(exactly = 1) { matcher.match(track("a"), any(), any()) }
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `retry looks up only songs whose sources failed and keeps decisions`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        found("a", "b", "c", "d")
        matchClear("a")
        val silent = listOf(PlaylistMatchSource.TIDAL)
        matches["b"] = none.copy(failedSources = silent)
        matches["c"] = PlaylistTrackMatch(PlaylistMatchRating.UNCERTAIN, listOf(external("c")), silent)
        matches["d"] = none
        val server = server()
        val draft = server.reviewed()
        server.drafts.confirm(user.id, draft.tracks[2].id)
        assertEquals(listOf("b"), server.drafts.repeatable(server.draft(draft.id)).map { it.source.videoId })

        matchClear("b")
        server.drafts.retry(user.id, draft.id)
        val repeated = server.await(draft.id, PlaylistImportStatus.REVIEW)

        assertEquals(
            listOf(
                PlaylistImportTrackState.CLEAR,
                PlaylistImportTrackState.CLEAR,
                PlaylistImportTrackState.CONFIRMED,
                PlaylistImportTrackState.NONE,
            ),
            repeated.tracks.map { it.state },
        )
        coVerify(exactly = 2) { matcher.match(track("b"), any(), any()) }
        coVerify(exactly = 1) { matcher.match(track("d"), any(), any()) }
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a song whose lookup never returns is left unmatched and the rest goes on`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        found("a", "b", "c")
        matchClear("a", "c")
        coEvery { matcher.match(track("b"), any(), any()) } coAnswers { CompletableDeferred<PlaylistTrackMatch>().await() }
        val server = server()
        server.drafts.matchTimeout = 200.milliseconds

        val draft = server.reviewed()

        assertEquals(
            listOf(PlaylistImportTrackState.CLEAR, PlaylistImportTrackState.NONE, PlaylistImportTrackState.CLEAR),
            draft.tracks.map { it.state },
        )
        assertEquals(listOf(PlaylistMatchSource.TIDAL), draft.tracks[1].failedSources)
        assertEquals(listOf("b"), server.drafts.repeatable(draft).map { it.source.videoId })

        matchClear("b")
        coEvery { matcher.match(track("b"), any(), any()) } returns matches.getValue("b")
        server.drafts.retry(user.id, draft.id)
        assertEquals(3, server.await(draft.id, PlaylistImportStatus.REVIEW).included.size)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a draft matched without importers can be matched again after a sign-in`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        found("a")
        every { matcher.importSources() } returns emptyList()
        val server = server()
        val draft = server.reviewed()
        assertTrue(draft.libraryOnly)

        every { matcher.importSources() } returns listOf(PlaylistMatchSource.TIDAL)
        matchClear("a")
        server.drafts.retry(user.id, draft.id)

        eventually { server.draft(draft.id).included.size == 1 }
        assertTrue(!server.await(draft.id, PlaylistImportStatus.REVIEW).libraryOnly)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a picked song is looked up again and refused when it is unknown`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        found("a")
        matchUncertain("a")
        val server = server()
        val draft = server.reviewed()
        val trackId = draft.tracks.single().id
        coEvery { matcher.candidateById("tidal:9", track("a"), user.id) } returns external("9")
        coEvery { matcher.candidateById("tidal:404", any(), any()) } returns null
        coEvery { matcher.candidateById("tidal:500", any(), any()) } throws IllegalStateException("HTTP 500")

        assertRefused(Reason.CANDIDATE_NOT_FOUND) { server.drafts.choose(user.id, trackId, "tidal:404") }
        assertRefused(Reason.SOURCE_UNAVAILABLE) { server.drafts.choose(user.id, trackId, "tidal:500") }
        assertEquals(PlaylistImportTrackState.UNCERTAIN, server.draft(draft.id).tracks.single().state)

        server.drafts.choose(user.id, trackId, "tidal:9")
        val chosen = server.draft(draft.id).tracks.single()
        assertEquals(PlaylistImportTrackState.CONFIRMED, chosen.state)
        assertEquals(external("9"), chosen.chosen)
        assertEquals(listOf("tidal:a", "tidal:9"), chosen.candidates.map { it.id })
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `another user can neither read nor change a draft`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        found("a", "b")
        matchClear("a")
        matchUncertain("b")
        val server = server()
        val draft = server.reviewed()
        val trackId = draft.tracks[1].id
        val drafts = server.drafts

        assertNull(drafts.find(stranger.id, draft.id))
        assertNull(drafts.track(stranger.id, trackId))
        assertTrue(drafts.recent(stranger.id).isEmpty())
        assertRefused(Reason.NOT_FOUND) { drafts.confirm(stranger.id, trackId) }
        assertRefused(Reason.NOT_FOUND) { drafts.choose(stranger.id, trackId, "tidal:b") }
        assertRefused(Reason.NOT_FOUND) { drafts.skip(stranger.id, trackId) }
        assertRefused(Reason.NOT_FOUND) { drafts.searchCandidates(stranger.id, trackId, "song") }
        assertRefused(Reason.NOT_FOUND) { drafts.retry(stranger.id, draft.id) }
        assertRefused(Reason.NOT_FOUND) { drafts.discard(stranger.id, draft.id) }
        assertRefused(Reason.NOT_FOUND) { drafts.submit(stranger.id, draft.id, "Mix") }

        val registry = UiRegistry()
        val translations = TranslationService(registry)
        val state = mockk<ImporterState> { every { authChanges } returns emptyFlow() }
        val client = ClientInfo(ApiVersion.CURRENT, UiSchemaVersion.CURRENT, "en")
        fun scope(account: User, vararg params: Pair<String, String>) = ServerUiRenderScope(
            user = UserInfo.fromUser(account),
            context = UiContext(params = params.toMap()),
            i18n = translations.translator(UiRegistry.SERVER_SOURCE, "en"),
            settings = mockk(),
            clientSchemaVersion = UiSchemaVersion.CURRENT,
            account = account,
            client = client,
            call = null,
        )

        val review = PlaylistImportReviewPageContribution(drafts, state)
        val importParam = PlaylistImportReviewPageContribution.PARAM_IMPORT to draft.id.toString()
        val match = PlaylistImportMatchPageContribution(drafts)
        val trackParam = PlaylistImportMatchPageContribution.PARAM_TRACK to trackId.toString()
        assertTrue(review.render(scope(user, importParam)) is UiComponent.Column)
        assertTrue(match.render(scope(user, trackParam)) is UiComponent.Column)
        assertTrue(review.render(scope(stranger, importParam)) is UiComponent.EmptyState)
        assertTrue(review.toolbar(scope(stranger, importParam)).isEmpty())
        assertTrue(match.render(scope(stranger, trackParam)) is UiComponent.EmptyState)
        assertTrue(match.search(scope(stranger, trackParam), PlaylistImportMatchPageContribution.FIELD_SONG, "song").isEmpty())
        val links = PlaylistImportPageContribution(drafts).render(scope(stranger)) as UiComponent.Column
        assertTrue(links.children.none { it is UiComponent.Section })

        val trackValue = mapOf(PlaylistImportReviewPageContribution.PARAM_TRACK to UiValue.of(trackId.toString()))
        val importValue = mapOf(importParam.first to UiValue.of(importParam.second))
        val attempts = listOf(
            PlaylistImportReviewPageContribution.ACTION_CONFIRM to trackValue,
            PlaylistImportReviewPageContribution.ACTION_SKIP to trackValue,
            PlaylistImportReviewPageContribution.ACTION_CHOOSE to trackValue,
            PlaylistImportReviewPageContribution.ACTION_RETRY to importValue,
            PlaylistImportReviewPageContribution.ACTION_DISCARD to importValue,
            PlaylistImportReviewPageContribution.ACTION_SUBMIT to
                importValue + (PlaylistImportReviewPageContribution.FIELD_NAME to UiValue.of("Mix")),
        )
        attempts.forEach { (action, values) ->
            assertEquals(UiInvokeStatus.ERROR, review.invoke(scope(stranger, importParam), action, values).status, action)
        }
        assertEquals(draft, server.draft(draft.id))
        assertEquals(0, playlists())
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `drafts older than 30 days are removed when a new one is created`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        found("a")
        val server = server()
        val old = server.reviewed()
        val recent = server.reviewed()
        transaction(database) {
            listOf(old to 31, recent to 29).forEach { (draft, days) ->
                PlaylistImportTable.update({ PlaylistImportTable.id eq draft.id }) {
                    it[createdAt] = System.currentTimeMillis() - days.days.inWholeMilliseconds
                }
            }
        }

        val created = server.reviewed()

        assertEquals(listOf(created.id, recent.id), server.drafts.recent(user.id).map { it.id })
        assertEquals(2, transaction(database) { PlaylistImportTrackTable.selectAll().count().toInt() })
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a discarded draft stops its job and leaves nothing behind`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        found("a")
        val reached = CompletableDeferred<Unit>()
        coEvery { matcher.match(any(), any(), any()) } coAnswers {
            reached.complete(Unit)
            CompletableDeferred<PlaylistTrackMatch>().await()
        }
        val server = server()
        val id = server.drafts.create(user.id, link)
        withTimeout(10.seconds) { reached.await() }

        server.drafts.discard(user.id, id)

        eventually { server.jobs.jobsOf(PlaylistImportService.JOB_KIND).all { it.info.status == JobStatus.CANCELLED } }
        assertNull(server.drafts.find(user.id, id))
        assertEquals(0, transaction(database) { PlaylistImportTrackTable.selectAll().count().toInt() })
        assertRefused(Reason.INVALID_LINK) { server.drafts.create(user.id, "https://tidal.com/playlist/1") }
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a draft discarded while a match is being saved stays gone`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        found("a", "b")
        val reached = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        coEvery { matcher.match(track("a"), any(), any()) } coAnswers {
            reached.complete(Unit)
            // The job ignores its cancellation here and goes on writing after the discard.
            withContext(NonCancellable) { release.await() }
            PlaylistTrackMatch(PlaylistMatchRating.CLEAR, listOf(external("a")))
        }
        val server = server()
        val id = server.drafts.create(user.id, link)
        withTimeout(10.seconds) { reached.await() }

        server.drafts.discard(user.id, id)
        release.complete(Unit)

        eventually { server.jobs.jobsOf(PlaylistImportService.JOB_KIND).all { it.info.status == JobStatus.CANCELLED } }
        delay(100.milliseconds)
        assertNull(server.drafts.find(user.id, id))
        assertEquals(0, transaction(database) { PlaylistImportTable.selectAll().count().toInt() })
        assertEquals(0, transaction(database) { PlaylistImportTrackTable.selectAll().count().toInt() })
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `deleting the created playlist keeps the draft`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        found("a")
        matchClear("a")
        val server = server()
        val draft = server.reviewed()
        val playlistId = server.drafts.submit(user.id, draft.id, "Mix")

        userPlaylistService.delete(playlistId)

        assertEquals(PlaylistImportStatus.IMPORTED, server.draft(draft.id).status)
        assertNull(server.draft(draft.id).playlistId)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `changes reach only the owner of the draft`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        found("a")
        matchClear("a")
        val server = server()
        val draft = server.reviewed()
        val own = async(start = CoroutineStart.UNDISPATCHED) { server.drafts.changes(user.id, draft.id).first() }
        val foreign = async(start = CoroutineStart.UNDISPATCHED) { server.drafts.changes(stranger.id, draft.id).first() }

        server.drafts.skip(user.id, draft.tracks.single().id)

        withTimeout(5.seconds) { own.await() }
        assertTrue(foreign.isActive)
        foreign.cancel()
    }
}
