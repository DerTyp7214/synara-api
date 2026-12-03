package dev.dertyp.services

import com.github.benmanes.caffeine.cache.Cache
import com.github.benmanes.caffeine.cache.Caffeine
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

class LoginThrottle {
    private data class PairKey(val username: String, val clientAddress: String)

    private data class PairState(val failures: Int, val blockedUntil: TimeSource.Monotonic.ValueTimeMark?)

    private data class FailureWindow(val start: TimeSource.Monotonic.ValueTimeMark, val failures: Int)

    private val pairs: Cache<PairKey, PairState> = Caffeine.newBuilder()
        .expireAfterWrite(PAIR_STATE_LIFETIME.inWholeMilliseconds, TimeUnit.MILLISECONDS)
        .maximumSize(MAX_ENTRIES)
        .build()

    private val usernames: Cache<String, FailureWindow> = Caffeine.newBuilder()
        .expireAfterWrite(USERNAME_WINDOW.inWholeMilliseconds, TimeUnit.MILLISECONDS)
        .maximumSize(MAX_ENTRIES)
        .build()

    private val addresses: Cache<String, FailureWindow> = Caffeine.newBuilder()
        .expireAfterWrite(ADDRESS_WINDOW.inWholeMilliseconds, TimeUnit.MILLISECONDS)
        .maximumSize(MAX_ENTRIES)
        .build()

    fun tryAcquire(username: String, clientAddress: String): Duration? {
        val usernameKey = usernameKey(username)
        val pairKey = PairKey(usernameKey, clientAddress)

        addresses.getIfPresent(clientAddress)
            ?.let { windowRefusal(it, ADDRESS_FAILURE_LIMIT, ADDRESS_WINDOW) }
            ?.let { return it }

        var refusal: Duration? = null
        var countedWindow: TimeSource.Monotonic.ValueTimeMark? = null
        usernames.asMap().compute(usernameKey) { _, current ->
            val window = current?.takeIf { it.start.elapsedNow() < USERNAME_WINDOW }
                ?: FailureWindow(TimeSource.Monotonic.markNow(), 0)
            refusal = windowRefusal(window, USERNAME_FAILURE_LIMIT, USERNAME_WINDOW)
            if (refusal != null) {
                window
            } else {
                countedWindow = window.start
                window.copy(failures = window.failures + 1)
            }
        }
        refusal?.let { return it }

        pairs.asMap().compute(pairKey) { _, current ->
            val state = current ?: PairState(0, null)
            val blockedUntil = state.blockedUntil
            if (blockedUntil != null && !blockedUntil.hasPassedNow()) {
                refusal = (-blockedUntil.elapsedNow()).coerceAtLeast(1.seconds)
                state
            } else {
                val failures = state.failures + 1
                PairState(failures, backoffAfter(failures)?.let { TimeSource.Monotonic.markNow() + it })
            }
        }
        refusal?.let { refused ->
            usernames.asMap().computeIfPresent(usernameKey) { _, window ->
                if (window.start == countedWindow) window.copy(failures = (window.failures - 1).coerceAtLeast(0)) else window
            }
            return refused
        }

        addresses.asMap().compute(clientAddress) { _, current ->
            val window = current?.takeIf { it.start.elapsedNow() < ADDRESS_WINDOW }
                ?: FailureWindow(TimeSource.Monotonic.markNow(), 0)
            window.copy(failures = window.failures + 1)
        }
        return null
    }

    fun succeeded(username: String, clientAddress: String) {
        val usernameKey = usernameKey(username)
        pairs.invalidate(PairKey(usernameKey, clientAddress))
        usernames.asMap().computeIfPresent(usernameKey) { _, window ->
            window.copy(failures = (window.failures - 1).coerceAtLeast(0))
        }
        addresses.asMap().computeIfPresent(clientAddress) { _, window ->
            window.copy(failures = (window.failures - 1).coerceAtLeast(0))
        }
    }

    private fun windowRefusal(window: FailureWindow, limit: Int, length: Duration): Duration? =
        window.takeIf { it.failures >= limit }
            ?.let { length - it.start.elapsedNow() }
            ?.takeIf { it.isPositive() }
            ?.coerceAtLeast(1.seconds)

    private fun usernameKey(username: String): String = username.lowercase(Locale.ROOT)

    companion object {
        const val PAIR_FAILURE_LIMIT = 5
        val INITIAL_BACKOFF = 1.seconds
        val MAX_BACKOFF = 15.minutes
        private val PAIR_STATE_LIFETIME = 1.hours

        const val USERNAME_FAILURE_LIMIT = 100
        val USERNAME_WINDOW = 1.hours

        const val ADDRESS_FAILURE_LIMIT = 50
        val ADDRESS_WINDOW = 10.minutes

        private const val MAX_ENTRIES = 100_000L

        fun backoffAfter(failures: Int): Duration? {
            if (failures < PAIR_FAILURE_LIMIT) return null
            val doublings = failures - PAIR_FAILURE_LIMIT
            if (doublings >= 20) return MAX_BACKOFF
            return (INITIAL_BACKOFF * (1 shl doublings)).coerceAtMost(MAX_BACKOFF)
        }
    }
}
