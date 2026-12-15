package dev.dertyp.routing.rest

import dev.dertyp.config.ServerConfig
import dev.dertyp.core.API_KEY_HEADER
import dev.dertyp.core.getUser
import dev.dertyp.data.TaskOverview
import dev.dertyp.data.User
import dev.dertyp.plugins.ApiKeyScope
import dev.dertyp.serializers.AppJson
import dev.dertyp.services.ApiKeyAuthenticationProvider
import dev.dertyp.services.ApiKeyService
import dev.dertyp.services.ApiPermissionCatalogue
import dev.dertyp.services.IApiKeyService
import dev.dertyp.services.IPodcastService
import dev.dertyp.services.IScheduledTaskConfigurationService
import dev.dertyp.services.JwtService
import dev.dertyp.services.RefreshTokenService
import dev.dertyp.services.RpcApiKeyService
import dev.dertyp.services.SessionService
import dev.dertyp.services.UserService
import dev.dertyp.services.apiKey
import dev.dertyp.utils.withAuthorization
import io.github.smiley4.ktoropenapi.OpenApi
import io.github.smiley4.ktoropenapi.config.SchemaGenerator
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.authentication
import io.ktor.server.config.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.sse.*
import io.ktor.server.testing.*
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.koin.ktor.plugin.Koin
import java.io.File
import java.nio.file.Files
import java.util.UUID

class ApiKeyRestAuthTest {
    private val userService = mockk<UserService>()
    private val sessionService = mockk<SessionService>(relaxed = true)
    private val refreshTokenService = mockk<RefreshTokenService>(relaxed = true)
    private val apiKeyService = mockk<ApiKeyService>()
    private val tasks = mockk<IScheduledTaskConfigurationService>()
    private val podcast = mockk<IPodcastService>(relaxed = true)
    private val catalogue = ApiPermissionCatalogue()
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
        refreshTokenService,
        sessionService,
    )

    private val admin = User(id = UUID.randomUUID(), username = "root", isAdmin = true)
    private val member = User(id = UUID.randomUUID(), username = "member")
    private val session = UUID.randomUUID()
    private val episodeBytes = ByteArray(256) { (it % 41).toByte() }
    private lateinit var directory: File
    private lateinit var episodeFile: File

    @BeforeEach
    fun setUp() {
        directory = Files.createTempDirectory("api-key-rest").toFile()
        episodeFile = File(directory, "episode.mp3").apply { writeBytes(episodeBytes) }

        coEvery { userService.findUserByUsername(any()) } returns null
        coEvery { userService.findUserByUsername(admin.username) } returns admin
        coEvery { sessionService.isSessionActive(session) } returns true
        coEvery { sessionService.sessionBelongsTo(session, admin.id) } returns true

        coEvery { apiKeyService.resolveKey(any()) } returns null
        key(READ_KEY, admin, ApiPermissionCatalogue.readScope(TASKS))
        key(SERVICE_KEY, admin, ApiPermissionCatalogue.serviceScope(TASKS))
        key(METHOD_KEY, admin, ApiPermissionCatalogue.methodScope(TASKS, "getTaskOverview"))
        key(UNGRANTED_KEY, admin, ApiKeyScope.Radio.id, ApiKeyScope.Mcp.id)
        key(MEMBER_KEY, member, ApiPermissionCatalogue.serviceScope(TASKS))
        key(PODCAST_KEY, admin, ApiPermissionCatalogue.readScope("podcast"))
        key(
            KEY_MANAGER_KEY,
            admin,
            ApiPermissionCatalogue.serviceScope("apiKey"),
            ApiPermissionCatalogue.readScope("apiKey"),
            ApiPermissionCatalogue.methodScope("apiKey", "listApiKeys"),
            ApiPermissionCatalogue.methodScope("apiKey", "createApiKey"),
        )
        coEvery { apiKeyService.listKeys(any()) } returns emptyList()
        every { apiKeyService.apiPermissions(any()) } answers { catalogue.permissionsFor(firstArg()) }

        coEvery { tasks.getTaskOverview() } returns emptyList()
        coEvery { tasks.getConfigurations() } returns emptyList()
        coEvery { tasks.triggerTask(any()) } returns true
        every { tasks.observeTaskOverview() } returns flowOf(emptyList<TaskOverview>())
    }

    @AfterEach
    fun tearDown() {
        runCatching { stopKoin() }
        directory.deleteRecursively()
    }

    private fun key(raw: String, owner: User, vararg scopes: String) {
        coEvery { apiKeyService.resolveKey(raw) } returns ApiKeyService.ResolvedKey(UUID.randomUUID(), owner, scopes.toSet())
    }

    private fun ApplicationTestBuilder.setUpApplication() {
        environment { config = MapApplicationConfig() }
        application {
            install(Koin) {
                modules(
                    module {
                        single { userService }
                        single { sessionService }
                        single { apiKeyService }
                        single { catalogue }
                    },
                )
            }
            install(SSE)
            install(ContentNegotiation) { json(AppJson) }
            install(OpenApi) {
                schemas {
                    generator = SchemaGenerator.kotlinx(AppJson) {
                        overwrite(SchemaGenerator.TypeOverwrites.JavaUuid())
                        overwrite(SchemaGenerator.TypeOverwrites.KotlinUuid())
                    }
                }
            }
            jwtService.authenticate(this)
            authentication { apiKey(apiKeyService) }
            routing {
                jwtService.authenticated(this) {
                    get(RPC_SERVICES) { call.respond(HttpStatusCode.OK) }
                }
                authenticate(JwtService.AUTH_PROVIDER, ApiKeyAuthenticationProvider.PROVIDER) {
                    registerIScheduledTaskConfigurationServiceRest(authenticated = true) {
                        val user = call.getUser() ?: throw IllegalArgumentException("No user found")
                        tasks.withAuthorization<IScheduledTaskConfigurationService>(user)
                    }
                    registerIPodcastServiceRest(authenticated = true) { StreamingPodcastService(podcast, episodeFile) }
                    registerIApiKeyServiceRest(authenticated = true) {
                        val user = call.getUser() ?: throw IllegalArgumentException("No user found")
                        RpcApiKeyService(user, apiKeyService).withAuthorization<IApiKeyService>(user)
                    }
                }
                jwtService.authenticate(this)
            }
        }
    }

    private suspend fun ApplicationTestBuilder.taskOverview(key: String) =
        client.get(TASK_OVERVIEW) { header(API_KEY_HEADER, key) }

    @Test
    fun `a key is read from the query parameter the header and the bearer header`(): Unit = testApplication {
        setUpApplication()

        val responses = listOf(
            client.get("$TASK_OVERVIEW?apiKey=$READ_KEY"),
            client.get(TASK_OVERVIEW) { header(API_KEY_HEADER, READ_KEY) },
            client.get(TASK_OVERVIEW) { header(HttpHeaders.Authorization, "Bearer $READ_KEY") },
        )

        responses.forEach {
            assertEquals(HttpStatusCode.OK, it.status)
            assertEquals("[]", it.bodyAsText())
        }
        coVerify(exactly = 3) { tasks.getTaskOverview() }
    }

    @Test
    fun `a service grant allows reading and writing`(): Unit = testApplication {
        setUpApplication()

        assertEquals(HttpStatusCode.OK, taskOverview(SERVICE_KEY).status)
        val trigger = client.post("$TRIGGER_TASK?key=index") { header(API_KEY_HEADER, SERVICE_KEY) }

        assertEquals(HttpStatusCode.OK, trigger.status)
        assertEquals("true", trigger.bodyAsText())
        coVerify(exactly = 1) { tasks.triggerTask("index") }
    }

    @Test
    fun `a read grant allows get routes and refuses the others`(): Unit = testApplication {
        setUpApplication()

        assertEquals(HttpStatusCode.OK, taskOverview(READ_KEY).status)
        val events = client.get("/scheduledTaskConfiguration/observeTaskOverview") { header(API_KEY_HEADER, READ_KEY) }
        assertEquals(HttpStatusCode.OK, events.status)
        assertEquals(ContentType.Text.EventStream, events.contentType()?.withoutParameters())

        val trigger = client.post("$TRIGGER_TASK?key=index") { header(API_KEY_HEADER, READ_KEY) }
        assertEquals(HttpStatusCode.Forbidden, trigger.status)
        coVerify(exactly = 0) { tasks.triggerTask(any()) }
    }

    @Test
    fun `a method grant allows only that method`(): Unit = testApplication {
        setUpApplication()

        assertEquals(HttpStatusCode.OK, taskOverview(METHOD_KEY).status)
        val configurations = client.get("/scheduledTaskConfiguration/configurations") { header(API_KEY_HEADER, METHOD_KEY) }

        assertEquals(HttpStatusCode.Forbidden, configurations.status)
        coVerify(exactly = 0) { tasks.getConfigurations() }
    }

    @Test
    fun `a key without a grant for the service is forbidden`(): Unit = testApplication {
        setUpApplication()

        assertEquals(HttpStatusCode.Forbidden, taskOverview(UNGRANTED_KEY).status)
        assertEquals(HttpStatusCode.Forbidden, taskOverview(PODCAST_KEY).status)
        coVerify(exactly = 0) { tasks.getTaskOverview() }
    }

    @Test
    fun `the rights of the owner still apply to a granted key`(): Unit = testApplication {
        setUpApplication()

        val response = taskOverview(MEMBER_KEY)

        assertEquals(HttpStatusCode.Forbidden, response.status)
        coVerify(exactly = 0) { tasks.getTaskOverview() }
    }

    @Test
    fun `a key never reaches the api key service`(): Unit = testApplication {
        setUpApplication()

        listOf(
            client.get("/apiKey/apiKeys") { header(API_KEY_HEADER, KEY_MANAGER_KEY) },
            client.get("/apiKey/apiPermissions") { header(API_KEY_HEADER, KEY_MANAGER_KEY) },
            client.post("/apiKey/apiKey?label=more&scopes=radio") { header(API_KEY_HEADER, KEY_MANAGER_KEY) },
            client.get("/apiKey/apiKeys") { header(API_KEY_HEADER, SERVICE_KEY) },
        ).forEach { assertEquals(HttpStatusCode.Forbidden, it.status) }
        coVerify(exactly = 0) { apiKeyService.listKeys(any()) }
        coVerify(exactly = 0) { apiKeyService.createKey(any(), any(), any()) }
    }

    @Test
    fun `revoked and unknown keys are unauthorized`(): Unit = testApplication {
        setUpApplication()

        listOf(
            taskOverview(REVOKED_KEY),
            client.get("$TASK_OVERVIEW?apiKey=$REVOKED_KEY"),
            client.get(TASK_OVERVIEW) { header(HttpHeaders.Authorization, "Bearer $REVOKED_KEY") },
            client.get(TASK_OVERVIEW),
        ).forEach { assertEquals(HttpStatusCode.Unauthorized, it.status) }
        coVerify(exactly = 0) { tasks.getTaskOverview() }
    }

    @Test
    fun `the login token still works as header and as cookie`(): Unit = testApplication {
        setUpApplication()
        val token = jwtService.generateToken(admin, session)!!.token

        val viaHeader = client.get(TASK_OVERVIEW) { header(HttpHeaders.Authorization, "Bearer $token") }
        val viaCookie = client.get(TASK_OVERVIEW) { header(HttpHeaders.Cookie, "${JwtService.AUTH_COOKIE}=$token") }
        val trigger = client.post("$TRIGGER_TASK?key=index") { header(HttpHeaders.Authorization, "Bearer $token") }
        val keys = client.get("/apiKey/apiKeys") { header(HttpHeaders.Authorization, "Bearer $token") }
        val permissions = client.get("/apiKey/apiPermissions") { header(HttpHeaders.Authorization, "Bearer $token") }

        listOf(viaHeader, viaCookie, trigger, keys, permissions).forEach { assertEquals(HttpStatusCode.OK, it.status) }
        assertTrue(permissions.bodyAsText().contains("api:scheduledTaskConfiguration.triggerTask"))
        coVerify(exactly = 1) { apiKeyService.listKeys(admin.id) }
    }

    @Test
    fun `routes that only take the login token refuse keys`(): Unit = testApplication {
        setUpApplication()
        val token = jwtService.generateToken(admin, session)!!.token

        listOf(
            client.get(RPC_SERVICES) { header(API_KEY_HEADER, SERVICE_KEY) },
            client.get(RPC_SERVICES) { header(HttpHeaders.Authorization, "Bearer $SERVICE_KEY") },
            client.get("$RPC_SERVICES?apiKey=$SERVICE_KEY"),
            client.get(JwtService.PATH_USER_INFO) { header(API_KEY_HEADER, SERVICE_KEY) },
            client.get(JwtService.PATH_USER_INFO) { header(HttpHeaders.Authorization, "Bearer $SERVICE_KEY") },
        ).forEach { assertEquals(HttpStatusCode.Unauthorized, it.status) }

        assertEquals(
            HttpStatusCode.OK,
            client.get(JwtService.PATH_USER_INFO) { header(HttpHeaders.Authorization, "Bearer $token") }.status,
        )
    }

    @Test
    fun `file routes follow the grants of the key`(): Unit = testApplication {
        setUpApplication()
        val path = "/podcast/streamEpisode/${UUID.randomUUID()}"

        val granted = client.get(path) { header(API_KEY_HEADER, PODCAST_KEY) }
        assertEquals(HttpStatusCode.OK, granted.status)
        assertTrue(episodeBytes.contentEquals(granted.readRawBytes()))
        assertEquals(HttpStatusCode.OK, client.head(path) { header(API_KEY_HEADER, PODCAST_KEY) }.status)

        assertEquals(HttpStatusCode.Forbidden, client.get(path) { header(API_KEY_HEADER, SERVICE_KEY) }.status)
        assertEquals(HttpStatusCode.Forbidden, client.head(path) { header(API_KEY_HEADER, SERVICE_KEY) }.status)
    }

    private companion object {
        const val TASKS = "scheduledTaskConfiguration"
        const val TASK_OVERVIEW = "/scheduledTaskConfiguration/taskOverview"
        const val TRIGGER_TASK = "/scheduledTaskConfiguration/triggerTask"
        const val RPC_SERVICES = "/rpc/services"
        const val READ_KEY = "synara_read"
        const val SERVICE_KEY = "synara_service"
        const val METHOD_KEY = "synara_method"
        const val UNGRANTED_KEY = "synara_ungranted"
        const val MEMBER_KEY = "synara_member"
        const val PODCAST_KEY = "synara_podcast"
        const val KEY_MANAGER_KEY = "synara_keys"
        const val REVOKED_KEY = "synara_revoked"
    }
}
