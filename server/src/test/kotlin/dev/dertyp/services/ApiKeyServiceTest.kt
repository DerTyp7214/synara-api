package dev.dertyp.services

import dev.dertyp.DbDialect
import dev.dertyp.TestDatabase
import dev.dertyp.core.sha256
import dev.dertyp.data.User
import dev.dertyp.data.UserCapability
import dev.dertyp.db.ApiKeyTable
import dev.dertyp.db.UserTable
import dev.dertyp.core.db.dbQuery
import dev.dertyp.plugins.ApiKeyScope
import dev.dertyp.services.credentials.CredentialCipher
import io.ktor.server.config.MapApplicationConfig
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.koin.test.KoinTest
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ApiKeyServiceTest : KoinTest {

    private val userService = mockk<UserService>()
    private val cipher = CredentialCipher(MapApplicationConfig("credentials.encryptionKey" to "test-key"))
    private val userId = UUID.randomUUID()

    private fun setup(dialect: DbDialect) = runBlocking {
        TestDatabase.connect(dialect, "api_key_test", UserTable, ApiKeyTable)
        dbQuery {
            UserTable.insert {
                it[id] = userId
                it[username] = "tester"
                it[passwordHash] = "x"
            }
        }
        coEvery { userService.findUserById(userId) } returns mockk<User> { every { id } returns userId }

        startKoin {
            modules(module {
                single { userService }
                single { ApiKeyScopeRegistry() }
                single { ApiPermissionCatalogue() }
                single { cipher }
            })
        }
    }

    @AfterEach
    fun tearDown() {
        stopKoin()
        TestDatabase.cleanUp()
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `created key resolves to its user and stores only a hash`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val service = ApiKeyService()

        val raw = service.createKey(userId, "mpv", listOf(ApiKeyScope.Radio.id))
        assertTrue(raw.startsWith("synara_"), "key should carry the identifying prefix")

        val resolved = service.resolveUser(raw, ApiKeyScope.Radio)
        assertEquals(userId, resolved?.id, "valid key resolves to the owning user")

        val storedHash = dbQuery { ApiKeyTable.selectAll().single()[ApiKeyTable.keyHash] }
        assertNotEquals(raw, storedHash)
        assertEquals(raw.toByteArray().sha256(), storedHash)

        assertNull(service.resolveUser("synara_wrongkey", ApiKeyScope.Radio), "unknown key resolves to nothing")
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `revoked key stops resolving`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val service = ApiKeyService()

        val raw = service.createKey(userId, "mpv", listOf(ApiKeyScope.Radio.id))
        val keyId = dbQuery { ApiKeyTable.selectAll().single()[ApiKeyTable.id].value }

        assertTrue(service.revokeKey(keyId, userId))
        assertNull(service.resolveUser(raw, ApiKeyScope.Radio), "revoked key must not authenticate")

        val keys = service.listKeys(userId)
        assertEquals(1, keys.size)
        assertTrue(keys.single().isRevoked)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `expired key does not resolve`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val service = ApiKeyService()

        val raw = "synara_expired"
        dbQuery {
            ApiKeyTable.insert {
                it[keyHash] = raw.toByteArray().sha256()
                it[ApiKeyTable.userId] = this@ApiKeyServiceTest.userId
                it[label] = "old"
                it[expiresAt] = System.currentTimeMillis() - 1000
                it[scopes] = ApiKeyScope.Radio.id
            }
        }
        assertNull(service.resolveUser(raw, ApiKeyScope.Radio), "expired key must not authenticate")
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `keys only resolve for scopes they hold`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val service = ApiKeyService()

        val raw = service.createKey(userId, "radio remote", listOf(ApiKeyScope.Radio.id))
        assertEquals(userId, service.resolveUser(raw, ApiKeyScope.Radio)?.id)
        assertNull(
            service.resolveUser(raw, ApiKeyScope.Plugin("subsonic", "subsonic", "n", "d")),
            "key must not satisfy scopes it was not granted",
        )
        assertEquals(listOf(ApiKeyScope.Radio.id), service.listKeys(userId).single().scopes)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `stored key string is retrievable by its owner`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val service = ApiKeyService()

        val raw = service.createKey(userId, "mpv", listOf(ApiKeyScope.Radio.id))
        val keyId = dbQuery { ApiKeyTable.selectAll().single()[ApiKeyTable.id].value }

        assertEquals(raw, service.getKeyString(keyId, userId))
        assertNull(service.getKeyString(keyId, UUID.randomUUID()), "other users must not read the secret")

        val legacyId = UUID.randomUUID()
        dbQuery {
            ApiKeyTable.insert {
                it[id] = legacyId
                it[keyHash] = "legacy".toByteArray().sha256()
                it[ApiKeyTable.userId] = this@ApiKeyServiceTest.userId
                it[label] = "legacy"
                it[scopes] = ApiKeyScope.Radio.id
            }
        }
        assertNull(service.getKeyString(legacyId, userId), "legacy keys have no stored secret")
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `stored key string is encrypted at rest`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val service = ApiKeyService()

        val raw = service.createKey(userId, "mpv", listOf(ApiKeyScope.Radio.id))
        val row = dbQuery { ApiKeyTable.selectAll().single() }
        val stored = row[ApiKeyTable.rawKey]!!

        assertTrue(cipher.isEncrypted(stored))
        assertFalse(stored.contains(raw))
        assertEquals(raw, cipher.decrypt(row[ApiKeyTable.keyHash], stored))
        assertEquals(raw, service.getKeyString(row[ApiKeyTable.id].value, userId))
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `unregistered scopes are rejected at creation`(dialect: DbDialect) = runBlocking {
        setup(dialect)
        val service = ApiKeyService()
        val error = runCatching { service.createKey(userId, "bad", listOf("does-not-exist")) }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException, "unknown scope must be rejected")
    }

    private fun owner(isAdmin: Boolean = false, capabilities: List<UserCapability> = emptyList()): User {
        val user = User(id = userId, username = "tester", isAdmin = isAdmin, capabilities = capabilities)
        coEvery { userService.findUserById(userId) } returns user
        return user
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `unknown api grants are rejected at creation`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        owner(isAdmin = true)
        val service = ApiKeyService()

        listOf("api:nope", "api:scheduledTaskConfiguration.nope", "api:apiKey", "api:apiKey.listApiKeys", "api:auth").forEach { scope ->
            val error = runCatching { service.createKey(userId, "bad", listOf(scope)) }.exceptionOrNull()
            assertTrue(error is IllegalArgumentException, "$scope must be rejected")
        }
        assertTrue(service.listKeys(userId).isEmpty(), "no key may be stored for rejected grants")
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `api grants beyond the rights of the owner are rejected`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        owner(capabilities = listOf(UserCapability.EDIT))
        val service = ApiKeyService()

        listOf(
            "api:scheduledTaskConfiguration",
            "api:scheduledTaskConfiguration:read",
            "api:scheduledTaskConfiguration.triggerTask",
            "api:album.deleteAlbums",
        ).forEach { scope ->
            val error = runCatching { service.createKey(userId, "too much", listOf("api:album:read", scope)) }.exceptionOrNull()
            assertTrue(error is IllegalArgumentException, "$scope must be rejected")
        }
        assertTrue(service.listKeys(userId).isEmpty(), "no key may be stored for rejected grants")
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `grantable api grants are stored next to registered scopes`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        owner(capabilities = listOf(UserCapability.EDIT))
        val service = ApiKeyService()
        val scopes = listOf(ApiKeyScope.Radio.id, "api:album", "api:podcast:read", "api:album.updateAlbum")

        val raw = service.createKey(userId, "script", scopes)

        assertEquals(scopes, service.listKeys(userId).single().scopes)
        val resolved = service.resolveKey(raw)
        assertEquals(userId, resolved?.user?.id)
        assertEquals(scopes.toSet(), resolved?.scopes)
        assertEquals(service.listKeys(userId).single().id, resolved?.id)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `admins can grant admin only services`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        owner(isAdmin = true)
        val service = ApiKeyService()

        val raw = service.createKey(userId, "task monitor", listOf("api:scheduledTaskConfiguration:read"))

        assertEquals(setOf("api:scheduledTaskConfiguration:read"), service.resolveKey(raw)?.scopes)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `resolveKey ignores revoked expired and unknown keys`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        owner()
        val service = ApiKeyService()

        val raw = service.createKey(userId, "script", listOf("api:album:read"))
        val keyId = dbQuery { ApiKeyTable.selectAll().single()[ApiKeyTable.id].value }
        assertEquals(userId, service.resolveKey(raw)?.user?.id)

        assertTrue(service.revokeKey(keyId, userId))
        assertNull(service.resolveKey(raw), "revoked key must not authenticate")

        val expired = "synara_expired_rest"
        dbQuery {
            ApiKeyTable.insert {
                it[keyHash] = expired.toByteArray().sha256()
                it[ApiKeyTable.userId] = this@ApiKeyServiceTest.userId
                it[label] = "old"
                it[expiresAt] = System.currentTimeMillis() - 1000
                it[scopes] = "api:album:read"
            }
        }
        assertNull(service.resolveKey(expired), "expired key must not authenticate")
        assertNull(service.resolveKey("synara_unknown"), "unknown key resolves to nothing")
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `listing permissions marks what the owner can grant`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val user = owner()
        val service = ApiKeyService()

        val permissions = service.apiPermissions(user)

        val tasks = permissions.single { it.service == "scheduledTaskConfiguration" }
        assertTrue(tasks.methods.none { it.grantable })
        assertTrue(permissions.single { it.service == "album" }.methods.single { it.function == "byId" }.grantable)
        assertTrue(permissions.none { it.service == "apiKey" })
    }
}
