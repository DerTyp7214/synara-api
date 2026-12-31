package dev.dertyp.services

import org.junit.jupiter.api.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

class RequestLimiterTest {
    @Test
    fun `requests above the limit are refused until the window ends`() {
        val limiter = RequestLimiter(limit = 3, window = 10.minutes)
        repeat(3) { assertNull(limiter.tryAcquire("203.0.113.7")) }
        repeat(2) {
            val wait = assertNotNull(limiter.tryAcquire("203.0.113.7"))
            assertTrue(wait in 1.seconds..10.minutes)
        }
    }

    @Test
    fun `every address has its own window`() {
        val limiter = RequestLimiter(limit = 1, window = 10.minutes)
        assertNull(limiter.tryAcquire("203.0.113.7"))
        assertNotNull(limiter.tryAcquire("203.0.113.7"))
        assertNull(limiter.tryAcquire("203.0.113.8"))
    }

    @Test
    fun `IPv6 clients share the window of their 64 bit network`() {
        val limiter = RequestLimiter(limit = 1, window = 10.minutes)
        assertNull(limiter.tryAcquire("2001:db8:0:1::1"))
        assertNotNull(limiter.tryAcquire("2001:db8:0:1:ffff:ffff:ffff:ffff"))
        assertNotNull(limiter.tryAcquire("2001:0DB8:0:1:0:0:0:2"))
        assertNull(limiter.tryAcquire("2001:db8:0:2::1"))
    }

    @Test
    fun `a mapped IPv4 address counts as the IPv4 address`() {
        val limiter = RequestLimiter(limit = 1, window = 10.minutes)
        assertNull(limiter.tryAcquire("::ffff:203.0.113.7"))
        assertNotNull(limiter.tryAcquire("203.0.113.7"))
        assertNull(limiter.tryAcquire("::ffff:203.0.113.8"))
    }

    @Test
    fun `text that is no address counts as it is`() {
        val limiter = RequestLimiter(limit = 1, window = 10.minutes)
        assertNull(limiter.tryAcquire("localhost"))
        assertNotNull(limiter.tryAcquire("localhost"))
        assertNull(limiter.tryAcquire("unknown"))
    }

    @Test
    fun `a window that has ended starts again`() {
        val limiter = RequestLimiter(limit = 1, window = 1.nanoseconds)
        repeat(5) { assertNull(limiter.tryAcquire("203.0.113.7")) }
    }
}
