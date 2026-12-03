package dev.dertyp.services

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class LoginThrottleTest {

    @Test
    fun `backoff starts at one second after five failures, doubles and is capped at fifteen minutes`() {
        assertNull(LoginThrottle.backoffAfter(4))
        assertEquals(1.seconds, LoginThrottle.backoffAfter(5))
        assertEquals(2.seconds, LoginThrottle.backoffAfter(6))
        assertEquals(4.seconds, LoginThrottle.backoffAfter(7))
        assertEquals(512.seconds, LoginThrottle.backoffAfter(14))
        assertEquals(15.minutes, LoginThrottle.backoffAfter(15))
        assertEquals(15.minutes, LoginThrottle.backoffAfter(1_000))
    }

    @Test
    fun `five failures lock the username and address pair for the backoff, case-insensitively`() {
        val throttle = LoginThrottle()
        repeat(5) { assertNull(throttle.tryAcquire("Alice", "10.0.0.1")) }

        val refusal = throttle.tryAcquire("alice", "10.0.0.1")
        assertNotNull(refusal)
        assertTrue(refusal!! <= 1.seconds)

        Thread.sleep(1_100)
        assertNull(throttle.tryAcquire("ALICE", "10.0.0.1"))
        val doubled = throttle.tryAcquire("alice", "10.0.0.1")
        assertNotNull(doubled)
        assertTrue(doubled!! > 1.seconds)
    }

    @Test
    fun `a locked pair does not block the same username from another address or another username from the same address`() {
        val throttle = LoginThrottle()
        repeat(5) { assertNull(throttle.tryAcquire("alice", "10.0.0.1")) }
        assertNotNull(throttle.tryAcquire("alice", "10.0.0.1"))

        assertNull(throttle.tryAcquire("alice", "10.0.0.2"))
        assertNull(throttle.tryAcquire("bob", "10.0.0.1"))
    }

    @Test
    fun `a success resets the pair counter`() {
        val throttle = LoginThrottle()
        repeat(4) { assertNull(throttle.tryAcquire("alice", "10.0.0.1")) }
        throttle.succeeded("alice", "10.0.0.1")

        repeat(4) { assertNull(throttle.tryAcquire("alice", "10.0.0.1")) }
        assertNull(throttle.tryAcquire("alice", "10.0.0.1"))
        assertNotNull(throttle.tryAcquire("alice", "10.0.0.1"))
    }

    @Test
    fun `a hundred failures across addresses refuse the username from every address for the window`() {
        val throttle = LoginThrottle()
        repeat(100) { assertNull(throttle.tryAcquire("Alice", "198.51.100.$it")) }

        listOf("198.51.100.1", "198.51.100.200", "10.0.0.1").forEach { address ->
            val refusal = throttle.tryAcquire("alice", address)
            assertNotNull(refusal)
            assertTrue(refusal!! > 59.minutes && refusal <= 60.minutes)
        }
        assertNull(throttle.tryAcquire("bob", "10.0.0.1"))
    }

    @Test
    fun `attempts refused by a locked pair do not count towards the username cap`() {
        val throttle = LoginThrottle()
        repeat(5) { assertNull(throttle.tryAcquire("alice", "10.0.0.1")) }
        repeat(20) { assertNotNull(throttle.tryAcquire("alice", "10.0.0.1")) }

        repeat(95) { assertNull(throttle.tryAcquire("alice", "198.51.100.$it")) }
        assertNotNull(throttle.tryAcquire("alice", "198.51.100.250"))
    }

    @Test
    fun `successful logins do not count towards the username cap`() {
        val throttle = LoginThrottle()
        repeat(150) {
            assertNull(throttle.tryAcquire("alice", "198.51.100.$it"))
            throttle.succeeded("alice", "198.51.100.$it")
        }
        assertNull(throttle.tryAcquire("alice", "10.0.0.1"))
    }

    @Test
    fun `fifty failures from one address refuse every username from it for the window`() {
        val throttle = LoginThrottle()
        repeat(50) { assertNull(throttle.tryAcquire("user$it", "203.0.113.7")) }

        val refusal = throttle.tryAcquire("someone-else", "203.0.113.7")
        assertNotNull(refusal)
        assertTrue(refusal!! > 9.minutes && refusal <= 10.minutes)
        assertNull(throttle.tryAcquire("someone-else", "203.0.113.8"))
    }

    @Test
    fun `successful logins do not count towards the address limit`() {
        val throttle = LoginThrottle()
        repeat(100) {
            assertNull(throttle.tryAcquire("alice", "203.0.113.7"))
            throttle.succeeded("alice", "203.0.113.7")
        }
        assertNull(throttle.tryAcquire("bob", "203.0.113.7"))
    }
}
