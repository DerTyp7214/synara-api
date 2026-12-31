package dev.dertyp.services

import at.favre.lib.crypto.bcrypt.BCrypt
import dev.dertyp.config.ServerConfig
import dev.dertyp.core.db.dbQuery
import dev.dertyp.data.AuthenticationResponse
import dev.dertyp.data.PasswordLogin
import dev.dertyp.data.User
import org.koin.core.component.inject
import java.util.UUID
import kotlin.math.ceil
import kotlin.time.Duration
import kotlin.time.DurationUnit

open class ThrottledException(reason: String, val retryAfter: Duration) : IllegalArgumentException(
    "$reason. Try again in ${retryAfterSeconds(retryAfter)} seconds."
) {
    val retryAfterSeconds: Long get() = retryAfterSeconds(retryAfter)

    private companion object {
        fun retryAfterSeconds(retryAfter: Duration): Long =
            ceil(retryAfter.toDouble(DurationUnit.SECONDS)).toLong().coerceAtLeast(1)
    }
}

class LoginThrottledException(retryAfter: Duration) : ThrottledException("Too many failed login attempts", retryAfter)

class PasswordLoginDisabledException(message: String) : IllegalArgumentException(message)

class AuthService(
    private val userService: UserService,
    private val jwtService: JwtService,
    private val refreshTokenService: RefreshTokenService
) : Service() {
    private val sessionService by inject<SessionService>()
    private val loginThrottle by inject<LoginThrottle>()
    private val serverConfig by inject<ServerConfig>()

    suspend fun validateUser(username: String, password: String): User {
        val user = userService.findUserByUsername(username)
        val passwordHash = user?.let { userService.passwordHashOf(username) }?.takeIf { it.isNotBlank() }
        val verified = BCrypt.verifyer().verify(password.toCharArray(), passwordHash ?: DUMMY_PASSWORD_HASH).verified
        if (user == null || passwordHash == null || !verified) {
            throw IllegalArgumentException(INVALID_CREDENTIALS)
        }
        return user
    }

    suspend fun login(
        username: String,
        password: String,
        clientAddress: String,
        userAgent: String
    ): AuthenticationResponse {
        val passwordLogin = serverConfig.passwordLogin
        if (passwordLogin == PasswordLogin.OFF) throw PasswordLoginDisabledException(PASSWORD_LOGIN_OFF)
        loginThrottle.tryAcquire(username, clientAddress)?.let { throw LoginThrottledException(it) }
        val user = validateUser(username, password)
        loginThrottle.succeeded(username, clientAddress)
        if (passwordLogin == PasswordLogin.ADMINS && !user.isAdmin) {
            throw PasswordLoginDisabledException(PASSWORD_LOGIN_ADMINS_ONLY)
        }
        return openSession(user, clientAddress, userAgent)
    }

    suspend fun openSession(user: User, clientAddress: String, userAgent: String): AuthenticationResponse {
        val sessionId = sessionService.createSession(
            userId = user.id,
            userAgent = userAgent,
            ipAddress = clientAddress
        )
        return jwtService.generateToken(user, sessionId)
            ?: throw IllegalStateException(TOKEN_INSERT_FAILED)
    }

    suspend fun refreshToken(refreshToken: String): AuthenticationResponse {
        val response = dbQuery {
            when (val redemption = refreshTokenService.redeem(refreshToken)) {
                is RefreshTokenRedemption.Accepted -> issue(redemption.userId, redemption.sessionId)
                is RefreshTokenRedemption.Reused -> {
                    redemption.sessionId?.let { sessionService.deactivateSession(it, redemption.userId) }
                    null
                }
                RefreshTokenRedemption.Rejected -> null
            }
        }
        return response ?: throw IllegalArgumentException(INVALID_REFRESH_TOKEN)
    }

    private suspend fun issue(userId: UUID, sessionId: UUID?): AuthenticationResponse? {
        if (sessionId != null && !sessionService.isSessionActive(sessionId)) return null
        val user = userService.findUserById(userId) ?: return null
        return jwtService.generateToken(user, sessionId)
            ?: throw IllegalStateException(TOKEN_INSERT_FAILED)
    }

    companion object {
        const val PASSWORD_HASH_COST = 12
        const val INVALID_CREDENTIALS = "Invalid username or password"
        const val PASSWORD_LOGIN_OFF = "Signing in with a password is turned off on this server. Use the single sign-on."
        const val PASSWORD_LOGIN_ADMINS_ONLY = "Only admins may sign in with a password on this server. Use the single sign-on."
        const val INVALID_REFRESH_TOKEN = "Invalid refresh token"
        const val TOKEN_INSERT_FAILED = "Something went wrong inserting the refresh token."

        val DUMMY_PASSWORD_HASH: String = BCrypt.withDefaults()
            .hashToString(PASSWORD_HASH_COST, UUID.randomUUID().toString().toCharArray())
    }
}
