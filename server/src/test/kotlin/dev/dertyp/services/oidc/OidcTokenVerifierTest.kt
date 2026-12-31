package dev.dertyp.services.oidc

import com.auth0.jwt.JWTCreator
import com.auth0.jwt.algorithms.Algorithm
import dev.dertyp.core.HttpClientFactory
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.time.Duration
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class OidcTokenVerifierTest {
    private val clock = MovableClock()
    private val provider = FakeOidcProvider(clock)
    private val serverConfig = provider.config()
    private val httpClientFactory = HttpClientFactory()
    private val verifier = OidcTokenVerifier(OidcProviderClient(serverConfig, httpClientFactory, clock), clock)

    @AfterEach
    fun tearDown(): Unit = runBlocking {
        httpClientFactory.stopService()
        provider.close()
    }

    private fun token(
        key: ProviderKey = FakeOidcProvider.RSA,
        nonce: String? = NONCE,
        change: JWTCreator.Builder.() -> Unit = {},
    ): String = provider.tokenBuilder(nonce).withKeyId(key.id).apply(change).sign(key.algorithm)

    private suspend fun verify(token: String): JsonObject = verifier.verify(serverConfig.oidc!!, token, NONCE)

    private fun assertRefused(token: String) {
        val error = assertFailsWith<OidcProviderException> { runBlocking { verify(token) } }
        assertEquals(OidcProviderException.INVALID_ANSWER, error.message)
    }

    private fun rsaKey(id: String, algorithm: (RSAPublicKey, RSAPrivateKey) -> Algorithm): ProviderKey {
        val pair = FakeOidcProvider.RSA.pair
        return ProviderKey(
            id, pair, algorithm(pair.public as RSAPublicKey, pair.private as RSAPrivateKey),
            FakeOidcProvider.RSA.jwk + ("kid" to id)
        )
    }

    @Test
    fun `every accepted algorithm verifies with a real key`(): Unit = runBlocking {
        val keys = listOf(
            FakeOidcProvider.RSA,
            rsaKey("rsa-384", Algorithm::RSA384),
            rsaKey("rsa-512", Algorithm::RSA512),
            FakeOidcProvider.EC256,
            FakeOidcProvider.EC384,
            FakeOidcProvider.EC521,
        )
        provider.publishedKeys = keys
        keys.forEach { key -> assertEquals("subject-1", verify(token(key)).text("sub"), key.id) }
    }

    @Test
    fun `a token of another issuer is refused`() = assertRefused(token { withIssuer("https://other.example.com") })

    @Test
    fun `a token for another audience is refused`() = assertRefused(token { withAudience("other-client") })

    @Test
    fun `a token with several audiences needs this client as authorized party`(): Unit = runBlocking {
        val client = FakeOidcProvider.CLIENT_ID
        assertRefused(token { withAudience(client, "other-client") })
        assertRefused(token { withAudience(client, "other-client").withClaim("azp", "other-client") })
        assertRefused(token { withClaim("azp", "other-client") })
        assertRefused(token { withClaim("azp", 5) })
        assertEquals("subject-1", verify(token { withAudience(client, "other-client").withClaim("azp", client) }).text("sub"))
    }

    @Test
    fun `a token with a foreign or missing nonce is refused`() {
        assertRefused(token(nonce = "another-nonce"))
        assertRefused(token(nonce = null))
    }

    @Test
    fun `an expired token is refused after the leeway`(): Unit = runBlocking {
        val token = token()
        clock.advance(Duration.ofSeconds(350))
        assertEquals("subject-1", verify(token).text("sub"))
        clock.advance(Duration.ofSeconds(20))
        assertRefused(token)
    }

    @Test
    fun `a token issued in the future is refused after the leeway`(): Unit = runBlocking {
        assertEquals("subject-1", verify(token { withIssuedAt(clock.instant().plusSeconds(50)) }).text("sub"))
        assertRefused(token { withIssuedAt(clock.instant().plusSeconds(90)) })
    }

    @Test
    fun `a token without expiry, issue time or subject is refused`() {
        val algorithm = FakeOidcProvider.RSA.algorithm
        fun signed(vararg claims: String): String {
            val all = mapOf(
                "sub" to "\"subject-1\"",
                "exp" to "${clock.instant().epochSecond + 300}",
                "iat" to "${clock.instant().epochSecond}",
            )
            val payload = """{"iss":"${provider.issuer}","aud":"${FakeOidcProvider.CLIENT_ID}","nonce":"$NONCE"""" +
                claims.joinToString("") { ",\"$it\":${all.getValue(it)}" } + "}"
            return join("""{"alg":"RS256","kid":"rsa-1"}""", payload, algorithm)
        }
        assertEquals("subject-1", runBlocking { verify(signed("sub", "exp", "iat")).text("sub") })
        assertRefused(signed("sub", "iat"))
        assertRefused(signed("sub", "exp"))
        assertRefused(signed("exp", "iat"))
    }

    @Test
    fun `an unsigned token is refused`() {
        assertRefused(provider.tokenBuilder(NONCE).withKeyId("rsa-1").sign(Algorithm.none()))
    }

    @Test
    fun `an HMAC token signed with the public key is refused`() {
        val publicKey = FakeOidcProvider.RSA.pair.public.encoded
        val pem = "-----BEGIN PUBLIC KEY-----\n${Base64.getMimeEncoder().encodeToString(publicKey)}\n-----END PUBLIC KEY-----\n"
        val modulus = FakeOidcProvider.RSA.jwk["n"].toString()
        listOf(publicKey, pem.toByteArray(), modulus.toByteArray(), FakeOidcProvider.CLIENT_SECRET.toByteArray()).forEach {
            assertRefused(provider.tokenBuilder(NONCE).withKeyId("rsa-1").sign(Algorithm.HMAC256(it)))
        }
    }

    @Test
    fun `a published symmetric key is never used`() {
        val secret = "0123456789abcdef0123456789abcdef".toByteArray()
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(secret)
        provider.publishedKeys = listOf(
            ProviderKey("hmac", FakeOidcProvider.RSA.pair, Algorithm.HMAC256(secret), mapOf("kty" to "oct", "kid" to "hmac", "k" to encoded))
        )
        assertRefused(provider.tokenBuilder(NONCE).withKeyId("hmac").sign(Algorithm.HMAC256(secret)))
    }

    @Test
    fun `the algorithm must fit the type, curve and declared algorithm of the key`() {
        val rsa = FakeOidcProvider.RSA
        provider.publishedKeys = listOf(
            ProviderKey("declared", rsa.pair, rsa.algorithm, rsa.jwk + mapOf("kid" to "declared", "alg" to "RS512")),
            ProviderKey("encryption", rsa.pair, rsa.algorithm, rsa.jwk + mapOf("kid" to "encryption", "use" to "enc")),
            FakeOidcProvider.EC256,
            FakeOidcProvider.EC384,
        )
        listOf("declared", "encryption", "ec-256").forEach { id ->
            assertRefused(provider.tokenBuilder(NONCE).withKeyId(id).sign(rsa.algorithm))
        }
        assertRefused(provider.tokenBuilder(NONCE).withKeyId("ec-384").sign(FakeOidcProvider.EC256.algorithm))
    }

    @Test
    fun `a changed payload and a signature of another key are refused`() {
        val (header, _, signature) = token().split('.')
        val payload = token { withSubject("someone-else") }.split('.')[1]
        assertRefused("$header.$payload.$signature")
        val stranger = ProviderKey.rsa("rsa-1")
        assertRefused(token(stranger))
    }

    @Test
    fun `text that is no token is refused`() {
        listOf("", "abc", "a.b.c", "..").forEach(::assertRefused)
    }

    @Test
    fun `critical header parameters are refused`() {
        val payload = String(Base64.getUrlDecoder().decode(token().split('.')[1]))
        assertRefused(join("""{"alg":"RS256","kid":"rsa-1","crit":["b64"],"b64":true}""", payload, FakeOidcProvider.RSA.algorithm))
    }

    @Test
    fun `an unknown key id is refused and reloads the key set at a limited rate`(): Unit = runBlocking {
        verify(token())
        assertEquals(1, provider.count(FakeOidcProvider.JWKS))
        val rotated = ProviderKey.rsa("rsa-2")
        repeat(3) { assertRefused(token(rotated)) }
        assertEquals(1, provider.count(FakeOidcProvider.JWKS))

        clock.advance(Duration.ofSeconds(31))
        repeat(3) { assertRefused(token(rotated)) }
        assertEquals(2, provider.count(FakeOidcProvider.JWKS))
    }

    @Test
    fun `a rotated key is accepted once the key set is read again`(): Unit = runBlocking {
        verify(token())
        val rotated = ProviderKey.rsa("rsa-2")
        provider.publishedKeys = listOf(rotated)
        clock.advance(Duration.ofSeconds(31))
        assertEquals("subject-1", verify(token(rotated)).text("sub"))
        assertRefused(token())
    }

    @Test
    fun `a token without key id needs a single matching key`(): Unit = runBlocking {
        val rsa = FakeOidcProvider.RSA
        val unnamed = ProviderKey(null, rsa.pair, rsa.algorithm, rsa.jwk - "kid")
        provider.publishedKeys = listOf(unnamed, FakeOidcProvider.EC256)
        assertEquals("subject-1", verify(token(unnamed)).text("sub"))

        provider.publishedKeys = listOf(rsa, ProviderKey.rsa("rsa-2"))
        clock.advance(Duration.ofMinutes(61))
        assertRefused(token(unnamed))
    }

    private fun join(header: String, payload: String, algorithm: Algorithm): String {
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val first = encoder.encodeToString(header.toByteArray())
        val second = encoder.encodeToString(payload.toByteArray())
        val signature = algorithm.sign(first.toByteArray(), second.toByteArray())
        return "$first.$second.${encoder.encodeToString(signature)}"
    }

    private companion object {
        const val NONCE = "expected-nonce"
    }
}
