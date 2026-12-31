package dev.dertyp.services

import com.github.benmanes.caffeine.cache.Cache
import com.github.benmanes.caffeine.cache.Caffeine
import dev.dertyp.proxy.IpLiteral
import java.net.Inet6Address
import java.util.HexFormat
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

class RequestLimiter(private val limit: Int, private val window: Duration) {
    private data class Window(val start: TimeSource.Monotonic.ValueTimeMark, val count: Int)

    private val windows: Cache<String, Window> = Caffeine.newBuilder()
        .expireAfterWrite(window.inWholeMilliseconds, TimeUnit.MILLISECONDS)
        .maximumSize(MAX_ENTRIES)
        .build()

    fun tryAcquire(clientAddress: String): Duration? {
        var refusal: Duration? = null
        windows.asMap().compute(keyOf(clientAddress)) { _, stored ->
            val current = stored?.takeIf { it.start.elapsedNow() < window } ?: Window(TimeSource.Monotonic.markNow(), 0)
            if (current.count >= limit) {
                refusal = (window - current.start.elapsedNow()).coerceAtLeast(1.seconds)
                current
            } else {
                current.copy(count = current.count + 1)
            }
        }
        return refusal
    }

    private fun keyOf(clientAddress: String): String = when (val address = IpLiteral.parsePeer(clientAddress)) {
        null -> clientAddress
        is Inet6Address -> HexFormat.of().formatHex(address.address, 0, IPV6_NETWORK_BYTES)
        else -> address.hostAddress
    }

    private companion object {
        const val IPV6_NETWORK_BYTES = 8
        const val MAX_ENTRIES = 100_000L
    }
}
