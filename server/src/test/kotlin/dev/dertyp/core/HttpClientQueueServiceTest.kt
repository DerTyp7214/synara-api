package dev.dertyp.core

import dev.dertyp.ApiClient
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.http.toHttpDate
import io.ktor.serialization.kotlinx.json.json
import io.ktor.util.date.GMTDate
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.*
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

class HttpClientQueueServiceTest {

    private lateinit var mockEngine: MockEngine
    private lateinit var mockHttpClient: HttpClient
    private lateinit var queueService: HttpClientQueueService

    @BeforeEach
    fun setup() = runBlocking {
        mockEngine = MockEngine { _ ->
            delay(100.milliseconds)
            respond(
                content = "OK",
                status = HttpStatusCode.OK,
                headers = headersOf("Content-Type", ContentType.Text.Plain.toString())
            )
        }

        mockHttpClient = HttpClient(mockEngine) {
            install(ContentNegotiation) {
                json(ApplicationScope.json)
            }
        }

        mockkObject(ApiClient)
        every { ApiClient.instance } returns mockHttpClient

        queueService = HttpClientQueueService()
        queueService.startService()
    }

    @AfterEach
    fun tearDown() = runBlocking {
        queueService.stopService()
        unmockkAll()
    }

    @Test
    fun `should process high priority requests before normal and low`() = runBlocking {
        val results = CopyOnWriteArrayList<String>()
        val host = "https://example.com"

        val jobs = mutableListOf<Job>()

        jobs.add(launch {
            queueService.enqueue("$host/first", HttpClientPriority.NORMAL)
            results.add("first")
        })

        delay(50.milliseconds)

        jobs.add(launch {
            queueService.enqueue("$host/low", HttpClientPriority.LOW)
            results.add("low")
        })
        jobs.add(launch {
            queueService.enqueue("$host/high", HttpClientPriority.HIGH)
            results.add("high")
        })
        jobs.add(launch {
            queueService.enqueue("$host/normal", HttpClientPriority.NORMAL)
            results.add("normal")
        })

        withTimeout(10.seconds) {
            jobs.joinAll()
        }

        assertEquals(listOf("first", "high", "normal", "low"), results)
    }

    @Test
    fun `should process requests in FIFO order for same priority`() = runBlocking {
        val results = CopyOnWriteArrayList<String>()
        val host = "https://example.com"

        val jobs = mutableListOf<Job>()

        jobs.add(launch {
            queueService.enqueue("$host/first", HttpClientPriority.NORMAL)
            results.add("first")
        })

        delay(50.milliseconds)

        jobs.add(launch {
            queueService.enqueue("$host/second", HttpClientPriority.NORMAL)
            results.add("second")
        })
        jobs.add(launch {
            queueService.enqueue("$host/third", HttpClientPriority.NORMAL)
            results.add("third")
        })

        withTimeout(10.seconds) {
            jobs.joinAll()
        }

        assertEquals(listOf("first", "second", "third"), results)
    }

    @Test
    fun `enqueue after stop fails with an illegal state instead of a cancellation`() = runBlocking {
        queueService.stopService()

        val error = assertThrows<IllegalStateException> {
            runBlocking { queueService.enqueue("https://example.com/stopped") }
        }

        assertFalse(error is CancellationException)
        assertEquals("HTTP queue stopped", error.message)
        assertTrue(isActive)
    }

    @Test
    fun `a 429 is retried after the seconds given in Retry-After`(): Unit = runBlocking {
        assertRetryWaits(headersOf(HttpHeaders.RetryAfter, "1"), 1.seconds)
    }

    @Test
    fun `a 429 is retried after the date given in Retry-After`(): Unit = runBlocking {
        val at = GMTDate(System.currentTimeMillis() + 2.seconds.inWholeMilliseconds).toHttpDate()
        assertRetryWaits(headersOf(HttpHeaders.RetryAfter, at), 1.seconds)
    }

    @Test
    fun `setMinInterval spaces requests to its host`(): Unit = runBlocking {
        queueService.setMinInterval("paced.example.com", 1.seconds)

        val started = TimeSource.Monotonic.markNow()
        repeat(3) { queueService.enqueue("https://paced.example.com/$it") }

        assertTrue(started.elapsedNow() >= 2.seconds)
    }

    @Test
    fun `a caller cancelled while pacing does not strand the request it took from the queue`(): Unit = runBlocking {
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        every { ApiClient.instance } returns HttpClient(MockEngine { request ->
            if (request.url.encodedPath == "/first") {
                firstStarted.complete(Unit)
                releaseFirst.await()
            }
            respond("OK", HttpStatusCode.OK)
        })
        queueService.setMinInterval("cancel.example.com", 1.seconds)

        val first = launch { queueService.enqueue("https://cancel.example.com/first") }
        firstStarted.await()

        // Queued behind the running request: a NORMAL one whose caller is cancelled later,
        // and a HIGH one that is next in line.
        val cancelled = launch { queueService.enqueue("https://cancel.example.com/cancelled") }
        yield()
        val high = async { queueService.enqueue("https://cancel.example.com/high", HttpClientPriority.HIGH) }
        yield()

        releaseFirst.complete(Unit)
        first.join()
        // The next request waits for the 1 s host interval; cancel the other caller meanwhile.
        delay(300.milliseconds)
        cancelled.cancelAndJoin()

        val response = withTimeoutOrNull(5.seconds) { high.await() }
        high.cancel()
        assertEquals(HttpStatusCode.OK, response?.status, "HIGH request was never completed")
    }

    @Test
    fun `a request whose caller was cancelled before its turn is never sent`(): Unit = runBlocking {
        val releaseFirst = CompletableDeferred<Unit>()
        val firstStarted = CompletableDeferred<Unit>()
        val paths = CopyOnWriteArrayList<String>()
        every { ApiClient.instance } returns HttpClient(MockEngine { request ->
            paths += request.url.encodedPath
            if (request.url.encodedPath == "/first") {
                firstStarted.complete(Unit)
                releaseFirst.await()
            }
            respond("OK", HttpStatusCode.OK)
        })

        val first = async { queueService.enqueue("https://skip.example.com/first") }
        firstStarted.await()
        val abandoned = launch { queueService.enqueue("https://skip.example.com/abandoned") }
        val kept = async { queueService.enqueue("https://skip.example.com/kept") }
        yield()
        abandoned.cancelAndJoin()
        releaseFirst.complete(Unit)

        withTimeout(5.seconds) {
            assertEquals(HttpStatusCode.OK, first.await().status)
            assertEquals(HttpStatusCode.OK, kept.await().status)
        }
        assertEquals(listOf("/first", "/kept"), paths)
    }

    @Test
    fun `cancelling the caller of a running request lets the next request through`(): Unit = runBlocking {
        val slowStarted = CompletableDeferred<Unit>()
        every { ApiClient.instance } returns HttpClient(MockEngine { request ->
            if (request.url.encodedPath == "/slow") {
                slowStarted.complete(Unit)
                awaitCancellation()
            }
            respond("OK", HttpStatusCode.OK)
        })

        val slow = launch { queueService.enqueue("https://abort.example.com/slow") }
        slowStarted.await()
        val next = async { queueService.enqueue("https://abort.example.com/next") }
        yield()
        slow.cancelAndJoin()

        val response = withTimeoutOrNull(5.seconds) { next.await() }
        next.cancel()
        assertEquals(HttpStatusCode.OK, response?.status)
    }

    @Test
    fun `stopping fails requests that are still queued`(): Unit = runBlocking {
        val firstStarted = CompletableDeferred<Unit>()
        every { ApiClient.instance } returns HttpClient(MockEngine { request ->
            if (request.url.encodedPath == "/first") {
                firstStarted.complete(Unit)
                awaitCancellation()
            }
            respond("OK", HttpStatusCode.OK)
        })

        val first = async { runCatching { queueService.enqueue("https://stop.example.com/first") } }
        firstStarted.await()
        val queued = async { runCatching { queueService.enqueue("https://stop.example.com/queued") } }
        yield()
        queueService.stopService()

        withTimeout(5.seconds) {
            for (result in listOf(first.await(), queued.await())) {
                val error = result.exceptionOrNull()
                assertTrue(error is IllegalStateException, "expected the stopped error, got $error")
                assertEquals("HTTP queue stopped", error?.message)
            }
        }
    }

    @Test
    fun `consecutive 503s grow the host pause and a success resets it`(): Unit = runBlocking {
        queueService.setMinInterval("busy.example.com", 1.milliseconds)
        queueService.setBackoff(200.milliseconds, 5.seconds)
        val times = CopyOnWriteArrayList<Long>()
        val calls = AtomicInteger()
        val start = TimeSource.Monotonic.markNow()
        every { ApiClient.instance } returns HttpClient(MockEngine { _ ->
            times += start.elapsedNow().inWholeMilliseconds
            when (calls.getAndIncrement()) {
                0, 1, 2 -> respond("", HttpStatusCode.ServiceUnavailable)
                else -> respond("OK", HttpStatusCode.OK)
            }
        })

        repeat(5) { queueService.enqueue("https://busy.example.com/$it") }

        // gaps: 200 ms, 400 ms after the first two 503s, 800 ms after the third.
        val gaps = times.zipWithNext { a, b -> b - a }
        assertTrue(gaps[0] in 200..350, "gaps $gaps")
        assertTrue(gaps[1] in 400..550, "gaps $gaps")
        assertTrue(gaps[2] in 800..950, "gaps $gaps")
        // The 200 after the 503s reset the pause.
        assertTrue(gaps[3] < 150, "gaps $gaps")
    }

    @Test
    fun `Retry-After is honoured exactly and does not grow the pause`(): Unit = runBlocking {
        queueService.setMinInterval("after.example.com", 1.milliseconds)
        queueService.setBackoff(2.seconds, 10.seconds)
        every { ApiClient.instance } returns HttpClient(MockEngine { _ ->
            respond("", HttpStatusCode.ServiceUnavailable, headersOf(HttpHeaders.RetryAfter, "1"))
        })

        queueService.enqueue("https://after.example.com/a")
        repeat(2) {
            val started = TimeSource.Monotonic.markNow()
            queueService.enqueue("https://after.example.com/next$it")
            val elapsed = started.elapsedNow()
            assertTrue(elapsed >= 1.seconds && elapsed < 1500.milliseconds, "elapsed $elapsed")
        }
    }

    @Test
    fun `the pause without Retry-After is capped at the maximum`(): Unit = runBlocking {
        queueService.setMinInterval("cap.example.com", 1.milliseconds)
        queueService.setBackoff(100.milliseconds, 150.milliseconds)
        every { ApiClient.instance } returns HttpClient(MockEngine { _ ->
            respond("", HttpStatusCode.ServiceUnavailable)
        })

        // pauses 100 ms, 150 ms (200 capped), 150 ms (400 capped)
        queueService.enqueue("https://cap.example.com/a")
        queueService.enqueue("https://cap.example.com/b")
        queueService.enqueue("https://cap.example.com/c")
        val started = TimeSource.Monotonic.markNow()
        queueService.enqueue("https://cap.example.com/d")

        assertTrue(started.elapsedNow() < 300.milliseconds)
    }

    @Test
    fun `a long Retry-After is honoured beyond the maximum`(): Unit = runBlocking {
        queueService.setMinInterval("long.example.com", 1.milliseconds)
        queueService.setBackoff(100.milliseconds, 200.milliseconds)
        val calls = AtomicInteger()
        every { ApiClient.instance } returns HttpClient(MockEngine { _ ->
            if (calls.getAndIncrement() == 0) respond("", HttpStatusCode.ServiceUnavailable, headersOf(HttpHeaders.RetryAfter, "1"))
            else respond("OK", HttpStatusCode.OK)
        })

        queueService.enqueue("https://long.example.com/a")
        val started = TimeSource.Monotonic.markNow()
        queueService.enqueue("https://long.example.com/b")

        assertTrue(started.elapsedNow() >= 900.milliseconds)
    }

    @Test
    fun `a host backoff does not delay other hosts`(): Unit = runBlocking {
        queueService.setBackoff(2.seconds, 5.seconds)
        every { ApiClient.instance } returns HttpClient(MockEngine { request ->
            if (request.url.host == "down.example.com") respond("", HttpStatusCode.ServiceUnavailable)
            else respond("OK", HttpStatusCode.OK)
        })

        queueService.enqueue("https://down.example.com/a")
        val started = TimeSource.Monotonic.markNow()
        queueService.enqueue("https://up.example.com/a")
        queueService.enqueue("https://up.example.com/b")

        assertTrue(started.elapsedNow() < 1.seconds)
    }

    private suspend fun assertRetryWaits(limited: Headers, atLeast: Duration) {
        val calls = AtomicInteger()
        every { ApiClient.instance } returns HttpClient(MockEngine { _ ->
            if (calls.getAndIncrement() == 0) respond("", HttpStatusCode.TooManyRequests, limited)
            else respond("OK", HttpStatusCode.OK)
        })

        val started = TimeSource.Monotonic.markNow()
        val response = queueService.enqueue("https://limited.example.com/a")

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(2, calls.get())
        assertTrue(started.elapsedNow() >= atLeast)
    }
}
