package dev.dertyp.services.metadata

import dev.dertyp.ApiClient
import dev.dertyp.config.ServerConfig
import dev.dertyp.core.ApplicationScope
import dev.dertyp.core.HttpClientQueueService
import dev.dertyp.credentials.CredentialNames
import dev.dertyp.credentials.ResolvedCredential
import dev.dertyp.services.credentials.CredentialProvider
import dev.dertyp.testing.FakeCredentialProvider
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.config.MapApplicationConfig
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.spyk
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import kotlin.time.Duration.Companion.milliseconds

class LinkResolverServiceTest {
    private lateinit var credentialProvider: FakeCredentialProvider
    private lateinit var queue: HttpClientQueueService
    private lateinit var service: LinkResolverService
    private val apiKeys = mutableListOf<String?>()
    private val requests = mutableListOf<String>()

    @BeforeEach
    fun setup() {
        credentialProvider = FakeCredentialProvider()
        startKoinWith()
        val engine = MockEngine { request ->
            apiKeys += request.headers["X-API-Key"]
            requests += "${request.url.protocol.name}://${request.url.host}:${request.url.port}${request.url.encodedPath}"
            val body = if (request.url.encodedPath.endsWith("/resolve")) {
                """{"links": {"tidal": "https://tidal.com/track/1"}}"""
            } else {
                """{"urlHosts": ["tidal.com"]}"""
            }
            respond(
                content = body,
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
            )
        }
        mockkObject(ApiClient)
        every { ApiClient.instance } returns HttpClient(engine) { install(ContentNegotiation) { json(ApplicationScope.json) } }
        queue = spyk(HttpClientQueueService())
        runBlocking { queue.startService() }
        every { ApiClient.queueInstance } returns queue
        service = LinkResolverService()
    }

    private fun startKoinWith(vararg properties: Pair<String, String>) {
        startKoin {
            modules(module {
                single<CredentialProvider> { credentialProvider }
                single { ServerConfig(MapApplicationConfig(*properties)) }
            })
        }
    }

    @AfterEach
    fun tearDown() {
        runBlocking { queue.stopService() }
        stopKoin()
        unmockkAll()
    }

    @Test
    fun `disabled without a credential and sends no request`() = runBlocking {
        assertFalse(service.enabled)
        assertTrue(service.batchResolve(emptyList(), isrc = "USUM71900764").isEmpty())
        assertTrue(apiKeys.isEmpty())
    }

    @Test
    fun `resolves with the api key from the credential provider`() = runBlocking {
        credentialProvider.put(ResolvedCredential.ApiKey(CredentialNames.LINKRESOLVER_API, "resolver-key"))

        assertTrue(service.enabled)
        val links = service.batchResolve(emptyList(), isrc = "USUM71900764")

        assertEquals(listOf("https://tidal.com/track/1"), links)
        assertEquals(listOf<String?>("resolver-key"), apiKeys)
    }

    @Test
    fun `sends its requests to the configured address`() = runBlocking {
        credentialProvider.put(ResolvedCredential.ApiKey(CredentialNames.LINKRESOLVER_API, "resolver-key"))
        stopKoin()
        startKoinWith("linkresolver.url" to "http://resolver.local:8080/base/")
        val custom = LinkResolverService()

        val links = custom.resolvePlatformLinks("https://tidal.com/album/1")

        assertEquals(listOf("https://tidal.com/track/1"), links)
        assertEquals(
            listOf("http://resolver.local:8080/base/supported", "http://resolver.local:8080/base/resolve"),
            requests
        )
        verify { queue.setMinInterval("resolver.local", 10.milliseconds) }
    }

    @Test
    fun `uses linkresolver synara audio by default`() = runBlocking {
        credentialProvider.put(ResolvedCredential.ApiKey(CredentialNames.LINKRESOLVER_API, "resolver-key"))

        service.batchResolve(emptyList(), isrc = "USUM71900764")

        assertEquals(listOf("https://linkresolver.synara.audio:443/resolve"), requests)
        verify { queue.setMinInterval("linkresolver.synara.audio", 10.milliseconds) }
    }
}
