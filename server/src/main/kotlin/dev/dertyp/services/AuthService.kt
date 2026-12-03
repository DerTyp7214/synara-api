package dev.dertyp.services

import at.favre.lib.crypto.bcrypt.BCrypt
import dev.dertyp.core.db.dbQuery
import dev.dertyp.data.AuthenticationResponse
import dev.dertyp.data.User
import org.koin.core.component.inject
import java.util.UUID
import kotlin.math.ceil
import kotlin.time.Duration
import kotlin.time.DurationUnit

class LoginThrottledException(val retryAfter: Duration) : IllegalArgumentException(
    "Too many failed login attempts. Try again in ${retryAfterSeconds(retryAfter)} seconds."
) {
    val retryAfterSeconds: Long get() = retryAfterSeconds(retryAfter)

    private companion object {
        fun retryAfterSeconds(retryAfter: Duration): Long =
            ceil(retryAfter.toDouble(DurationUnit.SECONDS)).toLong().coerceAtLeast(1)
    }
}

class AuthService(
    private val userService: UserService,
    private val jwtService: JwtService,
    private val refreshTokenService: RefreshTokenService
) : Service() {
    private val sessionService by inject<SessionService>()
    private val loginThrottle by inject<LoginThrottle>()

    suspend fun validateUser(username: String, password: String): User {
        val user = userService.findUserByUsername(username)
        val passwordHash = user?.let { userService.passwordHashOf(username) }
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
        loginThrottle.tryAcquire(username, clientAddress)?.let { throw LoginThrottledException(it) }
        val user = validateUser(username, password)
        loginThrottle.succeeded(username, clientAddress)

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
        const val INVALID_REFRESH_TOKEN = "Invalid refresh token"
        const val TOKEN_INSERT_FAILED = "Something went wrong inserting the refresh token."

        val DUMMY_PASSWORD_HASH: String = BCrypt.withDefaults()
            .hashToString(PASSWORD_HASH_COST, UUID.randomUUID().toString().toCharArray())
    }
}
