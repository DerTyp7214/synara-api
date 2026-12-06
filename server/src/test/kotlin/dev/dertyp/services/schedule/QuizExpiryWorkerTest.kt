package dev.dertyp.services.schedule

import dev.dertyp.DbDialect
import dev.dertyp.TestDatabase
import dev.dertyp.audio.Transcoder
import dev.dertyp.config.ServerConfig
import dev.dertyp.db.ImageTable
import dev.dertyp.db.QuizResultTable
import dev.dertyp.db.QuizTable
import dev.dertyp.db.ServerSettingTable
import dev.dertyp.db.UserTable
import dev.dertyp.services.AudioAnalysisService
import dev.dertyp.services.ImageService
import dev.dertyp.services.ListeningStatsService
import dev.dertyp.services.ReverseProxyService
import dev.dertyp.services.quiz.QuizBundle
import dev.dertyp.services.quiz.QuizCrypto
import dev.dertyp.services.quiz.QuizService
import dev.dertyp.services.settings.QuizSettings
import dev.dertyp.services.settings.ServerSettingsRegistry
import dev.dertyp.services.settings.ServerSettingsService
import io.ktor.server.config.MapApplicationConfig
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.jdbc.Database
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
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class QuizExpiryWorkerTest {
    @TempDir
    lateinit var directory: File

    private lateinit var database: Database
    private val ownerId = UUID.randomUUID()

    private val quizzes get() = directory.resolve("quizzes")

    private fun setup(dialect: DbDialect) {
        database = TestDatabase.connect(
            dialect, "quiz_expiry_worker_test", ImageTable, UserTable, ServerSettingTable, QuizTable, QuizResultTable
        )
        transaction(database) {
            UserTable.insert {
                it[id] = ownerId
                it[username] = "quiz-owner"
                it[passwordHash] = "hash"
            }
        }
        val config = ServerConfig(
            MapApplicationConfig(
                "audio.custom" to directory.resolve("custom").path,
                "data.images" to directory.resolve("images").path,
                "data.animated-images" to directory.resolve("animated").path,
                "data.quizzes" to quizzes.path,
                "podcasts.library" to directory.resolve("podcasts").path,
                "podcasts.imports" to directory.resolve("imports").path,
            )
        )
        startKoin {
            modules(module {
                single { config }
                single { ServerSettingsService(ServerSettingsRegistry(QuizSettings.all)) }
                single { mockk<ReverseProxyService>() }
                single { mockk<ListeningStatsService>() }
                single { mockk<AudioAnalysisService>(relaxed = true) }
                single { mockk<ImageService>(relaxed = true) }
                single { mockk<Transcoder>(relaxed = true) }
                single { QuizService(get()) }
            })
        }
    }

    @AfterEach
    fun tearDown() {
        stopKoin()
        TestDatabase.cleanUp()
    }

    private fun insertQuiz(expiresAt: Long): String {
        val quizId = QuizCrypto.newId()
        val hex = QuizCrypto.idToHex(quizId)
        val key = QuizCrypto.randomBytes(QuizCrypto.KEY_BYTES)
        QuizBundle.write(quizzes, hex, byteArrayOf(1, 2, 3), key)
        transaction(database) {
            QuizTable.insert {
                it[id] = quizId
                it[user] = ownerId
                it[QuizTable.title] = "Fixture quiz"
                it[displayName] = "Alex"
                it[QuizTable.expiresAt] = expiresAt
                it[questionCount] = 0
                it[clipSeconds] = 12
                it[keyBytes] = key
                it[QuizTable.questions] = "[]"
                it[period] = "{}"
            }
            QuizResultTable.insert {
                it[quiz] = quizId
                it[name] = "Sam"
                it[score] = 10
                it[rightCount] = 1
                it[answers] = "[]"
            }
        }
        return hex
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `an expired quiz loses its file but keeps its row and results`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val now = System.currentTimeMillis()
        val expired = insertQuiz(now - 1000)
        val active = insertQuiz(now + 86_400_000L)

        val result = QuizExpiryWorker().run()

        assertEquals(1, result["expiredBundlesRemoved"])
        assertEquals(0, result["orphanedBundlesRemoved"])
        assertFalse(QuizBundle.file(quizzes, expired).exists())
        assertTrue(QuizBundle.file(quizzes, active).exists())
        transaction(database) {
            assertEquals(2, QuizTable.selectAll().count())
            assertEquals(2, QuizResultTable.selectAll().count())
        }
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `an orphan file older than an hour is deleted and a fresh one is kept`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val known = insertQuiz(System.currentTimeMillis() + 86_400_000L)
        val old = QuizBundle.file(quizzes, "a".repeat(32)).apply { writeBytes(byteArrayOf(1)) }
        val fresh = QuizBundle.file(quizzes, "b".repeat(32)).apply { writeBytes(byteArrayOf(1)) }
        old.setLastModified(System.currentTimeMillis() - 2 * 3_600_000L)

        val result = QuizExpiryWorker().run()

        assertEquals(1, result["orphanedBundlesRemoved"])
        assertEquals(0, result["expiredBundlesRemoved"])
        assertFalse(old.exists())
        assertTrue(fresh.exists())
        assertTrue(QuizBundle.file(quizzes, known).exists())
    }
}
