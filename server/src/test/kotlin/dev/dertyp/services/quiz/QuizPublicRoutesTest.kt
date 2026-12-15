package dev.dertyp.services.quiz

import dev.dertyp.DbDialect
import dev.dertyp.TestDatabase
import dev.dertyp.audio.Transcoder
import dev.dertyp.config.ServerConfig
import dev.dertyp.configureHTTP
import dev.dertyp.data.QuizAnswer
import dev.dertyp.data.QuizQuestionType
import dev.dertyp.data.StatsPeriod
import dev.dertyp.db.ImageTable
import dev.dertyp.db.QuizResultTable
import dev.dertyp.db.QuizTable
import dev.dertyp.db.ServerSettingTable
import dev.dertyp.db.UserTable
import dev.dertyp.routing.QuizPublicRoutes
import dev.dertyp.routing.quizPublicRoutes
import dev.dertyp.serializers.AppJson
import dev.dertyp.services.ApiKeyService
import dev.dertyp.services.AudioAnalysisService
import dev.dertyp.services.ImageService
import dev.dertyp.services.JwtService
import dev.dertyp.services.ListeningStatsService
import dev.dertyp.services.ReverseProxyService
import dev.dertyp.services.settings.QuizSettings
import dev.dertyp.services.settings.ServerSettingsRegistry
import dev.dertyp.services.settings.ServerSettingsService
import io.github.smiley4.ktoropenapi.OpenApi
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.options
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import java.io.File
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.roundToInt
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class QuizPublicRoutesTest {
    @TempDir
    lateinit var directory: File

    private lateinit var database: Database
    private lateinit var service: QuizService
    private lateinit var settings: ServerSettingsService
    private val proxy = mockk<ReverseProxyService>()
    private val ownerId = UUID.randomUUID()

    private class Fixture(val id: UUID, val hexId: String, val key: ByteArray) {
        val token: String = QuizCrypto.accessToken(key)
        val bundlePath = "/quiz/$hexId/bundle"
        val resultPath = "/quiz/$hexId/result"
    }

    private val clipSeconds = 10
    private val correct = listOf(1, 2, 3, 0)

    private fun setup(dialect: DbDialect) {
        database = TestDatabase.connect(
            dialect, "quiz_public_routes_test", ImageTable, UserTable, ServerSettingTable, QuizTable, QuizResultTable
        )
        transaction(database) {
            UserTable.insert {
                it[id] = ownerId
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
                single { mockk<ListeningStatsService>() }
                single { mockk<AudioAnalysisService>(relaxed = true) }
                single { mockk<ImageService>(relaxed = true) }
                single { mockk<Transcoder>(relaxed = true) }
                single { mockk<JwtService>(relaxed = true) }
                single { mockk<ApiKeyService>(relaxed = true) }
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

    private fun storedQuestions() = correct.mapIndexed { index, right ->
        StoredQuizQuestion(
            QuizQuestionType.TOP_ARTIST,
            "Question $index",
            listOf(StoredQuizVariant(listOf("A", "B", "C", "D"), right), StoredQuizVariant(listOf("E", "F", "G"), (right + 1) % 3)),
        )
    }

    private fun createQuiz(
        expiresAt: Long = System.currentTimeMillis() + 86_400_000L,
        endedAt: Long? = null,
        writeBundle: Boolean = true,
    ): Fixture {
        val quizId = QuizCrypto.newId()
        val key = QuizCrypto.randomBytes(QuizCrypto.KEY_BYTES)
        val hex = QuizCrypto.idToHex(quizId)
        val questions = storedQuestions()
        if (writeBundle) {
            val manifest = questions.map { question ->
                QuizManifestQuestion(
                    question.type,
                    question.prompt,
                    question.variants.map { variant ->
                        QuizManifestVariant(null, variant.options.map { QuizManifestOption(it, null, null) }, variant.correct)
                    },
                )
            }
            QuizBundle.write(
                directory.resolve("quizzes"), hex, QuizBundle.plaintext("Fixture quiz", "Alex", expiresAt, clipSeconds, manifest, emptyList()), key
            )
        }
        transaction(database) {
            QuizTable.insert {
                it[id] = quizId
                it[user] = ownerId
                it[QuizTable.title] = "Fixture quiz"
                it[displayName] = "Alex"
                it[QuizTable.expiresAt] = expiresAt
                it[QuizTable.endedAt] = endedAt
                it[questionCount] = questions.size
                it[QuizTable.clipSeconds] = this@QuizPublicRoutesTest.clipSeconds
                it[keyBytes] = key
                it[QuizTable.questions] = AppJson.encodeToString(ListSerializer(StoredQuizQuestion.serializer()), questions)
                it[period] = AppJson.encodeToString(StatsPeriod.serializer(), StatsPeriod.Calendar(2025))
            }
        }
        return Fixture(quizId, hex, key)
    }

    private fun decrypt(blob: ByteArray, key: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, blob.copyOfRange(0, 12)))
        return cipher.doFinal(blob, 12, blob.size - 12)
    }

    private suspend fun HttpClient.bundle(fixture: Fixture, token: String? = fixture.token) =
        get(fixture.bundlePath) { if (token != null) header(HttpHeaders.Authorization, "Bearer $token") }

    private suspend fun HttpClient.session(fixture: Fixture): String =
        assertNotNull(bundle(fixture).headers[QuizPublicRoutes.SESSION_HEADER])

    private fun resultBody(name: String, answers: List<Pair<Int, Int>>, variants: List<Int?> = answers.map { 0 }): String {
        val entries = answers.zip(variants).joinToString(",") { (answer, variant) ->
            val played = variant?.let { "\"variant\":$it," }.orEmpty()
            """{$played"option":${answer.first},"ms":${answer.second}}"""
        }
        return """{"name":"$name","answers":[$entries]}"""
    }

    private fun goodAnswers() = listOf(1 to 1000, 0 to 500, -1 to 0, 0 to 400)

    private suspend fun HttpClient.postResult(
        fixture: Fixture,
        session: String?,
        body: String,
        token: String? = fixture.token,
    ): HttpResponse = post(fixture.resultPath) {
        if (token != null) header(HttpHeaders.Authorization, "Bearer $token")
        if (session != null) header(QuizPublicRoutes.SESSION_HEADER, session)
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    private fun resultRows() = transaction(database) { QuizResultTable.selectAll().toList() }

    private fun expectedPoints(ms: Int) = (50 + 50 * (1 - ms / (clipSeconds * 1000.0))).roundToInt()

    private fun runRoutes(block: suspend HttpClient.() -> Unit) = testApplication {
        environment { config = MapApplicationConfig() }
        application {
            install(OpenApi)
            install(ContentNegotiation) { json(AppJson) }
            routing { quizPublicRoutes(service) }
        }
        client.block()
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `every unplayable bundle request answers an identical 404`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val active = createQuiz()
        val ended = createQuiz(endedAt = System.currentTimeMillis() - 1000)
        val expired = createQuiz(expiresAt = System.currentTimeMillis() - 1000)
        val unknown = Fixture(UUID.randomUUID(), "0".repeat(32), QuizCrypto.randomBytes(QuizCrypto.KEY_BYTES))

        runRoutes {
            val responses = mutableListOf<HttpResponse>()
            responses += bundle(unknown)
            responses += bundle(active, QuizCrypto.accessToken(QuizCrypto.randomBytes(QuizCrypto.KEY_BYTES)))
            responses += bundle(active, null)
            responses += bundle(active, "")
            responses += bundle(ended)
            responses += bundle(expired)
            responses += get("/quiz/not-a-hex-id/bundle") { header(HttpHeaders.Authorization, "Bearer ${active.token}") }
            settings.set(QuizSettings.ENABLED, false)
            responses += bundle(active)

            settings.set(QuizSettings.ENABLED, true)
            assertEquals(HttpStatusCode.OK, bundle(active).status)
            val reference = responses.first()
            responses.forEach {
                assertEquals(HttpStatusCode.NotFound, it.status)
                assertEquals(reference.bodyAsText(), it.bodyAsText())
                assertEquals(reference.headers[HttpHeaders.ContentType], it.headers[HttpHeaders.ContentType])
                assertEquals(reference.headers[HttpHeaders.ContentLength], it.headers[HttpHeaders.ContentLength])
                assertEquals(null, it.headers[QuizPublicRoutes.SESSION_HEADER])
            }
        }
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `an active quiz bundle is sent with its length and a session and decrypts with the key`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val fixture = createQuiz()

        runRoutes {
            val response = bundle(fixture)
            assertEquals(HttpStatusCode.OK, response.status)
            assertNotNull(response.headers[QuizPublicRoutes.SESSION_HEADER]).also { assertTrue(it.isNotEmpty()) }
            val bytes = response.bodyAsBytes()
            assertEquals(bytes.size.toString(), response.headers[HttpHeaders.ContentLength])
            assertContentEquals(directory.resolve("quizzes").resolve("${fixture.hexId}.bin").readBytes(), bytes)
            val plaintext = decrypt(bytes, fixture.key)
            assertEquals(QuizBundle.MAGIC, plaintext.copyOfRange(0, 4).toString(Charsets.US_ASCII))
            assertTrue(plaintext.toString(Charsets.UTF_8).contains("Fixture quiz"))
        }
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a correct result is scored with the speed formula and stored unseen`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val fixture = createQuiz()

        runRoutes {
            val response = postResult(fixture, session(fixture), resultBody("Sam", goodAnswers()))
            assertEquals(HttpStatusCode.OK, response.status)
            val parsed = AppJson.decodeFromString(QuizResultResponse.serializer(), response.bodyAsText())

            assertEquals(listOf(95, 0, 0, expectedPoints(400)), parsed.points)
            assertEquals(95, expectedPoints(1000))
            assertEquals(2, parsed.rightCount)
            assertEquals(parsed.points.sum(), parsed.score)

            val row = resultRows().single()
            assertEquals(fixture.id, row[QuizResultTable.quiz].value)
            assertEquals("Sam", row[QuizResultTable.name])
            assertEquals(parsed.score, row[QuizResultTable.score])
            assertEquals(2, row[QuizResultTable.rightCount])
            assertFalse(row[QuizResultTable.seen])
        }
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `answers are scored against the variant that was played`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val fixture = createQuiz()

        runRoutes {
            val answers = listOf(2 to 1000, 2 to 500, 3 to 300, 1 to 100)
            val response = postResult(fixture, session(fixture), resultBody("Sam", answers, listOf(1, 1, 0, 1)))
            assertEquals(HttpStatusCode.OK, response.status)
            val parsed = AppJson.decodeFromString(QuizResultResponse.serializer(), response.bodyAsText())

            assertEquals(listOf(expectedPoints(1000), 0, expectedPoints(300), expectedPoints(100)), parsed.points)
            assertEquals(3, parsed.rightCount)
            val stored = AppJson.decodeFromString(ListSerializer(QuizAnswer.serializer()), resultRows().single()[QuizResultTable.answers])
            assertEquals(listOf(1, 1, 0, 1), stored.map { it.variant })
            assertEquals(answers.map { it.first }, stored.map { it.option })
            assertEquals(parsed.points, stored.map { it.points })
        }
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `sessions are single use and bound to their quiz`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val first = createQuiz()
        val second = createQuiz()

        runRoutes {
            val session = session(first)
            assertEquals(HttpStatusCode.OK, postResult(first, session, resultBody("Sam", goodAnswers())).status)
            assertEquals(HttpStatusCode.Conflict, postResult(first, session, resultBody("Sam", goodAnswers())).status)

            val foreign = session(first)
            assertEquals(HttpStatusCode.Conflict, postResult(second, foreign, resultBody("Sam", goodAnswers())).status)
            assertEquals(HttpStatusCode.Conflict, postResult(first, null, resultBody("Sam", goodAnswers())).status)
            assertEquals(HttpStatusCode.Conflict, postResult(first, "unknown-session", resultBody("Sam", goodAnswers())).status)
            assertEquals(1, resultRows().size)
        }
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `answers that took longer than the session has lasted are rejected`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val fixture = createQuiz()

        runRoutes {
            val startedAt = System.currentTimeMillis()
            val session = session(fixture)
            val slow = List(correct.size) { 0 to clipSeconds * 1000 }
            val total = slow.sumOf { it.second.toLong() }
            val elapsed = System.currentTimeMillis() - startedAt
            assertTrue(total > elapsed + QuizService.TIMING_TOLERANCE_MS)

            assertEquals(HttpStatusCode.UnprocessableEntity, postResult(fixture, session, resultBody("Sam", slow)).status)
            assertEquals(0, resultRows().size)
            assertEquals(HttpStatusCode.Conflict, postResult(fixture, session, resultBody("Sam", goodAnswers())).status)
        }
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `oversized bodies and invalid results are refused`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val fixture = createQuiz()

        runRoutes {
            val session = session(fixture)
            val good = goodAnswers()
            val max = clipSeconds * 1000

            assertEquals(
                HttpStatusCode.PayloadTooLarge,
                postResult(fixture, session, resultBody("x".repeat(QuizPublicRoutes.MAX_BODY_BYTES.toInt() + 1), good)).status,
            )
            val invalid = listOf(
                resultBody("", good),
                resultBody("   ", good),
                resultBody("x".repeat(25), good),
                resultBody("Sam", good.drop(1)),
                resultBody("Sam", good + (0 to 0)),
                resultBody("Sam", listOf(4 to 0) + good.drop(1)),
                resultBody("Sam", listOf(-2 to 0) + good.drop(1)),
                resultBody("Sam", listOf(0 to max + 1) + good.drop(1)),
                resultBody("Sam", listOf(0 to -1) + good.drop(1)),
            )
            invalid.forEach { body ->
                assertEquals(HttpStatusCode.BadRequest, postResult(fixture, session, body).status, body)
            }
            assertEquals(0, resultRows().size)
        }
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `missing or out of range variants are refused`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val fixture = createQuiz()

        runRoutes {
            val session = session(fixture)
            val good = goodAnswers()
            val invalid = listOf(
                resultBody("Sam", good, listOf(2, 0, 0, 0)),
                resultBody("Sam", good, listOf(-1, 0, 0, 0)),
                resultBody("Sam", listOf(3 to 0) + good.drop(1), listOf(1, 0, 0, 0)),
                resultBody("Sam", good, listOf(null, 0, 0, 0)),
            )
            invalid.forEach { body ->
                assertEquals(HttpStatusCode.BadRequest, postResult(fixture, session, body).status, body)
            }
            assertEquals(0, resultRows().size)
            assertEquals(HttpStatusCode.OK, postResult(fixture, session, resultBody("Sam", good, listOf(1, 0, 0, 1))).status)
        }
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a name of exactly 24 characters is accepted`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val fixture = createQuiz()

        runRoutes {
            val response = postResult(fixture, session(fixture), resultBody("x".repeat(24), goodAnswers()))
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("x".repeat(24), resultRows().single()[QuizResultTable.name])
        }
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a quiz holds at most 200 results`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val fixture = createQuiz()
        transaction(database) {
            QuizResultTable.batchInsert(1..199) {
                this[QuizResultTable.quiz] = fixture.id
                this[QuizResultTable.name] = "Player $it"
                this[QuizResultTable.score] = 0
                this[QuizResultTable.rightCount] = 0
                this[QuizResultTable.answers] = "[]"
                this[QuizResultTable.seen] = true
            }
        }

        runRoutes {
            assertEquals(HttpStatusCode.OK, postResult(fixture, session(fixture), resultBody("Last", goodAnswers())).status)
            assertEquals(200, resultRows().size)
            assertEquals(HttpStatusCode.Gone, postResult(fixture, session(fixture), resultBody("Late", goodAnswers())).status)
            assertEquals(200, resultRows().size)
        }
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `requests per address are limited with a retry hint`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val fixture = createQuiz()

        runRoutes {
            repeat(QuizRequestLimiter.Kind.RESULT.limit) {
                assertEquals(HttpStatusCode.Conflict, postResult(fixture, null, resultBody("Sam", goodAnswers())).status)
            }
            val refused = postResult(fixture, null, resultBody("Sam", goodAnswers()))
            assertEquals(HttpStatusCode.TooManyRequests, refused.status)
            val retryAfter = assertNotNull(refused.headers[HttpHeaders.RetryAfter]).toLong()
            assertTrue(retryAfter in 1..QuizRequestLimiter.WINDOW.inWholeSeconds)

            repeat(QuizRequestLimiter.Kind.BUNDLE.limit) {
                assertEquals(HttpStatusCode.OK, bundle(fixture).status)
            }
            val bundleRefused = bundle(fixture)
            assertEquals(HttpStatusCode.TooManyRequests, bundleRefused.status)
            assertNotNull(bundleRefused.headers[HttpHeaders.RetryAfter])
            assertEquals(null, bundleRefused.headers[QuizPublicRoutes.SESSION_HEADER])
        }
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `cross origin preflight allows the session header and the response exposes it`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val fixture = createQuiz()

        testApplication {
            environment { config = MapApplicationConfig() }
            application {
                configureHTTP()
                install(OpenApi)
                install(ContentNegotiation) { json(AppJson) }
                routing { quizPublicRoutes(service) }
            }
            val origin = "https://friend.example.org"

            listOf(HttpMethod.Get to fixture.bundlePath, HttpMethod.Post to fixture.resultPath).forEach { (method, path) ->
                val preflight = client.options(path) {
                    header(HttpHeaders.Origin, origin)
                    header(HttpHeaders.AccessControlRequestMethod, method.value)
                    header(HttpHeaders.AccessControlRequestHeaders, "authorization,x-quiz-session")
                }
                assertEquals(HttpStatusCode.OK, preflight.status)
                assertNotNull(preflight.headers[HttpHeaders.AccessControlAllowOrigin])
                val allowed = assertNotNull(preflight.headers[HttpHeaders.AccessControlAllowHeaders]).lowercase()
                assertTrue("authorization" in allowed)
                assertTrue("x-quiz-session" in allowed)
            }

            val actual = client.get(fixture.bundlePath) {
                header(HttpHeaders.Origin, origin)
                header(HttpHeaders.Authorization, "Bearer ${fixture.token}")
            }
            assertEquals(HttpStatusCode.OK, actual.status)
            assertNotNull(actual.headers[HttpHeaders.AccessControlAllowOrigin])
            val exposed = assertNotNull(actual.headers[HttpHeaders.AccessControlExposeHeaders]).lowercase()
            assertTrue("x-quiz-session" in exposed)
            assertTrue("retry-after" in exposed)
            assertNotEquals(null, actual.headers[QuizPublicRoutes.SESSION_HEADER])
        }
    }
}
