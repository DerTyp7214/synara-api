package dev.dertyp.services.quiz

import com.github.benmanes.caffeine.cache.Cache
import com.github.benmanes.caffeine.cache.Caffeine
import dev.dertyp.data.QuizQuestionType
import kotlinx.serialization.Serializable
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

@Serializable
data class StoredQuizQuestion(
    val type: QuizQuestionType,
    val prompt: String,
    val variants: List<StoredQuizVariant>,
)

@Serializable
data class StoredQuizVariant(val options: List<String>, val correct: Int)

@Serializable
data class QuizResultRequest(val name: String, val answers: List<QuizResultAnswer>)

@Serializable
data class QuizResultAnswer(val variant: Int, val option: Int, val ms: Int)

@Serializable
data class QuizResultResponse(val score: Int, val rightCount: Int, val points: List<Int>)

class QuizPlayable(
    val id: UUID,
    val clipSeconds: Int,
    val questions: List<StoredQuizQuestion>,
)

class QuizBundleAccess(val file: File, val sessionId: String)

sealed interface QuizSubmitOutcome {
    data class Accepted(val response: QuizResultResponse) : QuizSubmitOutcome
    data object Malformed : QuizSubmitOutcome
    data object SessionInvalid : QuizSubmitOutcome
    data object TooFast : QuizSubmitOutcome
    data object Full : QuizSubmitOutcome
}

class QuizSessions {
    data class Session(val quizId: UUID, val startedAtMs: Long)

    private val sessions: Cache<String, Session> = Caffeine.newBuilder()
        .expireAfterWrite(LIFETIME.inWholeMilliseconds, TimeUnit.MILLISECONDS)
        .maximumSize(MAX_ENTRIES)
        .build()

    fun start(quizId: UUID, nowMs: Long): String {
        val id = QuizCrypto.base64Url(QuizCrypto.randomBytes(QuizCrypto.SESSION_BYTES))
        sessions.put(id, Session(quizId, nowMs))
        return id
    }

    fun consume(sessionId: String?, quizId: UUID, nowMs: Long): Session? {
        if (sessionId.isNullOrEmpty()) return null
        val session = sessions.getIfPresent(sessionId) ?: return null
        if (session.quizId != quizId) return null
        if (!sessions.asMap().remove(sessionId, session)) return null
        return session.takeIf { nowMs - it.startedAtMs <= LIFETIME.inWholeMilliseconds }
    }

    companion object {
        val LIFETIME = 30.minutes
        private const val MAX_ENTRIES = 100_000L
    }
}

class QuizRequestLimiter {
    enum class Kind(val limit: Int) {
        BUNDLE(30),
        RESULT(10),
    }

    private data class Key(val kind: Kind, val clientAddress: String)

    private data class Window(val start: TimeSource.Monotonic.ValueTimeMark, val count: Int)

    private val windows: Cache<Key, Window> = Caffeine.newBuilder()
        .expireAfterWrite(WINDOW.inWholeMilliseconds, TimeUnit.MILLISECONDS)
        .maximumSize(MAX_ENTRIES)
        .build()

    fun tryAcquire(kind: Kind, clientAddress: String): Duration? {
        var refusal: Duration? = null
        windows.asMap().compute(Key(kind, clientAddress)) { _, current ->
            val window = current?.takeIf { it.start.elapsedNow() < WINDOW } ?: Window(TimeSource.Monotonic.markNow(), 0)
            if (window.count >= kind.limit) {
                refusal = (WINDOW - window.start.elapsedNow()).coerceAtLeast(1.seconds)
                window
            } else {
                window.copy(count = window.count + 1)
            }
        }
        return refusal
    }

    companion object {
        val WINDOW = 10.minutes
        private const val MAX_ENTRIES = 100_000L
    }
}
