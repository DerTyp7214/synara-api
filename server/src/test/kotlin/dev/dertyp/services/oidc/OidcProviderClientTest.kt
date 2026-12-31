package dev.dertyp.services.oidc

import dev.dertyp.config.ServerConfig
import dev.dertyp.core.HttpClientFactory
import dev.dertyp.core.Pkce
import io.ktor.http.Url
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.net.ServerSocket
import java.time.Duration
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

@Timeout(60)
class OidcProviderClientTest {
    private val clock = MovableClock()
    private val provider = FakeOidcProvider(clock)
    private val httpClientFactory = HttpClientFactory()
    private val verifier = Pkce.randomToken()

    @AfterEach
    fun tearDown(): Unit = runBlocking {
        httpClientFactory.stopService()
        provider.close()
    }

    private fun client(config: ServerConfig = provider.config()) = OidcProviderClient(config, httpClientFactory, clock)

    private suspend fun OidcProviderClient.authorize(): String =
        authorizationUrl(CALLBACK, "state", "nonce", Pkce.challenge(verifier))

    private suspend fun OidcProviderClient.redeem(): RecordedRequest {
        val code = provider.approve(authorize())["code"]!!
        val tokens = redeem(CALLBACK, code, verifier)
        assertEquals(FakeOidcProvider.ACCESS_TOKEN, tokens.accessToken)
        return provider.requests.last { it.path == FakeOidcProvider.TOKEN }
    }

    private fun assertFails(message: String, client: OidcProviderClient = client()) {
        val error = assertFailsWith<OidcProviderException> { runBlocking { client.authorize() } }
        assertEquals(message, error.message)
    }

    @Test
    fun `the client secret is sent form encoded in the basic header by default`(): Unit = runBlocking {
        listOf(null, listOf("client_secret_post", "client_secret_basic")).forEach { methods ->
            provider.discovery = if (methods == null) emptyMap() else mapOf(AUTH_METHODS to methods)
            val request = client().redeem()
            val sent = String(Base64.getDecoder().decode(request.authorization!!.removePrefix("Basic ")))
            assertEquals("synara+client:p%3Ass+word%2B%25", sent)
            assertNull(request.form["client_secret"])
        }
    }

    @Test
    fun `the client secret is sent in the body when only that is advertised`(): Unit = runBlocking {
        provider.discovery = mapOf(AUTH_METHODS to listOf("client_secret_post"))
        val request = client().redeem()
        assertNull(request.authorization)
        assertEquals(FakeOidcProvider.CLIENT_ID, request.form["client_id"])
        assertEquals(FakeOidcProvider.CLIENT_SECRET, request.form["client_secret"])
    }

    @Test
    fun `a public client sends its id only`(): Unit = runBlocking {
        val request = client(provider.config("oidc.clientSecret" to "")).redeem()
        assertNull(request.authorization)
        assertEquals(FakeOidcProvider.CLIENT_ID, request.form["client_id"])
        assertNull(request.form["client_secret"])
    }

    @Test
    fun `a provider without a usable client authentication is refused`() {
        provider.discovery = mapOf(AUTH_METHODS to listOf("private_key_jwt"))
        assertFailsWith<OidcProviderException> { runBlocking { client().redeem() } }
        assertEquals(0, provider.count(FakeOidcProvider.TOKEN))
    }

    @Test
    fun `the discovery document must name exactly the configured issuer`() {
        listOf("${provider.issuer}/", "https://evil.example", null).forEach { issuer ->
            provider.discovery = mapOf("issuer" to issuer)
            assertFails(OidcProviderException.INVALID_ANSWER)
        }
    }

    @Test
    fun `endpoints without transport security or missing endpoints are refused`() {
        listOf("authorization_endpoint", "token_endpoint", "jwks_uri").forEach { endpoint ->
            listOf("http://auth.example.com/x", "javascript:alert(1)", null).forEach { value ->
                provider.discovery = mapOf(endpoint to value)
                assertFails(OidcProviderException.INVALID_ANSWER)
            }
        }
        provider.discovery = mapOf("userinfo_endpoint" to "http://auth.example.com/x")
        assertFails(OidcProviderException.INVALID_ANSWER)
    }

    @Test
    fun `a provider without userinfo endpoint is accepted`(): Unit = runBlocking {
        provider.discovery = mapOf("userinfo_endpoint" to null)
        assertNull(client().userInfo("token"))
    }

    @Test
    fun `redirects of the provider are not followed`(): Unit = runBlocking {
        provider.statuses = mapOf(FakeOidcProvider.DISCOVERY to 302)
        assertFails(OidcProviderException.INVALID_ANSWER)
        provider.statuses = mapOf(FakeOidcProvider.TOKEN to 307)
        clock.advance(Duration.ofSeconds(6))
        assertFailsWith<OidcProviderException> { client().redeem() }
        assertTrue(provider.requests.none { it.path.endsWith("-moved") })
    }

    @Test
    fun `the discovery document is read once and again after an hour`(): Unit = runBlocking {
        val client = client()
        assertEquals(0, provider.requests.size)
        List(5) { async { client.authorize() } }.awaitAll()
        assertEquals(1, provider.count(FakeOidcProvider.DISCOVERY))
        clock.advance(Duration.ofMinutes(61))
        assertEquals("state", Url(client.authorize()).parameters["state"])
        assertEquals(2, provider.count(FakeOidcProvider.DISCOVERY))
    }

    @Test
    fun `a provider that does not answer fails after a short time, also for those who wait`(): Unit = runBlocking {
        provider.hanging = setOf(FakeOidcProvider.DISCOVERY)
        val client = client()
        val time = measureTime {
            List(4) { async { assertFailsWith<OidcProviderException> { client.authorize() } } }.awaitAll()
                .forEach { assertEquals(OidcProviderException.UNREACHABLE, it.message) }
        }
        assertTrue(time < 15.seconds, "took $time")
        assertEquals(1, provider.count(FakeOidcProvider.DISCOVERY))
    }

    @Test
    fun `a provider that cannot be reached fails clearly`() {
        val port = ServerSocket(0).use { it.localPort }
        assertFails(OidcProviderException.UNREACHABLE, client(provider.config("oidc.issuer" to "http://127.0.0.1:$port")))
    }

    private companion object {
        const val CALLBACK = "https://music.example.com/oidc/callback"
        const val AUTH_METHODS = "token_endpoint_auth_methods_supported"
    }
}
