package dev.dertyp.services

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import dev.dertyp.config.ServerConfig
import dev.dertyp.data.User
import io.ktor.server.application.ApplicationEnvironment
import io.ktor.server.config.ApplicationConfig
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.Date
import java.util.UUID

class JwtServiceTest {
    private val environment = mockk<ApplicationEnvironment>()
    private val userService = mockk<UserService>()
    private val refreshTokenService = mockk<RefreshTokenService>()
    private val sessionService = mockk<SessionService>()

    private lateinit var jwtService: JwtService

    @BeforeEach
    fun setup() {
        val config = mockk<ApplicationConfig>()
        every { environment.config } returns config
        every { config.property("jwt.audience").getString() } returns "test-audience"
        every { config.property("jwt.issuer").getString() } returns "test-issuer"
        every { config.property("jwt.realm").getString() } returns "test-realm"
        every { config.property("jwt.secret").getString() } returns "test-secret"

        jwtService = JwtService(ServerConfig(environment.config), userService, refreshTokenService, sessionService)
    }

    @AfterEach
    fun tearDown() {
        unmockkAll()
    }

    @Test
    fun `generateToken and validateToken should work for active session`() = runBlocking {
        val user = User(id = UUID.randomUUID(), username = "testuser")
        val sessionId = UUID.randomUUID()

        coEvery { refreshTokenService.createToken(any(), any(), any(), any()) } returns mockk()

        val authResponse = jwtService.generateToken(user, sessionId)
        assertNotNull(authResponse)
        val token = authResponse!!.token

        coEvery { userService.findUserByUsername("testuser") } returns user
        coEvery { sessionService.isSessionActive(sessionId) } returns true
        coEvery { sessionService.sessionBelongsTo(sessionId, user.id) } returns true

        val principal = jwtService.validateToken(token)
        assertNotNull(principal)
        assertEquals("testuser", principal!!.payload.getClaim("usr").asString())
    }

    @Test
    fun `validateToken should return null for inactive session`() = runBlocking {
        val user = User(id = UUID.randomUUID(), username = "testuser")
        val sessionId = UUID.randomUUID()

        coEvery { refreshTokenService.createToken(any(), any(), any(), any()) } returns mockk()

        val authResponse = jwtService.generateToken(user, sessionId)
        val token = authResponse!!.token

        coEvery { userService.findUserByUsername("testuser") } returns user
        coEvery { sessionService.isSessionActive(sessionId) } returns false
        coEvery { sessionService.sessionBelongsTo(sessionId, user.id) } returns true

        val principal = jwtService.validateToken(token)
        assertNull(principal)
    }

    @Test
    fun `validateToken rejects a session that belongs to another user than usr`(): Unit = runBlocking {
        val owner = User(id = UUID.randomUUID(), username = "owner")
        val admin = User(id = UUID.randomUUID(), username = "admin")
        val sessionId = UUID.randomUUID()
        val token = JWT.create()
            .withAudience("test-audience")
            .withIssuer("test-issuer")
            .withClaim(JwtService.CLAIM_USERNAME, admin.username)
            .withClaim(JwtService.CLAIM_SESSION, sessionId.toString())
            .withExpiresAt(Date(System.currentTimeMillis() + 60_000))
            .sign(Algorithm.HMAC256("test-secret"))

        coEvery { userService.findUserByUsername(admin.username) } returns admin
        coEvery { sessionService.isSessionActive(sessionId) } returns true
        coEvery { sessionService.sessionBelongsTo(sessionId, admin.id) } returns false
        coEvery { sessionService.sessionBelongsTo(sessionId, owner.id) } returns true

        assertNull(jwtService.validateToken(token))
    }

    @Test
    fun `validateToken rejects a token whose usr names no user`(): Unit = runBlocking {
        val user = User(id = UUID.randomUUID(), username = "gone")
        val sessionId = UUID.randomUUID()
        coEvery { refreshTokenService.createToken(any(), any(), any(), any()) } returns mockk()
        val token = jwtService.generateToken(user, sessionId)!!.token

        coEvery { userService.findUserByUsername("gone") } returns null
        coEvery { sessionService.isSessionActive(sessionId) } returns true

        assertNull(jwtService.validateToken(token))
    }

    @Test
    fun `the auth skip list holds exactly the sync callback routes`() {
        assertEquals(
            ISyncService.SyncServiceType.entries.map { "/sync/${it.name}/callback" }.toSet(),
            JwtService.UNAUTHENTICATED_PATHS
        )
        assertTrue("/sync/tidal/callback" in JwtService.UNAUTHENTICATED_PATHS)
        assertFalse("/x/callback" in JwtService.UNAUTHENTICATED_PATHS)
        assertFalse("/proxy/anything" in JwtService.UNAUTHENTICATED_PATHS)
    }
}
