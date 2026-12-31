package dev.dertyp.services.oidc

import org.junit.jupiter.api.Test
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.minutes

class OneTimeStoreTest {
    private val clock = MovableClock()

    @Test
    fun `an entry is taken once and expires`() {
        val store = OneTimeStore<String>(5.minutes, clock)
        val key = store.put("a")
        assertEquals("a", store.take(key))
        assertNull(store.take(key))
        assertNull(store.take("unknown"))

        val late = store.put("b")
        clock.advance(Duration.ofSeconds(301))
        assertNull(store.take(late))
    }

    @Test
    fun `a new entry replaces only the older one of the same owner`() {
        val store = OneTimeStorePerOwner<String, Int>(5.minutes, clock)
        val other = store.put("bob", 0)
        val keys = List(3) { store.put("alice", it) }
        assertEquals(listOf(null, null, 2), keys.map(store::take))
        assertNull(store.take(keys.last()))
        assertEquals(0, store.take(other))
        assertEquals(3, store.take(store.put("alice", 3)))
    }
}
