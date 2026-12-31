package dev.dertyp.services.ui

import dev.dertyp.DbDialect
import dev.dertyp.TestDatabase
import dev.dertyp.config.ServerConfig
import dev.dertyp.core.API_KEY_HEADER
import dev.dertyp.core.HttpClientFactory
import dev.dertyp.core.clientInfo
import dev.dertyp.core.getUser
import dev.dertyp.data.User
import dev.dertyp.db.ImageTable
import dev.dertyp.db.UserCapabilityTable
import dev.dertyp.db.UserIdentityTable
import dev.dertyp.db.UserTable
import dev.dertyp.routing.rest.registerIUiServiceRest
import dev.dertyp.serializers.AppJson
import dev.dertyp.services.*
import dev.dertyp.services.intake.IntakeService
import dev.dertyp.services.oidc.*
import dev.dertyp.ui.*
import dev.dertyp.utils.withAuthorization
import io.github.smiley4.ktoropenapi.OpenApi
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.authentication
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.koin.ktor.plugin.Koin
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OidcApiKeyTest {
    private val clock = MovableClock()
    private val provider = FakeOidcProvider(clock)
    private val httpClientFactory = HttpClientFactory()
    private val userService = UserService()
    private val sessionService = mockk<SessionService>(relaxed = true)
    private val apiKeyService = mockk<ApiKeyService>()
    private val session = UUID.randomUUID()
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
        mockk(relaxed = true),
        sessionService,
    )
    private lateinit var database: Database

    @AfterEach
    fun tearDown(): Unit = runBlocking {
        stopKoin()
        httpClientFactory.stopService()
        provider.close()
        TestDatabase.cleanUp()
    }

    private fun ApplicationTestBuilder.setUpApplication(dialect: DbDialect) {
        database = TestDatabase.connect(dialect, "oidc_api_key", ImageTable, UserTable, UserCapabilityTable, UserIdentityTable)
        val config = provider.config()
        val providerClient = OidcProviderClient(config, httpClientFactory, clock)
        val identities = UserIdentityService(config, userService, clock)
        val logins = OidcLoginService(
            config, providerClient, OidcTokenVerifier(providerClient, clock), identities, userService, mockk(), clock
        )
        val registry = UiRegistry()
        listOf(OidcSettingsContribution(logins, identities), OidcAdminContribution(identities))
            .forEach { registry.register(it, UiRegistry.SERVER_SOURCE) }
        val translations = TranslationService(registry)
        val uiService =
            UiService(registry, translations, PluginSettingsService(), UserHomeCardService(), IntakeService(translations))
        coEvery { sessionService.isSessionActive(session) } returns true
        coEvery { sessionService.sessionBelongsTo(session, any()) } returns true
        coEvery { apiKeyService.resolveKey(any()) } returns null

        environment { this.config = MapApplicationConfig() }
        application {
            install(Koin) {
                modules(
                    module {
                        single { userService }
                        single { sessionService }
                        single { apiKeyService }
                        single { ApiPermissionCatalogue() }
                    }
                )
            }
            install(SSE)
            install(ContentNegotiation) { json(AppJson) }
            install(OpenApi)
            jwtService.authenticate(this)
            authentication { apiKey(apiKeyService) }
            routing {
                authenticate(JwtService.AUTH_PROVIDER, ApiKeyAuthenticationProvider.PROVIDER) {
                    registerIUiServiceRest(authenticated = true) {
                        val user = call.getUser() ?: throw IllegalArgumentException("No user found")
                        RpcUiService(user, call.clientInfo, call, uiService).withAuthorization<IUiService>(user)
                    }
                }
            }
        }
    }

    private suspend fun addUser(name: String, admin: Boolean = false): User {
        val id = transaction(database) {
            UserTable.insert {
                it[username] = name
                it[isAdmin] = admin
                it[passwordHash] = "hash"
            }[UserTable.id].value
        }
        return assertNotNull(userService.findUserById(id))
    }

    private fun addIdentity(user: User): UUID = transaction(database) {
        UserIdentityTable.insert {
            it[userId] = user.id
            it[issuer] = provider.issuer
            it[subject] = "subject of ${user.username}"
            it[label] = user.username
            it[createdAt] = clock.millis()
        }[UserIdentityTable.id].value
    }

    private fun identityCount(): Long = transaction(database) { UserIdentityTable.selectAll().count() }

    private fun keyOf(user: User): String = "synara_${user.username}".also {
        coEvery { apiKeyService.resolveKey(it) } returns ApiKeyService.ResolvedKey(
            UUID.randomUUID(), user, setOf(ApiPermissionCatalogue.methodScope("ui", "invoke"))
        )
    }

    private suspend fun ApplicationTestBuilder.invoke(
        contribution: String,
        action: String,
        values: Map<String, UiValue>,
        credentials: HttpRequestBuilder.() -> Unit,
    ): UiInvokeResult {
        val response: HttpResponse = client.post("/ui/invoke/$contribution") {
            url.parameters.append("actionId", action)
            contentType(ContentType.Application.Json)
            setBody(AppJson.encodeToString(UiInvokePayload(values)))
            credentials()
        }
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return AppJson.decodeFromString(response.bodyAsText())
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `an API key neither connects nor disconnects nor removes an identity`(dialect: DbDialect): Unit = testApplication {
        setUpApplication(dialect)
        val alice = addUser("alice")
        val bob = addUser("bob")
        val root = addUser("root", admin = true)
        addIdentity(bob)
        val ofRoot = addIdentity(root)
        val target = mapOf(OidcAdminContribution.FIELD_IDENTITY_ID to UiValue.of(ofRoot.toString()))
        val calls = listOf(
            Triple(alice, OidcSettingsContribution.ID, OidcSettingsContribution.ACTION_CONNECT),
            Triple(bob, OidcSettingsContribution.ID, OidcSettingsContribution.ACTION_DISCONNECT),
            Triple(root, OidcAdminContribution.ID, OidcAdminContribution.ACTION_REMOVE),
        )

        val refused = calls.flatMap { (user, contribution, action) ->
            val key = keyOf(user)
            listOf<HttpRequestBuilder.() -> Unit>(
                { header(API_KEY_HEADER, key) },
                { header(HttpHeaders.Authorization, "Bearer $key") },
            ).map { invoke(contribution, action, target, it) }
        }
        refused.forEach {
            assertEquals(UiInvokeStatus.UNAUTHORIZED, it.status)
            assertNull(it.next)
        }
        val message = assertNotNull(refused.map { it.message }.distinct().single())
        assertTrue(message.isNotBlank() && "oidc." !in message, message)
        val german = invoke(OidcSettingsContribution.ID, OidcSettingsContribution.ACTION_CONNECT, emptyMap()) {
            header(API_KEY_HEADER, "synara_alice")
            header(HttpHeaders.AcceptLanguage, "de")
        }
        assertEquals(UiInvokeStatus.UNAUTHORIZED, german.status)
        assertNotEquals(message, german.message)
        assertTrue(provider.requests.isEmpty())
        assertEquals(2, identityCount())

        val signedIn = calls.map { (user, contribution, action) ->
            val token = jwtService.generateToken(user, session)!!.token
            invoke(contribution, action, target) { header(HttpHeaders.Authorization, "Bearer $token") }
        }
        assertEquals(List(3) { UiInvokeStatus.OK }, signedIn.map { it.status }, signedIn.toString())
        assertIs<UiAction.OpenUrl>(signedIn.first().next)
        assertEquals(0, identityCount())
    }
}
