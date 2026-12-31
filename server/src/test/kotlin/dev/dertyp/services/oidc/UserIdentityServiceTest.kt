package dev.dertyp.services.oidc

import dev.dertyp.DbDialect
import dev.dertyp.TestDatabase
import dev.dertyp.config.ServerConfig
import dev.dertyp.data.User
import dev.dertyp.data.UserCapability
import dev.dertyp.db.ImageTable
import dev.dertyp.db.UserCapabilityTable
import dev.dertyp.db.UserIdentityTable
import dev.dertyp.db.UserTable
import dev.dertyp.services.UserService
import io.ktor.server.config.MapApplicationConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UserIdentityServiceTest {
    private val clock = MovableClock()
    private val userService = UserService()
    private lateinit var database: Database
    private lateinit var config: ServerConfig
    private lateinit var service: UserIdentityService

    private fun setup(dialect: DbDialect, vararg settings: Pair<String, String>) {
        database = TestDatabase.connect(dialect, "user_identity", ImageTable, UserTable, UserCapabilityTable, UserIdentityTable)
        config = ServerConfig(
            MapApplicationConfig(
                "oidc.issuer" to ISSUER,
                "oidc.clientId" to "synara",
                "oidc.publicUrl" to "https://music.example.com",
                *settings,
            )
        )
        service = UserIdentityService(config, userService, clock)
    }

    @AfterEach
    fun tearDown() {
        TestDatabase.cleanUp()
    }

    private fun addUser(name: String, admin: Boolean = false, password: String = "hash", vararg held: UserCapability): UUID =
        transaction(database) {
            val id = UserTable.insert {
                it[username] = name
                it[isAdmin] = admin
                it[passwordHash] = password
            }[UserTable.id].value
            held.forEach { capability ->
                UserCapabilityTable.insert {
                    it[userId] = id
                    it[UserCapabilityTable.capability] = capability
                }
            }
            id
        }

    private fun identity(subject: String = "subject-1", username: String? = "alice", groups: Set<String>? = null) =
        OidcIdentity(ISSUER, subject, username ?: subject, username, "Alice Example", groups)

    private suspend fun signIn(identity: OidcIdentity): User = service.signIn(config.oidc!!, identity)

    private fun assertRefused(error: OidcError, identity: OidcIdentity) {
        assertEquals(error, assertFailsWith<OidcException> { runBlocking { signIn(identity) } }.error)
    }

    private fun userCount(): Long = transaction(database) { UserTable.selectAll().count() }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `an identity that is not linked is refused, whatever its user name`(dialect: DbDialect) {
        setup(dialect)
        addUser("alice")
        assertRefused(OidcError.NOT_LINKED, identity())
        assertRefused(OidcError.NOT_LINKED, identity(username = "bob"))
        assertEquals(1, userCount())
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `an identity is found by issuer and subject only`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val alice = addUser("alice")
        assertEquals(LinkResult.LINKED, service.link(alice, identity(username = "renamed")))
        assertEquals(alice, signIn(identity(username = "bob")).id)
        assertEquals("bob", service.identityOf(alice)!!.label)
        assertRefused(OidcError.NOT_LINKED, identity(subject = "SUBJECT-1"))
        assertRefused(OidcError.NOT_LINKED, identity().copy(issuer = "https://other.example.com"))
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `an account is created when that is on`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect, "oidc.createAccounts" to "true")
        val created = signIn(identity(groups = setOf("admins")))
        assertEquals("alice", created.username)
        assertEquals("Alice Example", created.displayName)
        assertFalse(created.isAdmin)
        assertTrue(created.capabilities.isEmpty())
        assertEquals("", userService.passwordHashOf("alice"))
        assertFalse(service.allIdentities().single().hasPassword)
        assertEquals(clock.millis(), service.identityOf(created.id)!!.lastLoginAt)
        assertEquals(created.id, signIn(identity()).id)
        assertEquals(1, userCount())
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a taken or missing user name creates no account`(dialect: DbDialect) {
        setup(dialect, "oidc.createAccounts" to "true")
        addUser("Alice")
        assertRefused(OidcError.USERNAME_TAKEN, identity())
        assertRefused(OidcError.USERNAME_TAKEN, identity(username = "Alice"))
        assertRefused(OidcError.USERNAME_MISSING, identity(username = null))
        assertEquals(1, userCount())
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a name that only looks different is taken`(dialect: DbDialect) {
        setup(dialect, "oidc.createAccounts" to "true")
        listOf("\u00C4nne", "\uFF42ob", "O\u0308zlem", "\u0418\u0432\u0430\u043D").forEach { addUser(it) }
        listOf(
            "\u00E4nne", "A\u0308NNE", "bob", "BOB", "\uFF22\uFF4F\uFF42", "\u00F6zlem", "\u0438\u0432\u0430\u043D", "  bob\u00A0"
        ).forEach { assertRefused(OidcError.USERNAME_TAKEN, identity(username = it)) }
        assertEquals(4, userCount())
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a name with invisible characters or odd spaces is unusable`(dialect: DbDialect) {
        setup(dialect, "oidc.createAccounts" to "true")
        listOf(
            "al\u200Bice", "al\u202Eice", "\uFEFFalice", "al\u0007ice", "al\u2028ice", "al\u2029ice", "al\uE000ice",
            "al\u0378ice", "al\uD800ice", "al\u1680ice", " ", "\u3000", "a".repeat(256),
        ).forEach { assertRefused(OidcError.USERNAME_MISSING, identity(username = it)) }
        assertEquals(0, userCount())
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `an account gets the normalized name`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect, "oidc.createAccounts" to "true")
        assertEquals("J\u00F6rg M", signIn(identity(username = " \uFF2Ao\u0308rg\u00A0M ")).username)
        assertEquals("\u674E\u660E", signIn(identity("subject-2", "\u674E\u660E")).username)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `parallel first sign-ins create one account`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect, "oidc.createAccounts" to "true")
        val users = List(4) { async(Dispatchers.IO) { runCatching { signIn(identity()) }.getOrNull() } }.awaitAll()
        assertEquals(1, userCount())
        assertEquals(1, users.filterNotNull().map { it.id }.distinct().size)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `mapped rights follow the groups and others stay untouched`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect, "oidc.adminGroups" to "admins, owners", "oidc.capabilityGroups" to "EDIT=editors,staff;DELETE=staff")
        addUser("root", admin = true)
        val alice = addUser("alice", held = arrayOf(UserCapability.IMPORT, UserCapability.DELETE))
        service.link(alice, identity())

        val granted = signIn(identity(groups = setOf("owners", "editors")))
        assertTrue(granted.isAdmin)
        assertEquals(setOf(UserCapability.IMPORT, UserCapability.EDIT), granted.capabilities.toSet())

        val staff = signIn(identity(groups = setOf("staff")))
        assertFalse(staff.isAdmin)
        assertEquals(setOf(UserCapability.IMPORT, UserCapability.EDIT, UserCapability.DELETE), staff.capabilities.toSet())

        val none = signIn(identity(groups = null))
        assertFalse(none.isAdmin)
        assertEquals(setOf(UserCapability.IMPORT), none.capabilities.toSet())
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `rights that are not mapped are never touched`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val alice = addUser("alice", admin = true, held = arrayOf(UserCapability.EDIT))
        addUser("root", admin = true)
        service.link(alice, identity())
        val user = signIn(identity(groups = setOf("nothing")))
        assertTrue(user.isAdmin)
        assertEquals(listOf(UserCapability.EDIT), user.capabilities)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `the last admin is never demoted`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect, "oidc.adminGroups" to "admins")
        val alice = addUser("alice", admin = true)
        val bob = addUser("bob", admin = true)
        service.link(alice, identity())
        service.link(bob, identity("subject-2", "bob"))
        assertFalse(signIn(identity(groups = emptySet())).isAdmin)
        assertTrue(signIn(identity("subject-2", "bob", emptySet())).isAdmin)
        assertTrue(signIn(identity(groups = setOf("admins"))).isAdmin)
        assertFalse(signIn(identity("subject-2", "bob", emptySet())).isAdmin)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `parallel sign-ins never demote every admin`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect, "oidc.adminGroups" to "admins")
        val names = List(4) { "admin-$it" }
        repeat(5) {
            transaction(database) { UserTable.deleteWhere { isAdmin eq true } }
            names.forEach { name -> service.link(addUser(name, admin = true), identity("subject-$name", name)) }
            val signedIn = names.map { name ->
                async(Dispatchers.IO) { runCatching { signIn(identity("subject-$name", name, emptySet())) } }
            }.awaitAll()
            assertTrue(signedIn.any { it.isSuccess })
            assertNotNull(userService.findAdmin())
            if (dialect == DbDialect.POSTGRES) {
                assertTrue(signedIn.all { it.isSuccess })
                assertEquals(1, userService.queryUser().count { it.isAdmin })
            }
            transaction(database) { UserTable.deleteWhere { isAdmin eq false } }
        }
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `one identity belongs to one account and one account to one identity`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val alice = addUser("alice")
        val bob = addUser("bob")
        assertNull(service.linkConflict(alice, identity()))
        assertEquals(LinkResult.LINKED, service.link(alice, identity()))
        assertEquals(LinkResult.ACCOUNT_ALREADY_LINKED, service.link(alice, identity("subject-2")))
        assertEquals(LinkResult.IDENTITY_TAKEN, service.link(bob, identity()))
        assertEquals(LinkResult.ACCOUNT_MISSING, service.link(UUID.randomUUID(), identity("subject-3")))
        assertNull(service.identityOf(bob))
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `parallel links of one identity store it once`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val users = List(4) { addUser("user-$it") }
        val results = users.map { async(Dispatchers.IO) { runCatching { service.link(it, identity()) }.getOrNull() } }.awaitAll()
        assertEquals(1, results.count { it == LinkResult.LINKED })
        assertEquals(1, service.allIdentities().size)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a user disconnects only while a password still signs in`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val alice = addUser("alice")
        val bob = addUser("bob", password = "")
        service.link(alice, identity())
        service.link(bob, identity("subject-2", "bob"))
        assertEquals(UnlinkResult.NO_PASSWORD, service.unlinkOwn(userService.findUserById(bob)!!))
        assertEquals(UnlinkResult.UNLINKED, service.unlinkOwn(userService.findUserById(alice)!!))
        assertEquals(UnlinkResult.NOT_LINKED, service.unlinkOwn(userService.findUserById(alice)!!))
        assertEquals(listOf(bob), service.allIdentities().map { it.identity.userId })
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a user whose password is not accepted cannot disconnect`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect, "auth.passwordLogin" to "admins")
        val alice = addUser("alice")
        val root = addUser("root", admin = true)
        service.link(alice, identity())
        service.link(root, identity("subject-2", "root"))
        assertEquals(UnlinkResult.PASSWORD_LOGIN_OFF, service.unlinkOwn(userService.findUserById(alice)!!))
        assertEquals(UnlinkResult.UNLINKED, service.unlinkOwn(userService.findUserById(root)!!))
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `an admin lists and removes every link`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val alice = addUser("alice")
        val bob = addUser("bob", password = "")
        service.link(alice, identity())
        service.link(bob, identity("subject-2", "bob"))
        val links = service.allIdentities()
        assertEquals(listOf("alice" to true, "bob" to false), links.map { it.username to it.hasPassword })
        assertTrue(service.removeIdentity(links.last().identity.id))
        assertFalse(service.removeIdentity(links.last().identity.id))
        assertNull(service.identityOf(bob))
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a deleted account takes its link along`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        service.link(addUser("alice"), identity())
        transaction(database) { UserTable.deleteWhere { username eq "alice" } }
        assertTrue(service.allIdentities().isEmpty())
    }

    private companion object {
        const val ISSUER = "https://auth.example.com"
    }
}
