package dev.dertyp.services

import dev.dertyp.DbDialect
import dev.dertyp.TestDatabase
import dev.dertyp.config.ServerConfig
import dev.dertyp.data.User
import dev.dertyp.db.RefreshTokenTable
import dev.dertyp.db.ScheduledTaskLogTable
import dev.dertyp.migrations.custom.HashRefreshTokens
import io.ktor.server.config.MapApplicationConfig
import io.mockk.coEvery
import io.mockk.mockk
import dev.dertyp.db.SessionTable
import dev.dertyp.db.UserTable
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours

class RefreshTokenServiceTest {
    private lateinit var database: Database
    private lateinit var service: RefreshTokenService
    private val userId = UUID.randomUUID()

    fun setup(dialect: DbDialect, vararg extraTables: Table) {
        database = TestDatabase.connect(dialect, "refresh_token_test", UserTable, SessionTable, RefreshTokenTable, *extraTables)
        transaction(database) {
            UserTable.insert {
                it[id] = userId
                it[username] = "test"
                it[passwordHash] = "hash"
            }
        }
        service = RefreshTokenService()
    }

    @AfterEach
    fun tearDown() {
        stopKoin()
        TestDatabase.cleanUp()
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `createToken should store token in database`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val token = "some-token"
        val sessionId = UUID.randomUUID()

        transaction(database) {
            SessionTable.insert {
                it[id] = sessionId
                it[this.userId] = this@RefreshTokenServiceTest.userId
                it[userAgent] = "test"
                it[ipAddress] = "127.0.0.1"
                it[lastActive] = Instant.now().toEpochMilli()
                it[isActive] = true
            }
        }

        val created = service.createToken(userId, 30.days, token, sessionId)
        assertNotNull(created)
        assertEquals(RefreshTokenService.hash(token), created?.tokenHash)
        assertEquals(userId, created?.userId)

        val fetched = service.byToken(token)
        assertEquals(created?.id, fetched?.id)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `validByToken should only return valid tokens`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val token = "valid-token"
        service.createToken(userId, 1.hours, token, null)

        val valid = service.validByToken(token)
        assertNotNull(valid)

        val expiredToken = "expired-token"
        transaction(database) {
            RefreshTokenTable.insert {
                it[RefreshTokenTable.userId] = this@RefreshTokenServiceTest.userId
                it[RefreshTokenTable.expiresAt] = Instant.now().minusMillis(1000).toEpochMilli()
                it[RefreshTokenTable.tokenHash] = RefreshTokenService.hash(expiredToken)
                it[isRevoked] = false
            }
        }
        assertNull(service.validByToken(expiredToken))

        val revoked = "revoked-token"
        val revokedToken = service.createToken(userId, 1.hours, revoked, null)
        transaction(database) {
            RefreshTokenTable.update({ RefreshTokenTable.id eq revokedToken?.id }) {
                it[isRevoked] = true
            }
        }
        assertNull(service.validByToken(revoked))
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `invalidateToken should delete the token`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val token = "to-be-deleted"
        service.createToken(userId, 1.hours, token, null)
        assertNotNull(service.byToken(token))

        service.invalidateToken(userId, token)
        assertNull(service.byToken(token))
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `getSessionId should return correct sessionId`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val sessionId = UUID.randomUUID()
        val token = "session-token"

        transaction(database) {
            SessionTable.insert {
                it[id] = sessionId
                it[this.userId] = this@RefreshTokenServiceTest.userId
                it[userAgent] = "test"
                it[ipAddress] = "127.0.0.1"
                it[lastActive] = Instant.now().toEpochMilli()
                it[isActive] = true
            }
        }

        service.createToken(userId, 1.hours, token, sessionId)
        assertEquals(sessionId, service.getSessionId(token))
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `tokens are stored as their sha256 hash and found by the presented token`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val token = "presented-token"
        service.createToken(userId, 1.hours, token, null)

        val stored = transaction(database) {
            RefreshTokenTable.selectAll().single()[RefreshTokenTable.tokenHash]
        }
        assertNotEquals(token, stored)
        assertEquals(sha256Hex(token), stored)
        assertTrue(RefreshTokenService.isHash(stored))
        assertNotNull(service.validByToken(token))
        assertNull(service.validByToken(stored))
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a refresh rotates the presented token`(dialect: DbDialect): Unit = runBlocking {
        val authService = setupAuth(dialect)
        val sessionId = insertSession()
        val first = jwtService.generateToken(user, sessionId)!!

        val second = authService.refreshToken(first.refreshToken)

        assertNotEquals(first.refreshToken, second.refreshToken)
        val presented = service.byToken(first.refreshToken)!!
        assertTrue(presented.isRevoked)
        assertNotNull(revokedAt(first.refreshToken))
        assertFalse(service.byToken(second.refreshToken)!!.isRevoked)
        assertEquals(sessionId, service.getSessionId(second.refreshToken))
        assertTrue(sessionService.isSessionActive(sessionId))
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a revoked token still refreshes within the grace window`(dialect: DbDialect): Unit = runBlocking {
        val authService = setupAuth(dialect)
        val sessionId = insertSession()
        val first = jwtService.generateToken(user, sessionId)!!

        val second = authService.refreshToken(first.refreshToken)
        val parallel = authService.refreshToken(first.refreshToken)

        assertNotEquals(second.refreshToken, parallel.refreshToken)
        assertTrue(sessionService.isSessionActive(sessionId))
        assertEquals(sessionId, service.getSessionId(parallel.refreshToken))
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `reuse of a revoked token after the grace window deactivates the session`(dialect: DbDialect): Unit = runBlocking {
        val authService = setupAuth(dialect)
        val sessionId = insertSession()
        val first = jwtService.generateToken(user, sessionId)!!
        val second = authService.refreshToken(first.refreshToken)
        val outsideGrace = Instant.now().toEpochMilli() - RefreshTokenService.REUSE_GRACE.inWholeMilliseconds - 1_000
        transaction(database) {
            RefreshTokenTable.update({ RefreshTokenTable.tokenHash eq RefreshTokenService.hash(first.refreshToken) }) {
                it[revokedAt] = outsideGrace
            }
        }

        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { authService.refreshToken(first.refreshToken) }
        }
        assertFalse(sessionService.isSessionActive(sessionId))
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { authService.refreshToken(second.refreshToken) }
        }
        assertNull(jwtService.validateToken(second.token))
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `unknown and expired tokens are rejected without touching the session`(dialect: DbDialect): Unit = runBlocking {
        val authService = setupAuth(dialect)
        val sessionId = insertSession()

        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { authService.refreshToken("unknown") }
        }
        assertEquals(RefreshTokenRedemption.Rejected, service.redeem("unknown"))
        assertTrue(sessionService.isSessionActive(sessionId))
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `the backfill migration hashes stored plain tokens once`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect, ScheduledTaskLogTable)
        startKoin { modules(module { single { ScheduledTaskLogService() } }) }
        val plain = "a".repeat(255)
        val alreadyHashed = "new-token"
        transaction(database) {
            RefreshTokenTable.insert {
                it[RefreshTokenTable.userId] = this@RefreshTokenServiceTest.userId
                it[RefreshTokenTable.expiresAt] = Instant.now().plusSeconds(3600).toEpochMilli()
                it[RefreshTokenTable.tokenHash] = plain
            }
        }
        service.createToken(userId, 1.hours, alreadyHashed, null)

        HashRefreshTokens().migrate()
        HashRefreshTokens().migrate()

        val stored = transaction(database) {
            RefreshTokenTable.selectAll().map { it[RefreshTokenTable.tokenHash] }.toSet()
        }
        assertEquals(setOf(sha256Hex(plain), sha256Hex(alreadyHashed)), stored)
        assertNotNull(service.validByToken(plain))
        assertNotNull(service.validByToken(alreadyHashed))
    }

    private val user = User(id = userId, username = "test")
    private val userService = mockk<UserService>()
    private val sessionService = SessionService()
    private val jwtService = JwtService(
        ServerConfig(
            MapApplicationConfig(
                "jwt.audience" to "test-audience",
                "jwt.issuer" to "test-issuer",
                "jwt.realm" to "test-realm",
                "jwt.secret" to "test-secret-key-must-be-long-enough-for-hmac-sha-256-verification",
            )
        ),
        userService,
        RefreshTokenService(),
        sessionService,
    )

    private fun setupAuth(dialect: DbDialect): AuthService {
        setup(dialect)
        coEvery { userService.findUserById(userId) } returns user
        coEvery { userService.findUserByUsername(user.username) } returns user
        startKoin {
            modules(module {
                single { sessionService }
                single { LoginThrottle() }
            })
        }
        return AuthService(userService, jwtService, service)
    }

    private fun insertSession(): UUID {
        val sessionId = UUID.randomUUID()
        transaction(database) {
            SessionTable.insert {
                it[id] = sessionId
                it[this.userId] = this@RefreshTokenServiceTest.userId
                it[userAgent] = "test"
                it[ipAddress] = "127.0.0.1"
                it[lastActive] = Instant.now().toEpochMilli()
                it[isActive] = true
            }
        }
        return sessionId
    }

    private fun revokedAt(token: String): Long? = transaction(database) {
        RefreshTokenTable.selectAll()
            .where { RefreshTokenTable.tokenHash eq RefreshTokenService.hash(token) }
            .single()[RefreshTokenTable.revokedAt]
    }

    private fun sha256Hex(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
}
