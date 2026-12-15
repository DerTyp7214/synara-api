package dev.dertyp.services

import dev.dertyp.core.rawApiKey
import dev.dertyp.data.User
import io.ktor.http.HttpStatusCode
import io.ktor.server.auth.AuthenticationConfig
import io.ktor.server.auth.AuthenticationContext
import io.ktor.server.auth.AuthenticationFailedCause
import io.ktor.server.auth.AuthenticationProvider
import io.ktor.server.response.respond
import java.util.UUID

data class ApiKeyPrincipal(val user: User, val keyId: UUID, val scopes: Set<String>)

class ApiKeyAuthenticationProvider(config: Config) : AuthenticationProvider(config) {
    private val apiKeyService = config.apiKeyService

    class Config(name: String, val apiKeyService: ApiKeyService) : AuthenticationProvider.Config(name)

    override suspend fun onAuthenticate(context: AuthenticationContext) {
        val raw = context.call.rawApiKey()?.takeIf { it.startsWith(ApiKeyService.KEY_PREFIX) }
        val key = raw?.let { apiKeyService.resolveKey(it) }
        if (key != null) {
            context.principal(name, ApiKeyPrincipal(key.user, key.id, key.scopes))
            return
        }
        val cause = if (raw == null) AuthenticationFailedCause.NoCredentials else AuthenticationFailedCause.InvalidCredentials
        context.challenge(PROVIDER, cause) { challenge, call ->
            call.respond(HttpStatusCode.Unauthorized, "API key is not valid")
            challenge.complete()
        }
    }

    companion object {
        const val PROVIDER = "synara-apikey"
    }
}

fun AuthenticationConfig.apiKey(apiKeyService: ApiKeyService) {
    register(ApiKeyAuthenticationProvider(ApiKeyAuthenticationProvider.Config(ApiKeyAuthenticationProvider.PROVIDER, apiKeyService)))
}
