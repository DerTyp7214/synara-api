package dev.dertyp.services.oidc

import com.auth0.jwk.Jwk
import dev.dertyp.config.OidcConfig
import dev.dertyp.config.SecureUrl
import dev.dertyp.config.ServerConfig
import dev.dertyp.core.HttpClientFactory
import dev.dertyp.core.timeouts
import dev.dertyp.core.userAgent
import dev.dertyp.services.Service
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.accept
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.request.header
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.URLBuilder
import io.ktor.http.isSuccess
import io.ktor.http.parameters
import io.ktor.utils.io.readRemaining
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.io.readByteArray
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.net.URLEncoder
import java.time.Clock
import java.time.Instant
import kotlin.io.encoding.Base64
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

class OidcTokens(val idToken: String, val accessToken: String?)

class OidcProviderClient(
    private val serverConfig: ServerConfig,
    private val httpClientFactory: HttpClientFactory,
    private val clock: Clock,
) : Service() {
    private class Provider(
        val authorizationEndpoint: String,
        val tokenEndpoint: String,
        val jwksUri: String,
        val userInfoEndpoint: String?,
        val tokenAuthMethods: List<String>?,
    )

    private inner class Remembered<T : Any>(private val load: suspend () -> T) {
        private val mutex = Mutex()
        private var value: T? = null
        private var loadedAt: Instant = Instant.MIN
        private var failure: OidcProviderException? = null
        private var failedAt: Instant = Instant.MIN

        suspend fun notOlderThan(age: Duration): T = mutex.withLock {
            val now = clock.instant()
            value?.takeIf { now < loadedAt + age.toJavaDuration() }?.let { return it }
            failure?.takeIf { now < failedAt + FAILURE_PAUSE.toJavaDuration() }?.let { throw OidcProviderException(it.message) }
            try {
                load().also {
                    value = it
                    loadedAt = clock.instant()
                    failure = null
                }
            } catch (e: OidcProviderException) {
                failure = e
                failedAt = clock.instant()
                throw e
            }
        }
    }

    private val httpClient: HttpClient
        get() = httpClientFactory.shared(HttpClientFactory.OIDC, OkHttp) {
            followRedirects = false
            expectSuccess = false
            userAgent("Synara/OpenIDConnect")
            timeouts(request = REQUEST_TIMEOUT, connect = REQUEST_TIMEOUT, socket = REQUEST_TIMEOUT)
        }

    private val config: OidcConfig get() = checkNotNull(serverConfig.oidc) { "OpenID Connect is not configured" }

    private val provider = Remembered(::discover)
    private val keys = Remembered(::loadKeys)

    suspend fun authorizationUrl(callbackUrl: String, state: String, nonce: String, codeChallenge: String): String =
        URLBuilder(provider().authorizationEndpoint).apply {
            parameters.append("response_type", "code")
            parameters.append("client_id", config.clientId)
            parameters.append("redirect_uri", callbackUrl)
            parameters.append("scope", config.scopes.joinToString(" "))
            parameters.append("state", state)
            parameters.append("nonce", nonce)
            parameters.append("code_challenge", codeChallenge)
            parameters.append("code_challenge_method", "S256")
        }.buildString()

    suspend fun redeem(callbackUrl: String, code: String, codeVerifier: String): OidcTokens {
        val provider = provider()
        val secret = config.clientSecret
        val methods = provider.tokenAuthMethods
        val basic = secret != null && (methods == null || CLIENT_SECRET_BASIC in methods)
        if (secret != null && !basic && CLIENT_SECRET_POST !in methods.orEmpty()) {
            logger.error("The provider supports neither $CLIENT_SECRET_BASIC nor $CLIENT_SECRET_POST at its token endpoint")
            throw OidcProviderException(OidcProviderException.INVALID_ANSWER)
        }
        val answer = request("token endpoint", provider.tokenEndpoint) {
            method = HttpMethod.Post
            if (secret != null && basic) {
                val credentials = "${formEncoded(config.clientId)}:${formEncoded(secret)}"
                header(HttpHeaders.Authorization, "Basic ${Base64.encode(credentials.toByteArray())}")
            }
            setBody(
                FormDataContent(
                    parameters {
                        append("grant_type", "authorization_code")
                        append("code", code)
                        append("redirect_uri", callbackUrl)
                        append("code_verifier", codeVerifier)
                        if (!basic) append("client_id", config.clientId)
                        if (secret != null && !basic) append("client_secret", secret)
                    }
                )
            )
        }
        val idToken = answer.text("id_token") ?: run {
            logger.error("The token endpoint sent no ID token")
            throw OidcProviderException(OidcProviderException.INVALID_ANSWER)
        }
        return OidcTokens(idToken, answer.text("access_token"))
    }

    suspend fun userInfo(accessToken: String?): JsonObject? {
        val endpoint = provider().userInfoEndpoint ?: return null
        if (accessToken == null) {
            logger.error("The token endpoint sent no access token for the userinfo endpoint")
            throw OidcProviderException(OidcProviderException.INVALID_ANSWER)
        }
        return request("userinfo endpoint", endpoint) { bearerAuth(accessToken) }
    }

    suspend fun signingKeys(keyId: String?): List<Jwk> {
        fun List<Jwk>.matching() = if (keyId == null) this else filter { it.id == keyId }
        return keys.notOlderThan(DOCUMENT_LIFETIME).matching()
            .ifEmpty { keys.notOlderThan(KEY_REFRESH_PAUSE).matching() }
    }

    private suspend fun provider(): Provider = provider.notOlderThan(DOCUMENT_LIFETIME)

    private suspend fun discover(): Provider {
        val document = request("discovery document", config.issuer.trimEnd('/') + DISCOVERY_PATH)
        val issuer = document.text("issuer")
        if (issuer != config.issuer) {
            refuse("The discovery document names the issuer \"${issuer?.forLog()}\" and not \"${config.issuer}\" from OIDC_ISSUER")
        }
        fun optionalEndpoint(name: String): String? {
            val value = document.text(name) ?: return null
            try {
                SecureUrl.parse(value)
            } catch (e: IllegalArgumentException) {
                refuse("The $name of the discovery document ${e.message}")
            }
            return value
        }
        fun endpoint(name: String): String =
            optionalEndpoint(name) ?: refuse("The discovery document has no $name")

        return Provider(
            authorizationEndpoint = endpoint("authorization_endpoint"),
            tokenEndpoint = endpoint("token_endpoint"),
            jwksUri = endpoint("jwks_uri"),
            userInfoEndpoint = optionalEndpoint("userinfo_endpoint"),
            tokenAuthMethods = (document["token_endpoint_auth_methods_supported"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull },
        )
    }

    private suspend fun loadKeys(): List<Jwk> {
        val document = request("key set", provider().jwksUri)
        val entries = document["keys"] as? JsonArray ?: refuse("The key set has no keys")
        return entries.filterIsInstance<JsonObject>().mapNotNull { key ->
            try {
                Jwk.fromValues(key.filterValues { it != JsonNull }.mapValues { (_, value) -> plainValue(value) })
            } catch (e: IllegalArgumentException) {
                logger.warn("Skipping an unusable key of the provider: ${e.message}")
                null
            }
        }
    }

    private fun plainValue(element: JsonElement): Any = when (element) {
        is JsonArray -> element.map(::plainValue)
        is JsonPrimitive -> element.content
        is JsonObject -> element.mapValues { (_, value) -> plainValue(value) }
    }

    private suspend fun request(
        name: String,
        url: String,
        configure: HttpRequestBuilder.() -> Unit = {},
    ): JsonObject {
        val (status, body) = try {
            httpClient.prepareRequest(url) {
                accept(ContentType.Application.Json)
                configure()
            }.execute { response ->
                response.status to response.bodyAsChannel().readRemaining(MAX_BODY_BYTES + 1).readByteArray()
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            logger.error("The $name of the OpenID Connect provider cannot be reached: ${e.javaClass.simpleName}")
            throw OidcProviderException(OidcProviderException.UNREACHABLE)
        }
        if (body.size > MAX_BODY_BYTES) refuse("The $name is larger than $MAX_BODY_BYTES bytes")
        val json = try {
            Json.parseToJsonElement(body.decodeToString()) as? JsonObject
        } catch (_: SerializationException) {
            null
        }
        if (!status.isSuccess()) {
            val error = json?.text("error")?.forLog()
            logger.error("The $name of the OpenID Connect provider answered ${status.value}" + error?.let { " ($it)" }.orEmpty())
            throw OidcProviderException(
                if (status.value >= 500) OidcProviderException.UNREACHABLE else OidcProviderException.INVALID_ANSWER
            )
        }
        return json ?: refuse("The $name of the OpenID Connect provider did not answer with a JSON object")
    }

    private fun refuse(reason: String): Nothing {
        logger.error(reason)
        throw OidcProviderException(OidcProviderException.INVALID_ANSWER)
    }

    private fun formEncoded(value: String): String = URLEncoder.encode(value, Charsets.UTF_8)

    companion object {
        const val DISCOVERY_PATH = "/.well-known/openid-configuration"
        val REQUEST_TIMEOUT = 5.seconds
        val DOCUMENT_LIFETIME = 1.hours
        val KEY_REFRESH_PAUSE = 30.seconds
        val FAILURE_PAUSE = 5.seconds
        private const val MAX_BODY_BYTES = 1_048_576L
        private const val CLIENT_SECRET_BASIC = "client_secret_basic"
        private const val CLIENT_SECRET_POST = "client_secret_post"
    }
}
