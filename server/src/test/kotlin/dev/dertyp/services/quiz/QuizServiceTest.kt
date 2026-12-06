package dev.dertyp.services.quiz

import dev.dertyp.DbDialect
import dev.dertyp.TestDatabase
import dev.dertyp.audio.Transcoder
import dev.dertyp.config.ServerConfig
import dev.dertyp.data.*
import dev.dertyp.db.ImageTable
import dev.dertyp.db.QuizResultTable
import dev.dertyp.db.QuizTable
import dev.dertyp.db.ServerSettingTable
import dev.dertyp.db.UserTable
import dev.dertyp.routing.QuizPublicRoutes
import dev.dertyp.routing.quizPublicRoutes
import dev.dertyp.serializers.AppJson
import dev.dertyp.services.AudioAnalysisService
import dev.dertyp.services.ImageService
import dev.dertyp.services.ListeningStatsService
import dev.dertyp.services.ReverseProxyService
import dev.dertyp.services.settings.QuizSettings
import dev.dertyp.services.settings.ServerSettingsRegistry
import dev.dertyp.services.settings.ServerSettingsService
import io.github.smiley4.ktoropenapi.OpenApi
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import java.io.File
import java.nio.ByteBuffer
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class QuizServiceTest {
    @TempDir
    lateinit var directory: File

    private lateinit var database: Database
    private lateinit var service: QuizService
    private lateinit var settings: ServerSettingsService
    private val proxy = mockk<ReverseProxyService>()
    private val stats = mockk<ListeningStatsService>()
    private val userId = UUID.randomUUID()

    private fun setup(dialect: DbDialect) {
        database = TestDatabase.connect(
            dialect, "quiz_service_test", ImageTable, UserTable, ServerSettingTable, QuizTable, QuizResultTable
        )
        transaction(database) {
            UserTable.insert {
                it[id] = userId
                it[username] = "quiz-owner"
                it[passwordHash] = "hash"
            }
        }
        every { proxy.isConnected } returns true
        every { proxy.proxyHost } returns "proxy.example.org"
        every { proxy.controlPort } returns 443
        every { proxy.proxySsl } returns true
        every { proxy.proxyId } returns "instance-1"
        settings = ServerSettingsService(ServerSettingsRegistry(QuizSettings.all))
        startKoin {
            modules(module {
                single { settings }
                single { proxy }
                single { stats }
                single { mockk<AudioAnalysisService>(relaxed = true) }
                single { mockk<ImageService>(relaxed = true) }
                single { mockk<Transcoder>(relaxed = true) }
            })
        }
        service = QuizService(
            ServerConfig(
                MapApplicationConfig(
                    "audio.custom" to directory.resolve("custom").path,
                    "data.images" to directory.resolve("images").path,
                    "data.animated-images" to directory.resolve("animated").path,
                    "data.quizzes" to directory.resolve("quizzes").path,
                    "podcasts.library" to directory.resolve("podcasts").path,
                    "podcasts.imports" to directory.resolve("imports").path,
                )
            )
        )
    }

    @AfterEach
    fun tearDown() {
        stopKoin()
        TestDatabase.cleanUp()
    }

    private fun song(index: Int, count: Long) =
        TopSongEntry(null, "Song $index", "Artist $index", null, null, count, listenedMs = count * 180_000)

    private fun artist(index: Int, count: Long) = TopArtistEntry(null, "Artist $index", null, count)

    private fun listeningStats() = ListeningStats(
        range = null,
        timezone = "UTC",
        rangeStart = 0,
        rangeEnd = 1,
        listenCount = 1000,
        listenedMs = 120 * 60_000L,
        comparison = null,
        uniqueSongs = 20,
        uniqueArtists = 10,
        uniqueAlbums = 0,
        topSongs = (1..20).map { song(it, 100L - it) },
        topArtists = (1..10).map { artist(it, 200L - it) },
        topAlbums = emptyList(),
        listenClock = ListenClock(List(24) { if (it == 20) 50L else 1L }, List(7) { 1L }),
        streaks = ListeningStreaks(0, 0),
        discoveries = Discoveries(emptyList(), emptyList()),
    )

    private fun request(types: List<QuizQuestionType> = QuizQuestionType.entries) = CreateQuizRequest(
        title = "My year",
        displayName = "Alex",
        period = StatsPeriod.Calendar(2025),
        timezone = "UTC",
        questionTypes = types,
        clipSeconds = 12,
        expiryDays = 30,
    )

    private fun decrypt(file: File, key: ByteArray): ByteArray {
        val blob = file.readBytes()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, blob.copyOfRange(0, 12)))
        return cipher.doFinal(blob, 12, blob.size - 12)
    }

    private suspend fun createQuiz(): QuizLink {
        coEvery { stats.statsForPeriod(any(), any(), any(), any(), any(), any()) } returns listeningStats()
        val progress = service.createQuiz(userId, request()).toList()
        assertEquals(QuizBuildStep.PICKING_QUESTIONS, progress.first().step)
        assertEquals(QuizBuildStep.SAVED, progress.last().step)
        return assertNotNull(progress.last().link)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a created quiz is stored, encrypted on disk and linked`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)

        val link = createQuiz()
        val key = Base64.getUrlDecoder().decode(link.key)
        val file = File(directory.resolve("quizzes"), "${link.quizId}.bin")
        val plaintext = decrypt(file, key)
        val manifestLength = ByteBuffer.wrap(plaintext, 4, 4).int
        val manifest = AppJson.decodeFromString(
            QuizManifest.serializer(),
            plaintext.copyOfRange(8, 8 + manifestLength).toString(Charsets.UTF_8),
        )

        assertEquals("proxy.example.org", link.proxyHost)
        assertEquals("instance-1", link.instanceId)
        assertEquals("My year", manifest.title)
        assertEquals(12, manifest.clipSeconds)
        assertEquals(
            listOf(
                QuizQuestionType.TOP_ARTIST,
                QuizQuestionType.SONG_OF_PERIOD,
                QuizQuestionType.PLAYED_MORE,
                QuizQuestionType.PLAYED_MORE,
                QuizQuestionType.LISTEN_TIME_OF_DAY,
                QuizQuestionType.MINUTES_LISTENED,
            ),
            manifest.questions.map { it.type },
        )
        assertEquals("What was my song of 2025?", manifest.questions[1].prompt)
        val singles = listOf(1, 4, 5).map { manifest.questions[it].variants.single() }
        assertEquals("Song 1", singles[0].options[singles[0].correct].title)
        assertEquals("Evening", singles[1].options[singles[1].correct].title)
        assertEquals("120 minutes", singles[2].options[singles[2].correct].title)
        assertEquals(1, manifest.questions[0].variants.size)
        assertEquals(listOf(3, 3), manifest.questions.filter { it.type == QuizQuestionType.PLAYED_MORE }.map { it.variants.size })
        assertTrue(manifest.questions.flatMap { it.variants }.all { it.clip == null })

        val details = assertNotNull(service.getQuiz(userId, link.quizId))
        assertEquals(StatsPeriod.Calendar(2025), details.period)
        assertEquals(
            manifest.questions.map { question -> question.variants.map { it.correct } },
            details.questions.map { question -> question.variants.map { it.correctOption } },
        )
        assertEquals(
            manifest.questions.map { question -> question.variants.map { it.options.size } },
            details.questions.map { question -> question.variants.map { it.options.size } },
        )
        assertEquals(QuizStatus.ACTIVE, details.summary.status)
        assertEquals(link, service.getQuizLink(userId, link.quizId))
        assertNull(service.getQuiz(UUID.randomUUID(), link.quizId))
        assertEquals(1, service.availability(userId).activeCount)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `availability follows the settings and the proxy`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        assertEquals(QuizAvailabilityStatus.AVAILABLE, service.availability(userId).status)

        every { proxy.proxySsl } returns false
        assertEquals(QuizAvailabilityStatus.PROXY_NOT_TLS, service.availability(userId).status)
        every { proxy.proxyId } returns null
        assertEquals(QuizAvailabilityStatus.NO_PROXY, service.availability(userId).status)
        settings.set(QuizSettings.ENABLED, false)
        assertEquals(QuizAvailabilityStatus.DISABLED, service.availability(userId).status)
        val error = assertThrows<IllegalStateException> { service.createQuiz(userId, request()).toList() }
        assertEquals("DISABLED", error.message)

        settings.set(QuizSettings.ENABLED, true)
        every { proxy.proxyId } returns "instance-1"
        every { proxy.proxySsl } returns true
        settings.set(QuizSettings.MAX_ACTIVE_PER_USER, 1)
        createQuiz()
        assertEquals(QuizAvailability(QuizAvailabilityStatus.LIMIT_REACHED, 1, 1), service.availability(userId))
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `invalid requests and thin listening are refused`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        assertThrows<IllegalArgumentException> { service.createQuiz(userId, request().copy(clipSeconds = 10)).toList() }
        assertThrows<IllegalArgumentException> { service.createQuiz(userId, request().copy(expiryDays = 14)).toList() }
        assertThrows<IllegalArgumentException> { service.createQuiz(userId, request().copy(title = " ")).toList() }
        assertThrows<IllegalArgumentException> { service.createQuiz(userId, request(emptyList())).toList() }

        coEvery { stats.statsForPeriod(any(), any(), any(), any(), any(), any()) } returns listeningStats()
        val error = assertThrows<IllegalStateException> {
            service.createQuiz(userId, request(listOf(QuizQuestionType.SONG_OF_PERIOD, QuizQuestionType.NAME_THAT_SONG))).toList()
        }
        assertEquals(QuizService.NOT_ENOUGH_LISTENING, error.message)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `friends download the bundle and submit one result per session`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val link = createQuiz()
        val key = Base64.getUrlDecoder().decode(link.key)
        val token = QuizCrypto.accessToken(key)
        val questions = assertNotNull(service.getQuiz(userId, link.quizId)).questions

        testApplication {
            environment { config = MapApplicationConfig() }
            application {
                install(OpenApi)
                install(ContentNegotiation) { json(AppJson) }
                routing { quizPublicRoutes(service) }
            }
            val bundlePath = "/quiz/${link.quizId}/bundle"
            val resultPath = "/quiz/${link.quizId}/result"

            val missing = client.get(bundlePath)
            val wrongToken = client.get(bundlePath) { header(HttpHeaders.Authorization, "Bearer ${QuizCrypto.accessToken(ByteArray(32))}") }
            val unknown = client.get("/quiz/${"0".repeat(32)}/bundle") { header(HttpHeaders.Authorization, "Bearer $token") }
            listOf(missing, wrongToken, unknown).forEach {
                assertEquals(HttpStatusCode.NotFound, it.status)
                assertEquals("", it.bodyAsText())
            }

            val bundle = client.get(bundlePath) { header(HttpHeaders.Authorization, "Bearer $token") }
            assertEquals(HttpStatusCode.OK, bundle.status)
            assertEquals(ContentType.Application.OctetStream, bundle.contentType()?.withoutParameters())
            val session = assertNotNull(bundle.headers[QuizPublicRoutes.SESSION_HEADER])
            assertEquals(22, session.length)
            val bytes = bundle.bodyAsBytes()
            assertEquals(bytes.size.toString(), bundle.headers[HttpHeaders.ContentLength])
            assertContentEquals(File(directory.resolve("quizzes"), "${link.quizId}.bin").readBytes(), bytes)

            fun body(name: String, answers: List<Pair<Int, Int>>) =
                """{"name":"$name","answers":[${answers.joinToString(",") { """{"variant":0,"option":${it.first},"ms":${it.second}}""" }}]}"""

            val answers = questions.map { it.variants.first() }.mapIndexed { index, variant ->
                if (index == 0) (variant.correctOption + 1) % variant.options.size to 1000 else variant.correctOption to 0
            }
            suspend fun post(sessionId: String?, text: String) = client.post(resultPath) {
                header(HttpHeaders.Authorization, "Bearer $token")
                if (sessionId != null) header(QuizPublicRoutes.SESSION_HEADER, sessionId)
                contentType(ContentType.Application.Json)
                setBody(text)
            }

            assertEquals(HttpStatusCode.BadRequest, post(session, body(" ", answers)).status)
            assertEquals(HttpStatusCode.BadRequest, post(session, body("Sam", answers.drop(1))).status)
            assertEquals(HttpStatusCode.BadRequest, post(session, body("Sam", listOf(9 to 0) + answers.drop(1))).status)
            assertEquals(HttpStatusCode.BadRequest, post(session, "not json").status)
            assertEquals(HttpStatusCode.PayloadTooLarge, post(session, body("x".repeat(5000), answers)).status)
            assertEquals(HttpStatusCode.Conflict, post(null, body("Sam", answers)).status)
            assertEquals(
                HttpStatusCode.UnprocessableEntity,
                post(session, body("Sam", answers.map { it.first to 10_000 })).status,
            )

            val second = client.get(bundlePath) { header(HttpHeaders.Authorization, "Bearer $token") }
                .headers[QuizPublicRoutes.SESSION_HEADER]
            val accepted = post(second, body(" Sam ", answers))
            assertEquals(HttpStatusCode.OK, accepted.status)
            val response = AppJson.decodeFromString(QuizResultResponse.serializer(), accepted.bodyAsText())
            assertEquals(listOf(0) + List(questions.size - 1) { 100 }, response.points)
            assertEquals(questions.size - 1, response.rightCount)
            assertEquals(100 * (questions.size - 1), response.score)
            assertEquals(HttpStatusCode.Conflict, post(second, body("Sam", answers)).status)

            val details = assertNotNull(service.getQuiz(userId, link.quizId))
            val result = details.results.single()
            assertEquals("Sam", result.name)
            assertFalse(result.seen)
            assertEquals(response.points, result.answers.map { it.points })
            assertEquals(1, details.summary.unseenCount)
            assertTrue(service.markResultsSeen(userId, link.quizId))
            assertEquals(0, service.listQuizzes(userId).single().unseenCount)

            assertTrue(service.endQuiz(userId, link.quizId))
            assertFalse(File(directory.resolve("quizzes"), "${link.quizId}.bin").exists())
            assertEquals(HttpStatusCode.NotFound, client.get(bundlePath) { header(HttpHeaders.Authorization, "Bearer $token") }.status)
            assertEquals(HttpStatusCode.NotFound, post(second, body("Sam", answers)).status)
            assertNull(service.getQuizLink(userId, link.quizId))
            assertEquals(QuizStatus.ENDED, service.listQuizzes(userId).single().status)
        }

        assertTrue(service.deleteQuiz(userId, link.quizId))
        assertNull(service.getQuiz(userId, link.quizId))
        transaction(database) { assertEquals(0, QuizResultTable.selectAll().count()) }
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `expired bundles and orphan files are removed`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val link = createQuiz()
        val quizzes = directory.resolve("quizzes")
        val orphan = File(quizzes, "${"a".repeat(32)}.bin").apply { writeBytes(byteArrayOf(1)) }
        val fresh = File(quizzes, "${"b".repeat(32)}.bin").apply { writeBytes(byteArrayOf(1)) }
        orphan.setLastModified(System.currentTimeMillis() - 2 * 3_600_000)

        assertEquals(1, service.removeOrphanBundles())
        assertFalse(orphan.exists())
        assertTrue(fresh.exists())
        assertEquals(0, service.removeExpiredBundles())

        val later = System.currentTimeMillis() + 31L * 24 * 3_600_000
        assertEquals(1, service.removeExpiredBundles(later))
        assertFalse(File(quizzes, "${link.quizId}.bin").exists())
        assertEquals(QuizStatus.EXPIRED, service.listQuizzes(userId, later).single().status)
        assertNotNull(service.getQuiz(userId, link.quizId, later))
    }

    private fun addResults(quizHexId: String, scores: List<Pair<Int, Boolean>>) {
        val quizId = QuizCrypto.idFromHex(quizHexId)!!
        transaction(database) {
            QuizResultTable.batchInsert(scores.withIndex()) { (index, entry) ->
                this[QuizResultTable.quiz] = quizId
                this[QuizResultTable.name] = "Player $index"
                this[QuizResultTable.score] = entry.first
                this[QuizResultTable.rightCount] = 1
                this[QuizResultTable.answers] = "[]"
                this[QuizResultTable.seen] = entry.second
                this[QuizResultTable.createdAt] = 1_000L + index
            }
        }
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `availability reports the first failing condition in a fixed order`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        settings.set(QuizSettings.MAX_ACTIVE_PER_USER, 1)
        createQuiz()

        every { proxy.isConnected } returns false
        every { proxy.proxySsl } returns false
        settings.set(QuizSettings.ENABLED, false)
        assertEquals(QuizAvailabilityStatus.DISABLED, service.availability(userId).status)

        settings.set(QuizSettings.ENABLED, true)
        assertEquals(QuizAvailabilityStatus.NO_PROXY, service.availability(userId).status)

        every { proxy.isConnected } returns true
        assertEquals(QuizAvailabilityStatus.PROXY_NOT_TLS, service.availability(userId).status)

        every { proxy.proxySsl } returns true
        assertEquals(QuizAvailabilityStatus.LIMIT_REACHED, service.availability(userId).status)

        settings.set(QuizSettings.MAX_ACTIVE_PER_USER, 2)
        assertEquals(QuizAvailability(QuizAvailabilityStatus.AVAILABLE, 1, 2), service.availability(userId))
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `ending a quiz removes its file and keeps the row and results`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val link = createQuiz()
        val file = File(directory.resolve("quizzes"), "${link.quizId}.bin")
        addResults(link.quizId, listOf(70 to false, 20 to true))
        assertTrue(file.exists())

        assertTrue(service.endQuiz(userId, link.quizId, nowMs = 5_000))
        assertFalse(file.exists())
        val ended = service.listQuizzes(userId).single()
        assertEquals(QuizStatus.ENDED, ended.status)
        assertEquals(2, ended.playedCount)
        assertEquals(70, ended.topScore)
        assertEquals(2, assertNotNull(service.getQuiz(userId, link.quizId)).results.size)
        assertEquals(0, service.availability(userId).activeCount)

        val endedAt = ended.endedAt
        assertTrue(service.endQuiz(userId, link.quizId, nowMs = 9_000))
        assertEquals(endedAt, service.listQuizzes(userId).single().endedAt)
        assertFalse(service.endQuiz(UUID.randomUUID(), link.quizId))
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `deleting a quiz removes the file the row and the results`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val link = createQuiz()
        val file = File(directory.resolve("quizzes"), "${link.quizId}.bin")
        addResults(link.quizId, listOf(70 to false))

        assertFalse(service.deleteQuiz(UUID.randomUUID(), link.quizId))
        assertTrue(file.exists())
        assertTrue(service.deleteQuiz(userId, link.quizId))

        assertFalse(file.exists())
        assertTrue(service.listQuizzes(userId).isEmpty())
        transaction(database) {
            assertEquals(0, QuizTable.selectAll().count())
            assertEquals(0, QuizResultTable.selectAll().count())
        }
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `listing counts played top score and unseen results and marking them seen clears the unseen count`(
        dialect: DbDialect
    ): Unit = runBlocking {
        setup(dialect)
        settings.set(QuizSettings.MAX_ACTIVE_PER_USER, 3)
        val first = createQuiz()
        val second = createQuiz()
        addResults(first.quizId, listOf(10 to true, 80 to false, 40 to false))

        val before = service.listQuizzes(userId).associateBy { it.id }
        val withResults = assertNotNull(before[first.quizId])
        assertEquals(3, withResults.playedCount)
        assertEquals(80, withResults.topScore)
        assertEquals(2, withResults.unseenCount)
        val empty = assertNotNull(before[second.quizId])
        assertEquals(0, empty.playedCount)
        assertNull(empty.topScore)
        assertEquals(0, empty.unseenCount)

        assertFalse(service.markResultsSeen(UUID.randomUUID(), first.quizId))
        assertEquals(2, assertNotNull(service.getQuiz(userId, first.quizId)).summary.unseenCount)

        assertTrue(service.markResultsSeen(userId, first.quizId))
        val after = service.listQuizzes(userId).associateBy { it.id }
        assertEquals(0, assertNotNull(after[first.quizId]).unseenCount)
        assertEquals(3, assertNotNull(after[first.quizId]).playedCount)
        assertTrue(assertNotNull(service.getQuiz(userId, first.quizId)).results.all { it.seen })
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `listing reports the top scorer, recent players, latest result and the bundle size`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        settings.set(QuizSettings.MAX_ACTIVE_PER_USER, 3)
        val first = createQuiz()
        val second = createQuiz()
        addResults(first.quizId, listOf(10 to true, 80 to false, 40 to false, 80 to false))
        val quizzes = directory.resolve("quizzes")

        val listed = service.listQuizzes(userId).associateBy { it.id }
        val played = assertNotNull(listed[first.quizId])
        assertEquals("Player 1", played.topScorer)
        assertEquals(listOf("Player 3", "Player 2", "Player 1"), played.recentPlayers)
        assertEquals(QuizResultPreview("Player 3", 80, 1_003L), played.latestResult)
        assertEquals(File(quizzes, "${first.quizId}.bin").length(), played.bundleSize)
        assertEquals(played, assertNotNull(service.getQuiz(userId, first.quizId)).summary)

        val unplayed = assertNotNull(listed[second.quizId])
        assertNull(unplayed.topScorer)
        assertTrue(unplayed.recentPlayers.isEmpty())
        assertNull(unplayed.latestResult)
        assertEquals(File(quizzes, "${second.quizId}.bin").length(), unplayed.bundleSize)

        assertTrue(service.endQuiz(userId, first.quizId))
        val ended = service.listQuizzes(userId).associateBy { it.id }
        assertEquals(0, assertNotNull(ended[first.quizId]).bundleSize)
        assertEquals("Player 1", assertNotNull(ended[first.quizId]).topScorer)
        assertEquals(unplayed.bundleSize, assertNotNull(ended[second.quizId]).bundleSize)

        val later = System.currentTimeMillis() + 31L * 24 * 3_600_000
        assertEquals(unplayed.bundleSize, assertNotNull(service.getQuiz(userId, second.quizId, later)).summary.bundleSize)
        assertEquals(1, service.removeExpiredBundles(later))
        assertTrue(service.listQuizzes(userId, later).all { it.bundleSize == 0L })
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `the estimate gives the most questions and an upper bound of the bundle size`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        settings.set(QuizSettings.VARIANTS_PER_QUESTION, 1)
        val all = service.estimateQuiz(QuizQuestionType.entries, 12)
        assertEquals(11, all.questionCount)
        assertEquals(all, service.estimateQuiz(QuizQuestionType.entries.reversed() + QuizQuestionType.entries, 12))
        assertEquals(5, service.estimateQuiz(listOf(QuizQuestionType.SONG_OF_PERIOD, QuizQuestionType.NAME_THAT_SONG), 12).questionCount)

        val clipBytesPerSecond = Transcoder.CLIP_KBPS * 1000L / 8
        val clippedQuestions = 6
        val longerClips = service.estimateQuiz(QuizQuestionType.entries, 15).bytes - all.bytes
        assertTrue(longerClips - clippedQuestions * 3 * clipBytesPerSecond in 0..100)
        assertTrue(all.bytes > clippedQuestions * 12 * clipBytesPerSecond)

        val textOnly = listOf(QuizQuestionType.LISTEN_TIME_OF_DAY, QuizQuestionType.MINUTES_LISTENED)
        val small = service.estimateQuiz(textOnly, 8)
        assertEquals(2, small.questionCount)
        assertTrue(small.bytes in 1..10_000)
        assertEquals(small.bytes + 1, service.estimateQuiz(textOnly, 12).bytes)

        assertEquals(QuizEstimate(0, 0), service.estimateQuiz(emptyList(), 12))
        assertThrows<IllegalArgumentException> { service.estimateQuiz(QuizQuestionType.entries, 10) }

        settings.set(QuizSettings.VARIANTS_PER_QUESTION, 3)
        val varied = service.estimateQuiz(QuizQuestionType.entries, 12)
        assertEquals(all.questionCount, varied.questionCount)
        val variedLongerClips = service.estimateQuiz(QuizQuestionType.entries, 15).bytes - varied.bytes
        assertTrue(variedLongerClips - clippedQuestions * 3 * 3 * clipBytesPerSecond in 0..300)
        assertTrue(varied.bytes > clippedQuestions * 3 * 12 * clipBytesPerSecond)
        assertEquals(small, service.estimateQuiz(textOnly, 8))

        val link = createQuiz()
        val built = service.listQuizzes(userId).single { it.id == link.quizId }
        assertTrue(built.questionCount <= varied.questionCount)
        assertTrue(built.bundleSize in 1..varied.bytes)
    }

    @Test
    fun `the computed bundle size matches the written bundle`() {
        val questions = listOf(
            QuizManifestQuestion(
                QuizQuestionType.NAME_THAT_SONG,
                "Which song is this?",
                listOf(
                    QuizManifestVariant(
                        "clip0",
                        listOf(QuizManifestOption("Song", "Artist", "cover0"), QuizManifestOption("Other", null, null)),
                        0,
                    ),
                    QuizManifestVariant(
                        "clip1",
                        listOf(QuizManifestOption("Third", "Artist", null), QuizManifestOption("Fourth", null, "cover0")),
                        1,
                    ),
                ),
            )
        )
        val assets = listOf(
            QuizAsset("clip0", QuizBundle.MIME_CLIP, ByteArray(1234) { it.toByte() }),
            QuizAsset("clip1", QuizBundle.MIME_CLIP, ByteArray(987) { 3 }),
            QuizAsset("cover0", QuizBundle.MIME_COVER, ByteArray(321) { 7 }),
        )
        val plaintext = QuizBundle.plaintext("Title", "Alex", 1_000_000L, 12, questions, assets)
        val written = QuizBundle.write(directory, "c".repeat(32), plaintext, QuizCrypto.randomBytes(QuizCrypto.KEY_BYTES))

        val computed = QuizBundle.encryptedSize(
            "Title", "Alex", 1_000_000L, 12, questions,
            assets.map { QuizManifestAsset(it.ref, 0, it.bytes.size.toLong(), it.mime) },
        )
        assertEquals(written, computed)
    }
}
