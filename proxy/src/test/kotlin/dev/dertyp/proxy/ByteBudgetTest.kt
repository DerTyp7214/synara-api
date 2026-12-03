package dev.dertyp.proxy

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class ByteBudgetTest {

    @Test
    fun `acquiring beyond the limit waits until bytes are released`(): Unit = runBlocking {
        val budget = ByteBudget(10)
        assertTrue(budget.acquire(6))
        assertTrue(budget.acquire(4))

        val waiting = async(start = CoroutineStart.UNDISPATCHED) { budget.acquire(3) }
        repeat(10) { yield() }
        assertFalse(waiting.isCompleted)

        budget.release(2)
        repeat(10) { yield() }
        assertFalse(waiting.isCompleted)

        budget.release(1)
        assertTrue(withTimeout(5.seconds) { waiting.await() })
    }

    @Test
    fun `a single piece larger than the limit passes once nothing else is queued`(): Unit = runBlocking {
        val budget = ByteBudget(10)
        assertTrue(budget.acquire(25))

        val waiting = async(start = CoroutineStart.UNDISPATCHED) { budget.acquire(1) }
        repeat(10) { yield() }
        assertFalse(waiting.isCompleted)

        budget.release(25)
        assertTrue(withTimeout(5.seconds) { waiting.await() })
        assertTrue(budget.acquire(9))
    }

    @Test
    fun `closing releases a waiting reader with false`(): Unit = runBlocking {
        val budget = ByteBudget(10)
        assertTrue(budget.acquire(10))
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { budget.acquire(1) }
        repeat(10) { yield() }
        assertFalse(waiting.isCompleted)

        budget.close()
        assertFalse(withTimeout(5.seconds) { waiting.await() })
        assertFalse(budget.acquire(1))
        budget.release(10)
        assertFalse(budget.acquire(1))
    }
}
