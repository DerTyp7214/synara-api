package dev.dertyp.services

import dev.dertyp.core.clientAddress
import dev.dertyp.core.getUser
import dev.dertyp.data.AuthenticationResponse
import dev.dertyp.data.LoginOptions
import dev.dertyp.data.OidcLoginCompletion
import dev.dertyp.data.OidcLoginRequest
import dev.dertyp.data.OidcLoginStart
import dev.dertyp.data.User
import dev.dertyp.services.oidc.OidcException
import dev.dertyp.services.oidc.OidcLoginService
import dev.dertyp.utils.LogMode
import dev.dertyp.utils.LogParam
import io.ktor.http.HttpHeaders
import io.ktor.http.auth.HttpAuthHeader
import io.ktor.server.application.*
import io.ktor.server.auth.parseAuthorizationHeader

class RpcAuthService(
    private val call: ApplicationCall,
    private val authService: AuthService,
    private val sessionService: SessionService,
    private val jwtService: JwtService,
    private val userService: UserService,
    private val oidcLoginService: OidcLoginService
) : IAuthService {
    override suspend fun authenticate(
        username: String,
        @LogParam(mode = LogMode.MASK) password: String
    ): AuthenticationResponse {
        return withPlainErrors {
            authService.login(
                username = username,
                password = password,
                clientAddress = call.clientAddress(),
                userAgent = call.userAgent()
            )
        }
    }

    override suspend fun refreshToken(refreshToken: String): AuthenticationResponse {
        return authService.refreshToken(refreshToken)
    }

    override suspend fun createDeviceSession(userAgent: String): AuthenticationResponse {
        val user = call.getUser()
            ?: resolveUserFromRawToken()
            ?: throw IllegalStateException("Not authenticated.")

        val sessionId = sessionService.createSession(
            userId = user.id,
            userAgent = userAgent,
            ipAddress = call.clientAddress()
        )

        return jwtService.generateToken(user, sessionId)
            ?: throw IllegalStateException(AuthService.TOKEN_INSERT_FAILED)
    }

    override suspend fun getLoginOptions(): LoginOptions = oidcLoginService.loginOptions()

    override suspend fun startOidcLogin(@LogParam("redirectUri") request: OidcLoginRequest): OidcLoginStart =
        withPlainErrors { oidcLoginService.startLogin(request, call.clientAddress()) }

    override suspend fun finishOidcLogin(
        @LogParam(mode = LogMode.MASK) completion: OidcLoginCompletion
    ): AuthenticationResponse = withPlainErrors {
        oidcLoginService.finishLogin(completion, call.clientAddress(), call.userAgent())
    }

    private fun ApplicationCall.userAgent(): String = request.headers[HttpHeaders.UserAgent] ?: "Unknown"

    private inline fun <T> withPlainErrors(block: () -> T): T = try {
        block()
    } catch (e: ThrottledException) {
        throw IllegalArgumentException(e.message, e)
    } catch (e: PasswordLoginDisabledException) {
        throw IllegalArgumentException(e.message, e)
    } catch (e: OidcException) {
        throw IllegalStateException(e.message, e)
    }

    // IAuthService is registered on the public routes, so the JWT principal is not populated by
    // the auth plugin and the token has to be resolved from the request directly.
    private suspend fun resolveUserFromRawToken(): User? {
        val rawToken = call.request.cookies[JwtService.AUTH_COOKIE]
            ?: (call.request.parseAuthorizationHeader() as? HttpAuthHeader.Single)
                ?.takeIf { it.authScheme.equals("Bearer", ignoreCase = true) }
                ?.blob
            ?: return null
        val principal = jwtService.validateToken(rawToken) ?: return null
        val username = principal.payload.getClaim(JwtService.CLAIM_USERNAME).asString() ?: return null
        return userService.findUserByUsername(username)
    }
}
