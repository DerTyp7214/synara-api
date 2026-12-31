package dev.dertyp.services

import at.favre.lib.crypto.bcrypt.BCrypt
import dev.dertyp.config.ServerConfig
import dev.dertyp.data.AuthenticationResponse
import dev.dertyp.data.User
import io.ktor.server.config.MapApplicationConfig
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import java.util.Date
import java.util.UUID

class AuthServiceTest {
    private val userService = mockk<UserService>()
    private val jwtService = mockk<JwtService>()
    private val refreshTokenService = mockk<RefreshTokenService>()
    private val sessionService = mockk<SessionService>()
    private val service = AuthService(userService, jwtService, refreshTokenService)

    private val user = User(UUID.randomUUID(), "testuser")
    private val sessionId = UUID.randomUUID()
    private val response = AuthenticationResponse("token", "refresh", Date())

    @BeforeEach
    fun setUp() {
        startKoin {
            modules(module {
                single { sessionService }
                single { LoginThrottle() }
                single { ServerConfig(MapApplicationConfig()) }
            })
        }
        coEvery { userService.findUserByUsername(any()) } returns null
        coEvery { userService.findUserByUsername("testuser") } returns user
        coEvery { userService.passwordHashOf("testuser") } returns HASH
        coEvery { sessionService.createSession(user.id, any(), any()) } returns sessionId
        coEvery { jwtService.generateToken(user, sessionId) } returns response
    }

    @AfterEach
    fun tearDown() {
        stopKoin()
    }

    @Test
    fun `validateUser should return user if password matches`(): Unit = runBlocking {
        assertEquals(user.id, service.validateUser("testuser", PASSWORD).id)
    }

    @Test
    fun `validateUser should throw if password incorrect`() {
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { service.validateUser("testuser", "wrong") }
        }
    }

    @Test
    fun `the dummy hash has the cost of real password hashes`() {
        val result = BCrypt.verifyer().verify("anything".toCharArray(), AuthService.DUMMY_PASSWORD_HASH)
        assertTrue(result.validFormat)
        assertEquals(AuthService.PASSWORD_HASH_COST, result.details.cost)
    }

    @Test
    fun `an unknown user is checked against the dummy hash`() {
        val dummy = AuthService.DUMMY_PASSWORD_HASH
        val verifyer = spyk(BCrypt.verifyer())
        mockkStatic(BCrypt::class)
        try {
            every { BCrypt.verifyer() } returns verifyer

            val error = assertThrows(IllegalArgumentException::class.java) {
                runBlocking { service.validateUser("nobody", PASSWORD) }
            }
            assertEquals(AuthService.INVALID_CREDENTIALS, error.message)
            verify(exactly = 1) { verifyer.verify(any<CharArray>(), dummy as CharSequence) }
        } finally {
            unmockkStatic(BCrypt::class)
        }
    }

    @Test
    fun `a user without a password hash is checked against the dummy hash`() {
        coEvery { userService.passwordHashOf("testuser") } returns null
        val dummy = AuthService.DUMMY_PASSWORD_HASH
        val verifyer = spyk(BCrypt.verifyer())
        mockkStatic(BCrypt::class)
        try {
            every { BCrypt.verifyer() } returns verifyer

            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { service.validateUser("testuser", PASSWORD) }
            }
            verify(exactly = 1) { verifyer.verify(any<CharArray>(), dummy as CharSequence) }
        } finally {
            unmockkStatic(BCrypt::class)
        }
    }

    @Test
    fun `login creates a session with the client address and issues tokens`(): Unit = runBlocking {
        val result = service.login("testuser", PASSWORD, "203.0.113.7", "agent")

        assertSame(response, result)
        coVerify(exactly = 1) { sessionService.createSession(user.id, "agent", "203.0.113.7") }
    }

    @Test
    fun `five failed logins refuse the next attempt from that address without checking the password`() {
        repeat(5) {
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { service.login("TestUser", "wrong", "203.0.113.7", "agent") }
            }
        }

        val refused = assertThrows(LoginThrottledException::class.java) {
            runBlocking { service.login("testuser", PASSWORD, "203.0.113.7", "agent") }
        }
        assertTrue(refused.retryAfterSeconds >= 1)
        coVerify(exactly = 0) { sessionService.createSession(any(), any(), any()) }
    }

    @Test
    fun `failed logins from another address do not lock the user out`(): Unit = runBlocking {
        repeat(10) {
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { service.login("testuser", "wrong", "198.51.100.66", "agent") }
            }
        }

        assertSame(response, service.login("testuser", PASSWORD, "203.0.113.7", "agent"))
        coVerify(exactly = 1) { sessionService.createSession(user.id, "agent", "203.0.113.7") }
    }

    @Test
    fun `a successful login resets the failure counter`(): Unit = runBlocking {
        repeat(4) {
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { service.login("testuser", "wrong", "203.0.113.7", "agent") }
            }
        }
        service.login("testuser", PASSWORD, "203.0.113.7", "agent")
        repeat(4) {
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { service.login("testuser", "wrong", "203.0.113.7", "agent") }
            }
        }

        assertSame(response, service.login("testuser", PASSWORD, "203.0.113.7", "agent"))
    }

    private companion object {
        const val PASSWORD = "securepassword"
        val HASH: String = BCrypt.withDefaults().hashToString(4, PASSWORD.toCharArray())
    }
}
