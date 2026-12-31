package dev.dertyp.services.oidc

import com.auth0.jwk.InvalidPublicKeyException
import com.auth0.jwk.Jwk
import com.auth0.jwt.JWT
import com.auth0.jwt.JWTVerifier
import com.auth0.jwt.algorithms.Algorithm
import com.auth0.jwt.exceptions.JWTVerificationException
import com.auth0.jwt.interfaces.DecodedJWT
import dev.dertyp.config.OidcConfig
import dev.dertyp.services.Service
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.security.MessageDigest
import java.security.PublicKey
import java.security.interfaces.ECPublicKey
import java.security.interfaces.RSAPublicKey
import java.time.Clock
import java.util.Base64
import kotlin.time.Duration.Companion.seconds

class OidcTokenVerifier(
    private val providerClient: OidcProviderClient,
    private val clock: Clock,
) : Service() {
    private enum class SignatureAlgorithm(val keyType: String, val curve: String?, val create: (PublicKey) -> Algorithm) {
        RS256(RSA, null, { Algorithm.RSA256(it as RSAPublicKey, null) }),
        RS384(RSA, null, { Algorithm.RSA384(it as RSAPublicKey, null) }),
        RS512(RSA, null, { Algorithm.RSA512(it as RSAPublicKey, null) }),
        ES256(EC, "P-256", { Algorithm.ECDSA256(it as ECPublicKey, null) }),
        ES384(EC, "P-384", { Algorithm.ECDSA384(it as ECPublicKey, null) }),
        ES512(EC, "P-521", { Algorithm.ECDSA512(it as ECPublicKey, null) }),
    }

    suspend fun verify(config: OidcConfig, idToken: String, nonce: String): JsonObject {
        try {
            val decoded = JWT.decode(idToken)
            val algorithm = SignatureAlgorithm.entries.firstOrNull { it.name == decoded.algorithm }
                ?: refuse(
                    "it is signed with ${decoded.algorithm?.forLog()}, only " +
                        "${SignatureAlgorithm.entries.joinToString { it.name }} are accepted"
                )
            if (!decoded.getHeaderClaim("crit").isMissing) refuse("it has critical header parameters")
            val key = keyFor(decoded.keyId, algorithm)
            verifierFor(config, algorithm.create(key.publicKey)).verify(decoded)
            checkAuthorizedParty(config, decoded)
            if (!sameValue(decoded.getClaim("nonce").asString(), nonce)) refuse("its nonce belongs to another sign-in")
            return Json.parseToJsonElement(Base64.getUrlDecoder().decode(decoded.payload).decodeToString()).jsonObject
        } catch (e: JWTVerificationException) {
            refuse(e.javaClass.simpleName)
        } catch (e: InvalidPublicKeyException) {
            refuse("its key is unusable: ${e.message}")
        } catch (e: IllegalArgumentException) {
            refuse(e.javaClass.simpleName)
        }
    }

    private fun verifierFor(config: OidcConfig, algorithm: Algorithm): JWTVerifier =
        (JWT.require(algorithm) as JWTVerifier.BaseVerification).apply {
            withIssuer(config.issuer)
            withAudience(config.clientId)
            withClaimPresence("sub")
            withClaimPresence("exp")
            withClaimPresence("iat")
            acceptLeeway(LEEWAY.inWholeSeconds)
        }.build(clock)

    private suspend fun keyFor(keyId: String?, algorithm: SignatureAlgorithm): Jwk {
        val usable = providerClient.signingKeys(keyId).filter { key ->
            key.type == algorithm.keyType &&
                (algorithm.curve == null || key.additionalAttributes["crv"] == algorithm.curve) &&
                (key.algorithm == null || key.algorithm == algorithm.name) &&
                (key.usage == null || key.usage == "sig")
        }
        if (usable.isEmpty()) refuse("the provider publishes no ${algorithm.name} key \"${keyId?.forLog()}\"")
        return usable.singleOrNull() ?: refuse("it does not say which of ${usable.size} keys signed it")
    }

    private fun checkAuthorizedParty(config: OidcConfig, token: DecodedJWT) {
        val party = token.getClaim("azp")
        val named = party.asString()
        if (token.audience.size > 1 && named == null) refuse("it has several audiences and no authorized party")
        if (!party.isMissing && named != config.clientId) refuse("it was issued to another client")
    }

    private fun sameValue(actual: String?, expected: String): Boolean =
        actual != null && MessageDigest.isEqual(actual.toByteArray(), expected.toByteArray())

    private fun refuse(reason: String): Nothing {
        logger.error("The ID token of the OpenID Connect provider was refused: $reason")
        throw OidcProviderException(OidcProviderException.INVALID_ANSWER)
    }

    companion object {
        val LEEWAY = 60.seconds
        private const val RSA = "RSA"
        private const val EC = "EC"
    }
}
