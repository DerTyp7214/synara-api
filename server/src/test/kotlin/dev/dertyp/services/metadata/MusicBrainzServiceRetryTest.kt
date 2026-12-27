package dev.dertyp.services.metadata

import dev.dertyp.ApiClient
import dev.dertyp.core.ApplicationScope
import dev.dertyp.core.HttpClientQueueService
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandler
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

class MusicBrainzServiceRetryTest {

    private lateinit var service: MusicBrainzService
    private var queueService: HttpClientQueueService? = null
    private val requests = mutableListOf<Url>()

    @BeforeEach
    fun setup() {
        requests.clear()
        mockkObject(ApiClient)
        service = MusicBrainzService()
    }

    @AfterEach
    fun tearDown() {
        runBlocking { queueService?.stopService() }
        queueService = null
        unmockkAll()
    }

    private suspend fun useEngine(handler: MockRequestHandler) {
        val engine = MockEngine { request ->
            requests += request.url
            handler(this, request)
        }
        every { ApiClient.instance } returns HttpClient(engine) {
            install(ContentNegotiation) { json(ApplicationScope.json) }
        }
        val queue = HttpClientQueueService()
        queue.startService()
        queue.setBackoff(20.milliseconds, 200.milliseconds)
        queue.setMinInterval("musicbrainz.org", 1.milliseconds)
        queueService = queue
        every { ApiClient.queueInstance } returns queue
    }

    @Test
    fun `a not found lookup returns null without retrying`() = runBlocking {
        useEngine {
            respond(
                content = """{"error": "Not Found"}""",
                status = HttpStatusCode.NotFound,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }

        assertNull(service.fetchArtistById(UUID.randomUUID()))
        assertEquals(1, requests.size)
    }

    @Test
    fun `a client error returns an empty list without retrying`() = runBlocking {
        useEngine { respondError(HttpStatusCode.BadRequest) }

        assertEquals(emptyList<Any>(), service.fetchReleaseGroups(UUID.randomUUID()))
        assertEquals(1, requests.size)
    }

    @Test
    fun `service unavailable is retried and then gives up`() = runBlocking {
        useEngine { respondError(HttpStatusCode.ServiceUnavailable) }

        assertNull(service.fetchReleaseById(UUID.randomUUID()))
        assertEquals(6, requests.size)
    }

    @Test
    fun `service unavailable is retried until the lookup succeeds`() = runBlocking {
        val artistId = UUID.randomUUID()
        useEngine {
            if (requests.size == 1) respondError(HttpStatusCode.ServiceUnavailable)
            else respond(
                content = """{"id": "$artistId", "name": "Artist"}""",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }

        val artist = service.fetchArtistById(artistId)

        assertEquals(artistId, artist?.id)
        assertEquals("Artist", artist?.name)
        assertEquals(2, requests.size)
    }

    @Test
    fun `a missing recording is reported as not found`(): Unit = runBlocking {
        useEngine {
            respond(
                content = """{"error": "Not Found"}""",
                status = HttpStatusCode.NotFound,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }

        assertEquals(RecordingLookup.NotFound, service.lookupRecordingById(UUID.randomUUID()))
        assertEquals(1, requests.size)
    }

    @Test
    fun `a recording lookup that keeps failing is reported as unavailable`(): Unit = runBlocking {
        useEngine { respondError(HttpStatusCode.ServiceUnavailable) }

        assertEquals(RecordingLookup.Unavailable, service.lookupRecordingById(UUID.randomUUID()))
        assertEquals(6, requests.size)
    }

    @Test
    fun `a found recording is returned by both lookups`(): Unit = runBlocking {
        val recordingId = UUID.randomUUID()
        useEngine {
            respond(
                content = """{"id": "$recordingId", "title": "Recording"}""",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }

        val lookup = service.lookupRecordingById(recordingId)
        assertEquals(recordingId, (lookup as RecordingLookup.Found).recording.id)
        assertEquals("Recording", service.fetchRecordingById(recordingId)?.title)
    }

    @Test
    fun `a 503 pauses the whole host so retries wait for it`(): Unit = runBlocking {
        useEngine { respondError(HttpStatusCode.ServiceUnavailable) }
        queueService!!.setBackoff(100.milliseconds, 400.milliseconds)
        val started = TimeSource.Monotonic.markNow()

        assertNull(service.fetchReleaseById(UUID.randomUUID()))

        // 6 attempts, pauses after the first five: 100, 200, 400, 400, 400 ms.
        assertEquals(6, requests.size)
        assertTrue(started.elapsedNow() >= 1500.milliseconds, "retries did not wait for the host pause")
    }
}
