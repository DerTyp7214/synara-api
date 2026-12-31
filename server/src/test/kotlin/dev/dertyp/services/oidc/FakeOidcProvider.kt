package dev.dertyp.services.oidc

import com.auth0.jwt.JWT
import com.auth0.jwt.JWTCreator
import com.auth0.jwt.algorithms.Algorithm
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.dertyp.config.ServerConfig
import dev.dertyp.core.Pkce
import io.ktor.http.Parameters
import io.ktor.http.Url
import io.ktor.http.parseQueryString
import io.ktor.http.parametersOf
import io.ktor.server.config.MapApplicationConfig
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.net.InetSocketAddress
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.ECGenParameterSpec
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

class MovableClock(@Volatile private var now: Instant = Instant.now()) : Clock() {
    override fun instant(): Instant = now
    override fun getZone(): ZoneId = ZoneOffset.UTC
    override fun withZone(zone: ZoneId): Clock = this

    fun advance(duration: Duration) {
        now += duration
    }
}

class ProviderKey(val id: String?, val pair: KeyPair, val algorithm: Algorithm, val jwk: Map<String, Any?>) {
    companion object {
        fun rsa(id: String? = "rsa-1", size: Int = 2048): ProviderKey {
            val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(size) }.generateKeyPair()
            val public = pair.public as RSAPublicKey
            return ProviderKey(
                id, pair, Algorithm.RSA256(public, pair.private as RSAPrivateKey),
                mapOf(
                    "kty" to "RSA",
                    "kid" to id,
                    "use" to "sig",
                    "n" to unsigned(public.modulus.toByteArray(), (public.modulus.bitLength() + 7) / 8),
                    "e" to unsigned(public.publicExponent.toByteArray(), 3),
                ),
            )
        }

        fun ec(
            id: String?,
            curve: String,
            name: String,
            size: Int,
            algorithm: (ECPublicKey, ECPrivateKey) -> Algorithm,
        ): ProviderKey {
            val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec(curve)) }.generateKeyPair()
            val public = pair.public as ECPublicKey
            return ProviderKey(
                id, pair, algorithm(public, pair.private as ECPrivateKey),
                mapOf(
                    "kty" to "EC",
                    "kid" to id,
                    "crv" to name,
                    "x" to unsigned(public.w.affineX.toByteArray(), size),
                    "y" to unsigned(public.w.affineY.toByteArray(), size),
                ),
            )
        }

        private fun unsigned(bytes: ByteArray, size: Int): String {
            val trimmed = bytes.dropWhile { it == 0.toByte() }.toByteArray()
            val padded = ByteArray(maxOf(size, trimmed.size) - trimmed.size) + trimmed
            return Base64.getUrlEncoder().withoutPadding().encodeToString(padded)
        }
    }
}

class RecordedRequest(val path: String, val authorization: String?, val form: Parameters)

class FakeOidcProvider(private val clock: Clock) : AutoCloseable {
    private class Grant(val nonce: String?, val codeChallenge: String?, val redirectUri: String?)

    private val threads = Executors.newCachedThreadPool()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = threads
        createContext("/") { exchange -> exchange.use(::answer) }
        start()
    }
    private val grants = ConcurrentHashMap<String, Grant>()
    private val released = CountDownLatch(1)

    val issuer = "http://127.0.0.1:${server.address.port}"
    val requests = CopyOnWriteArrayList<RecordedRequest>()

    @Volatile var signingKey: ProviderKey = RSA
    @Volatile var publishedKeys: List<ProviderKey> = listOf(RSA)
    @Volatile var discovery: Map<String, Any?> = emptyMap()
    @Volatile var subject: String = "subject-1"
    @Volatile var claims: Map<String, Any?> = mapOf("preferred_username" to "alice", "name" to "Alice Example")
    @Volatile var userInfo: Map<String, Any?>? = null
    @Volatile var idToken: (JWTCreator.Builder) -> String = { it.withKeyId(signingKey.id).sign(signingKey.algorithm) }
    @Volatile var statuses: Map<String, Int> = emptyMap()
    @Volatile var hanging: Set<String> = emptySet()

    fun config(vararg entries: Pair<String, String>) = ServerConfig(
        MapApplicationConfig(
            *(
                mapOf(
                    "oidc.issuer" to issuer,
                    "oidc.clientId" to CLIENT_ID,
                    "oidc.clientSecret" to CLIENT_SECRET,
                    "oidc.publicUrl" to PUBLIC_URL,
                ) + entries
                ).toList().toTypedArray()
        )
    )

    fun approve(authorizationUrl: String): Parameters {
        val parameters = Url(authorizationUrl).parameters
        val code = "provider-code-${UUID.randomUUID()}"
        grants[code] = Grant(parameters["nonce"], parameters["code_challenge"], parameters["redirect_uri"])
        return parametersOf("state" to listOf(parameters["state"]!!), "code" to listOf(code))
    }

    fun tokenBuilder(nonce: String?): JWTCreator.Builder = JWT.create()
        .withIssuer(issuer)
        .withAudience(CLIENT_ID)
        .withSubject(subject)
        .withIssuedAt(clock.instant())
        .withExpiresAt(clock.instant().plusSeconds(300))
        .withClaim("nonce", nonce)
        .withPayload(claims)

    fun count(path: String): Int = requests.count { it.path == path }

    private fun answer(exchange: HttpExchange) {
        val path = exchange.requestURI.path
        val form = parseQueryString(exchange.requestBody.readAllBytes().decodeToString())
        requests += RecordedRequest(path, exchange.requestHeaders.getFirst("Authorization"), form)
        if (path in hanging) released.await()
        val status = statuses[path]
        when {
            status != null && status in 300..399 -> {
                exchange.responseHeaders.add("Location", "$issuer$path-moved")
                exchange.sendResponseHeaders(status, -1)
            }

            status != null -> exchange.respond(status, mapOf("error" to "server_said_no"))

            path == DISCOVERY -> exchange.respond(200, discoveryDocument())

            path == JWKS -> exchange.respond(200, mapOf("keys" to publishedKeys.map { it.jwk }))

            path == TOKEN -> redeem(exchange, form)

            path == USERINFO -> exchange.respond(200, userInfo ?: (mapOf("sub" to subject) + claims))

            else -> exchange.respond(404, mapOf("error" to "not_found"))
        }
    }

    private fun discoveryDocument(): Map<String, Any?> = mapOf(
        "issuer" to issuer,
        "authorization_endpoint" to "$issuer/authorize?theme=dark",
        "token_endpoint" to "$issuer$TOKEN",
        "jwks_uri" to "$issuer$JWKS",
        "userinfo_endpoint" to "$issuer$USERINFO",
    ) + discovery

    private fun redeem(exchange: HttpExchange, form: Parameters) {
        val grant = form["code"]?.let(grants::remove)
        val valid = grant != null &&
            form["grant_type"] == "authorization_code" &&
            form["redirect_uri"] == grant.redirectUri &&
            Pkce.challenge(form["code_verifier"].orEmpty()) == grant.codeChallenge
        if (!valid) return exchange.respond(400, mapOf("error" to "invalid_grant"))
        exchange.respond(
            200,
            mapOf("access_token" to ACCESS_TOKEN, "token_type" to "Bearer", "id_token" to idToken(tokenBuilder(grant.nonce)))
        )
    }

    private fun HttpExchange.respond(status: Int, body: Map<String, Any?>) {
        val bytes = json(body).toString().toByteArray()
        responseHeaders.add("Content-Type", "application/json")
        sendResponseHeaders(status, bytes.size.toLong())
        responseBody.write(bytes)
    }

    private fun json(value: Any?): JsonElement = when (value) {
        null -> JsonNull
        is Map<*, *> -> JsonObject(value.entries.associate { (key, entry) -> key.toString() to json(entry) })
        is Iterable<*> -> JsonArray(value.map(::json))
        is Number -> JsonPrimitive(value)
        is Boolean -> JsonPrimitive(value)
        else -> JsonPrimitive(value.toString())
    }

    override fun close() {
        released.countDown()
        server.stop(0)
        threads.shutdownNow()
    }

    companion object {
        const val DISCOVERY = "/.well-known/openid-configuration"
        const val JWKS = "/jwks"
        const val TOKEN = "/token"
        const val USERINFO = "/userinfo"
        const val CLIENT_ID = "synara client"
        const val CLIENT_SECRET = "p:ss word+%"
        const val ACCESS_TOKEN = "access-token"
        const val PUBLIC_URL = "https://proxy.example.com/instance-1"

        val RSA: ProviderKey by lazy { ProviderKey.rsa() }
        val EC256: ProviderKey by lazy { ProviderKey.ec("ec-256", "secp256r1", "P-256", 32, Algorithm::ECDSA256) }
        val EC384: ProviderKey by lazy { ProviderKey.ec("ec-384", "secp384r1", "P-384", 48, Algorithm::ECDSA384) }
        val EC521: ProviderKey by lazy { ProviderKey.ec("ec-521", "secp521r1", "P-521", 66, Algorithm::ECDSA512) }
    }
}
