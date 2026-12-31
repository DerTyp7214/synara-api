package dev.dertyp.services.ui

import dev.dertyp.DbDialect
import dev.dertyp.TestDatabase
import dev.dertyp.core.ClientInfo
import dev.dertyp.core.HttpClientFactory
import dev.dertyp.core.UnauthorizedException
import dev.dertyp.data.ApiVersion
import dev.dertyp.data.User
import dev.dertyp.db.ImageTable
import dev.dertyp.db.UserCapabilityTable
import dev.dertyp.db.UserIdentityTable
import dev.dertyp.db.UserTable
import dev.dertyp.serializers.AppJson
import dev.dertyp.services.UserService
import dev.dertyp.services.intake.IntakeService
import dev.dertyp.services.oidc.*
import dev.dertyp.ui.*
import io.mockk.mockk
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.util.UUID
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class OidcContributionsTest {
    private val clock = MovableClock()
    private val provider = FakeOidcProvider(clock)
    private val httpClientFactory = HttpClientFactory()
    private val userService = UserService()
    private val registry = UiRegistry()
    private val translations = TranslationService(registry)
    private val uiService =
        UiService(registry, translations, PluginSettingsService(), UserHomeCardService(), IntakeService(translations))
    private lateinit var database: Database
    private lateinit var identities: UserIdentityService
    private lateinit var logins: OidcLoginService

    private fun setup(dialect: DbDialect, vararg settings: Pair<String, String>) {
        database = TestDatabase.connect(dialect, "oidc_ui", ImageTable, UserTable, UserCapabilityTable, UserIdentityTable)
        val config = provider.config(*settings)
        val providerClient = OidcProviderClient(config, httpClientFactory, clock)
        identities = UserIdentityService(config, userService, clock)
        logins = OidcLoginService(
            config, providerClient, OidcTokenVerifier(providerClient, clock), identities, userService, mockk(), clock
        )
        listOf(
            OidcEntryContribution(),
            OidcSettingsContribution(logins, identities),
            OidcAdminEntryContribution(),
            OidcAdminContribution(identities),
        ).forEach { registry.register(it, UiRegistry.SERVER_SOURCE) }
    }

    @AfterEach
    fun tearDown(): Unit = runBlocking {
        httpClientFactory.stopService()
        provider.close()
        TestDatabase.cleanUp()
    }

    private suspend fun addUser(name: String, admin: Boolean = false, password: String = "hash", display: String? = null): User {
        val id = transaction(database) {
            UserTable.insert {
                it[username] = name
                it[displayName] = display
                it[isAdmin] = admin
                it[passwordHash] = password
            }[UserTable.id].value
        }
        return assertNotNull(userService.findUserById(id))
    }

    private fun addIdentity(user: User, name: String, from: String = provider.issuer, signedInAt: Long? = null): UUID =
        transaction(database) {
            UserIdentityTable.insert {
                it[userId] = user.id
                it[issuer] = from
                it[subject] = "subject of $name"
                it[label] = name
                it[createdAt] = CREATED_AT
                it[lastLoginAt] = signedInAt
            }[UserIdentityTable.id].value
        }

    private fun storedIdentities(): Set<UUID> =
        transaction(database) { UserIdentityTable.selectAll().map { it[UserIdentityTable.id].value }.toSet() }

    private fun client(locale: String = "en") = ClientInfo(ApiVersion.CURRENT, UiSchemaVersion.CURRENT, locale)

    private fun text(key: String, vararg args: Pair<String, String>, locale: String = "en"): String {
        assertNotNull(translations.resolve(UiRegistry.SERVER_SOURCE, locale, key), key)
        return translations.translator(UiRegistry.SERVER_SOURCE, locale).t(key, *args)
    }

    private fun time(millis: Long): String =
        formatTime(
            ServerUiRenderScope(
                user = mockk(),
                context = UiContext(),
                i18n = translations.translator(UiRegistry.SERVER_SOURCE, "en"),
                settings = mockk(),
                clientSchemaVersion = UiSchemaVersion.CURRENT,
                account = mockk(),
                client = client(),
                call = null,
            ),
            millis,
        )

    private suspend fun page(user: User, id: String, locale: String = "en"): UiComponent =
        uiService.render(user, client(locale), id, UiContext()).root

    private suspend fun invoke(user: User, id: String, action: String, vararg values: Pair<String, UiValue>): UiInvokeResult =
        uiService.invoke(user, client(), id, action, UiInvokePayload(mapOf(*values)))

    private fun UiComponent.flatten(): List<UiComponent> = listOf(this) + when (this) {
        is UiComponent.Column -> children.flatMap { it.flatten() }
        is UiComponent.Card -> (children + actions).flatMap { it.flatten() }
        is UiComponent.EmptyState -> actions.flatMap { it.flatten() }
        else -> emptyList()
    }

    private fun UiComponent.cards(): List<UiComponent.Card> = flatten().filterIsInstance<UiComponent.Card>()

    private fun UiComponent.texts(): List<String> = flatten().filterIsInstance<UiComponent.Text>().map { it.text }

    private fun UiComponent.invokes(): List<UiAction.Invoke> =
        flatten().filterIsInstance<UiComponent.Button>().map { assertIs<UiAction.Invoke>(it.action) }

    private fun identityIdOf(action: UiAction.Invoke): UUID =
        UUID.fromString(action.params.getValue(OidcAdminContribution.FIELD_IDENTITY_ID).text)

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `the entries open their pages and only admins get the admin entry`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val alice = addUser("alice")
        val root = addUser("root", admin = true)

        val settings = uiService.renderSlot(alice, client(), UiSlots.SETTINGS, UiContext()).items.single()
        assertEquals(OidcEntryContribution.ID, settings.contributionId)
        assertEquals(UiAction.OpenPage(OidcSettingsContribution.ID), assertIs<UiComponent.ListItem>(settings.root).action)

        assertTrue(uiService.renderSlot(alice, client(), UiSlots.ADMIN_DASHBOARD, UiContext()).items.isEmpty())
        val admin = uiService.renderSlot(root, client(), UiSlots.ADMIN_DASHBOARD, UiContext()).items.single()
        assertEquals(OidcAdminEntryContribution.ID, admin.contributionId)
        assertEquals(UiAction.OpenPage(OidcAdminContribution.ID), assertIs<UiComponent.ListItem>(admin.root).action)

        assertEquals(
            setOf(OidcEntryContribution.ID, OidcSettingsContribution.ID),
            uiService.list(alice, client()).map { it.id }.toSet(),
        )
        assertEquals(4, uiService.list(root, client()).size)
        assertEquals(
            setOf(OidcSettingsContribution.ID, OidcAdminContribution.ID),
            uiService.list(root, client(), UiContributionKind.PAGE).map { it.id }.toSet(),
        )
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `connecting opens the provider and the open page follows the confirmation`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val alice = addUser("alice")
        val renders = uiService.subscribe(alice, client(), OidcSettingsContribution.ID).produceIn(this)
        val before = withTimeout(10.seconds) { renders.receive() }.root
        assertEquals(listOf(OidcSettingsContribution.ACTION_CONNECT), before.invokes().map { it.actionId })
        assertContains(before.texts(), text("oidc.explanation"))

        val result = invoke(alice, OidcSettingsContribution.ID, OidcSettingsContribution.ACTION_CONNECT)
        assertEquals(UiInvokeStatus.OK, result.status)
        val url = assertIs<UiAction.OpenUrl>(result.next).url
        assertEquals("${provider.issuer}/authorize", url.substringBefore('?'))
        assertTrue(storedIdentities().isEmpty())

        val confirmation = assertIs<OidcCallbackResult.ConfirmLink>(logins.handleCallback(provider.approve(url)))
        assertIs<OidcConfirmation.Linked>(logins.confirm(confirmation.form.token))
        val after = withTimeout(10.seconds) { renders.receive() }.root
        renders.cancel()

        assertEquals(listOf(OidcSettingsContribution.ACTION_DISCONNECT), after.invokes().map { it.actionId })
        assertEquals(alice.id, identities.allIdentities().single().identity.userId)
        assertContains(after.texts(), text("oidc.neverSignedIn"))
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a provider that is down gives an error and opens nothing`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val alice = addUser("alice")
        provider.statuses = mapOf(FakeOidcProvider.DISCOVERY to 503)

        val result = invoke(alice, OidcSettingsContribution.ID, OidcSettingsContribution.ACTION_CONNECT)

        assertEquals(UiInvokeStatus.ERROR, result.status)
        assertEquals(text("oidc.error.provider"), result.message)
        assertNull(result.next)
        assertEquals(1, provider.count(FakeOidcProvider.DISCOVERY))
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a linked user sees the identity and disconnects it`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val alice = addUser("alice")
        val bob = addUser("bob")
        val signedInAt = CREATED_AT + 86_400_000
        addIdentity(alice, "alice@provider", signedInAt = signedInAt)
        val other = addIdentity(bob, "bob@provider")

        val page = page(alice, OidcSettingsContribution.ID)
        val card = page.cards().single()
        assertEquals("alice@provider", card.title)
        assertEquals(provider.issuer, card.subtitle)
        assertEquals(
            listOf(
                text("oidc.connectedSince", "time" to time(CREATED_AT)),
                text("oidc.lastSignIn", "time" to time(signedInAt)),
            ),
            page.texts(),
        )
        val disconnect = page.invokes().single()
        assertEquals(OidcSettingsContribution.ACTION_DISCONNECT, disconnect.actionId)
        assertEquals(text("oidc.disconnectConfirm"), disconnect.confirmText)

        val again = invoke(alice, OidcSettingsContribution.ID, OidcSettingsContribution.ACTION_CONNECT)
        assertEquals(UiInvokeStatus.ERROR, again.status)
        assertEquals(text("oidc.error.alreadyConnected"), again.message)
        assertNull(again.next)
        assertTrue(provider.requests.isEmpty())

        val result = invoke(alice, OidcSettingsContribution.ID, OidcSettingsContribution.ACTION_DISCONNECT)
        assertEquals(UiInvokeStatus.OK, result.status)
        assertTrue(result.refresh)
        assertEquals(setOf(other), storedIdentities())
        assertEquals(
            listOf(OidcSettingsContribution.ACTION_CONNECT),
            page(alice, OidcSettingsContribution.ID).invokes().map { it.actionId },
        )

        val gone = invoke(alice, OidcSettingsContribution.ID, OidcSettingsContribution.ACTION_DISCONNECT)
        assertEquals(UiInvokeStatus.ERROR, gone.status)
        assertEquals(text("oidc.error.notConnected"), gone.message)
        assertEquals(setOf(other), storedIdentities())
    }

    private suspend fun assertCannotDisconnect(user: User, reason: String) {
        val stored = storedIdentities()
        val page = page(user, OidcSettingsContribution.ID)
        assertEquals(emptyList(), page.invokes())
        assertContains(page.texts(), text(reason))

        val result = invoke(user, OidcSettingsContribution.ID, OidcSettingsContribution.ACTION_DISCONNECT)
        assertEquals(UiInvokeStatus.ERROR, result.status)
        assertEquals(text(reason), result.message)
        assertEquals(stored, storedIdentities())
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `an account without a password cannot disconnect`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val alice = addUser("alice", password = "")
        addIdentity(alice, "alice")
        assertCannotDisconnect(alice, "oidc.refused.noPassword")
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `an account whose password is not accepted cannot disconnect`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect, "auth.passwordLogin" to "admins")
        val alice = addUser("alice")
        val root = addUser("root", admin = true)
        addIdentity(alice, "alice")
        val ofRoot = addIdentity(root, "root")
        assertCannotDisconnect(alice, "oidc.refused.passwordLoginOff")

        assertEquals(
            listOf(OidcSettingsContribution.ACTION_DISCONNECT),
            page(root, OidcSettingsContribution.ID).invokes().map { it.actionId },
        )
        assertEquals(
            UiInvokeStatus.OK,
            invoke(root, OidcSettingsContribution.ID, OidcSettingsContribution.ACTION_DISCONNECT).status,
        )
        assertFalse(ofRoot in storedIdentities())
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `nobody disconnects while password login is off`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect, "auth.passwordLogin" to "off")
        val root = addUser("root", admin = true)
        addIdentity(root, "root")
        assertCannotDisconnect(root, "oidc.refused.passwordLoginOff")
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `the admin page lists every link, also of another issuer, and warns before a lockout`(dialect: DbDialect): Unit =
        runBlocking {
            setup(dialect, "auth.passwordLogin" to "admins")
            val root = addUser("root", admin = true, display = "Root Example")
            assertIs<UiComponent.EmptyState>(page(root, OidcAdminContribution.ID))

            val alice = addUser("alice", password = "")
            val bob = addUser("bob")
            val ofAlice = addIdentity(alice, "alice@old", from = "https://old.example.com")
            val ofBob = addIdentity(bob, "bob@provider")
            val ofRoot = addIdentity(root, "root@provider", signedInAt = CREATED_AT)

            val page = page(root, OidcAdminContribution.ID)
            val cards = page.cards()
            assertEquals(listOf("alice", "bob", "root"), cards.map { it.title })
            assertEquals(listOf(null, null, "Root Example"), cards.map { it.subtitle })
            assertEquals(
                listOf(
                    "alice@old" to "https://old.example.com",
                    "bob@provider" to provider.issuer,
                    "root@provider" to provider.issuer,
                ),
                page.flatten().filterIsInstance<UiComponent.ListItem>().map { it.title to it.subtitle },
            )
            val never = text("oidc.neverSignedIn")
            assertEquals(listOf(never, never, text("oidc.lastSignIn", "time" to time(CREATED_AT))), page.texts())

            val removes = page.invokes()
            assertEquals(setOf(OidcAdminContribution.ACTION_REMOVE), removes.map { it.actionId }.toSet())
            assertEquals(listOf(ofAlice, ofBob, ofRoot), removes.map(::identityIdOf))
            assertEquals(
                listOf(
                    text("oidc.admin.removeConfirm.noPassword", "user" to "alice"),
                    text("oidc.admin.removeConfirm.passwordLoginOff", "user" to "bob"),
                    text("oidc.admin.removeConfirm", "user" to "root"),
                ),
                removes.map { it.confirmText },
            )
        }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `an admin removes links and unusable ids are refused`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val root = addUser("root", admin = true)
        val ofAlice = addIdentity(addUser("alice", password = ""), "alice", from = "https://old.example.com")
        val ofBob = addIdentity(addUser("bob"), "bob")
        suspend fun remove(vararg values: Pair<String, UiValue>) =
            invoke(root, OidcAdminContribution.ID, OidcAdminContribution.ACTION_REMOVE, *values)

        val unusable = listOf(null, UiValue.of(""), UiValue.of("' OR 1=1"), UiValue.of(true), UiValue.of(UUID.randomUUID().toString()))
        unusable.forEach { value ->
            val result = remove(*listOfNotNull(value?.let { OidcAdminContribution.FIELD_IDENTITY_ID to it }).toTypedArray())
            assertEquals(UiInvokeStatus.ERROR, result.status, "$value")
            assertEquals(text("oidc.admin.error.unknownLink"), result.message)
        }
        assertEquals(setOf(ofAlice, ofBob), storedIdentities())

        listOf(ofAlice, ofBob).forEach { id ->
            val result = remove(OidcAdminContribution.FIELD_IDENTITY_ID to UiValue.of(id.toString()))
            assertEquals(UiInvokeStatus.OK, result.status)
            assertTrue(result.refresh)
            assertFalse(id in storedIdentities())
        }
        assertIs<UiComponent.EmptyState>(page(root, OidcAdminContribution.ID))
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a user without admin rights reaches no link of another user`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val alice = addUser("alice")
        val ofAlice = addIdentity(alice, "alice")
        val ofBob = addIdentity(addUser("bob"), "bob")
        val target = OidcAdminContribution.FIELD_IDENTITY_ID to UiValue.of(ofBob.toString())

        assertFailsWith<UnauthorizedException> { page(alice, OidcAdminContribution.ID) }
        assertFailsWith<UnauthorizedException> {
            invoke(alice, OidcAdminContribution.ID, OidcAdminContribution.ACTION_REMOVE, target)
        }
        val foreignAction = invoke(alice, OidcSettingsContribution.ID, OidcAdminContribution.ACTION_REMOVE, target)
        assertEquals(UiInvokeStatus.ERROR, foreignAction.status)
        assertEquals(setOf(ofAlice, ofBob), storedIdentities())

        assertEquals(
            UiInvokeStatus.OK,
            invoke(alice, OidcSettingsContribution.ID, OidcSettingsContribution.ACTION_DISCONNECT, target).status,
        )
        assertEquals(setOf(ofBob), storedIdentities())
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `no page shows an untranslated key or an open placeholder`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val root = addUser("root", admin = true)
        val alice = addUser("alice", password = "")
        suspend fun check() {
            listOf("en", "de").forEach { locale ->
                listOf(OidcSettingsContribution.ID, OidcAdminContribution.ID, OidcEntryContribution.ID, OidcAdminEntryContribution.ID)
                    .map { page(root, it, locale) }
                    .plus(page(alice, OidcSettingsContribution.ID, locale))
                    .map { AppJson.encodeToString(UiComponent.serializer(), it) }
                    .forEach { json ->
                        assertFalse(Regex(""""(title|text|label|subtitle|description|confirmText)":"oidc\.""").containsMatchIn(json), json)
                        assertFalse(Regex("""\{\w+}""").containsMatchIn(json), json)
                    }
            }
        }
        check()
        addIdentity(root, "root", signedInAt = CREATED_AT)
        addIdentity(alice, "alice")
        check()
    }

    @Test
    fun `every text exists in both languages with the same placeholders`() {
        val (en, de) = listOf("en", "de").map { locale ->
            val text = assertNotNull(javaClass.getResource("/i18n/core/$locale.json")).readText()
            AppJson.decodeFromString<Map<String, String>>(text).filterKeys { it.startsWith("oidc.") || it == "ui.time" }
        }
        val placeholder = Regex("""\{\w+}""")
        assertTrue(en.isNotEmpty())
        assertEquals(en.keys, de.keys)
        en.forEach { (key, text) ->
            assertEquals(
                placeholder.findAll(text).map { it.value }.toSet(),
                placeholder.findAll(de.getValue(key)).map { it.value }.toSet(),
                key,
            )
        }
    }

    private companion object {
        const val CREATED_AT = 1_790_000_000_000L
    }
}
