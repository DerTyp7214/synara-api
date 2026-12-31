package dev.dertyp.services.oidc

import at.favre.lib.crypto.bcrypt.BCrypt
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import dev.dertyp.DbDialect
import dev.dertyp.TestDatabase
import dev.dertyp.config.ServerConfig
import dev.dertyp.configureWebSockets
import dev.dertyp.core.HttpClientFactory
import dev.dertyp.core.Pkce
import dev.dertyp.data.*
import dev.dertyp.db.ImageTable
import dev.dertyp.db.RefreshTokenTable
import dev.dertyp.db.SessionTable
import dev.dertyp.db.UserCapabilityTable
import dev.dertyp.db.UserIdentityTable
import dev.dertyp.db.UserTable
import dev.dertyp.plugins.CookieOriginCheck
import dev.dertyp.routing.OidcRoutes
import dev.dertyp.routing.oidcRoutes
import dev.dertyp.routing.rest.registerIAuthServiceRest
import dev.dertyp.serializers.AppCbor
import dev.dertyp.serializers.AppJson
import dev.dertyp.services.AuthService
import dev.dertyp.services.IAuthService
import dev.dertyp.services.JwtService
import dev.dertyp.services.RpcAuthService
import dev.dertyp.services.SessionService
import dev.dertyp.services.UserService
import dev.dertyp.services.authModule
import dev.dertyp.utils.withLogging
import io.github.smiley4.ktoropenapi.OpenApi
import io.ktor.client.HttpClient
import io.ktor.client.request.cookie
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.http.parametersOf
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.rpc.krpc.ktor.client.installKrpc
import kotlinx.rpc.krpc.ktor.client.rpc
import kotlinx.rpc.krpc.ktor.server.rpc
import kotlinx.rpc.krpc.serialization.cbor.cbor
import kotlinx.rpc.withService
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.koin.test.KoinTest
import org.koin.test.get
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.util.UUID
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OidcSignInTest : KoinTest {
    private val clock = MovableClock()
    private val provider = FakeOidcProvider(clock)
    private val verifier = Pkce.randomToken()
    private val clientState = "client state&code=evil#ü"
    private val adminPage = "${FakeOidcProvider.PUBLIC_URL}/admin"
    private val log = ListAppender<ILoggingEvent>()
    private lateinit var database: Database

    private val rootLogger get() = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger

    @BeforeEach
    fun captureLog() {
        log.context = rootLogger.loggerContext
        log.start()
        rootLogger.addAppender(log)
    }

    @AfterEach
    fun tearDown(): Unit = runBlocking {
        rootLogger.detachAppender(log)
        get<HttpClientFactory>().stopService()
        stopKoin()
        provider.close()
        TestDatabase.cleanUp()
    }

    private fun flow(
        dialect: DbDialect,
        vararg settings: Pair<String, String>,
        config: ServerConfig = provider.config(*settings, *JWT_SETTINGS),
        block: suspend Flow.() -> Unit,
    ) {
        database = TestDatabase.connect(
            dialect, "oidc_sign_in", ImageTable, UserTable, UserCapabilityTable, UserIdentityTable, SessionTable, RefreshTokenTable
        )
        startKoin {
            modules(
                authModule, oidcModule,
                module {
                    single { config }
                    single<Clock> { clock }
                    single { HttpClientFactory() }
                }
            )
        }
        testApplication {
            environment { this.config = MapApplicationConfig() }
            application {
                install(CallLogging)
                install(OpenApi)
                install(ContentNegotiation) { json(AppJson) }
                configureWebSockets()
                install(CookieOriginCheck) {
                    trustedHosts = setOfNotNull(config.oidc?.publicHost)
                    pathsWithoutCookieAuth = setOf(OidcRoutes.PATH_CONFIRM)
                }
                get<JwtService>().authenticate(this)
                routing {
                    get<JwtService>().authenticate(this)
                    registerIAuthServiceRest { RpcAuthService(call, get(), get(), get(), get(), get()) }
                    oidcRoutes(get())
                    rpc("/rpc/auth") {
                        rpcConfig { serialization { cbor(AppCbor) } }
                        registerService(IAuthService::class) {
                            RpcAuthService(call, get(), get(), get(), get(), get()).withLogging<IAuthService>(call)
                        }
                    }
                }
            }
            val rpcClient = createClient { installKrpc { serialization { cbor(AppCbor) } } }
            Flow(createClient { followRedirects = false }, rpcClient.rpc("/rpc/auth").withService<IAuthService>()).block()
        }
    }

    private inner class Flow(val http: HttpClient, val rpc: IAuthService) {
        suspend fun start(
            redirectUri: String = adminPage,
            codeChallenge: String = Pkce.challenge(verifier),
            state: String = clientState,
            host: String? = null,
        ): HttpResponse = http.post("/auth/startOidcLogin") {
            contentType(ContentType.Application.Json)
            host?.let { header(HttpHeaders.Host, it) }
            setBody(AppJson.encodeToString(OidcLoginRequest(redirectUri, codeChallenge, state)))
        }

        suspend fun authorizationUrl(redirectUri: String = adminPage): String {
            val response = start(redirectUri)
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            return AppJson.decodeFromString<OidcLoginStart>(response.bodyAsText()).authorizationUrl
        }

        suspend fun callback(parameters: Parameters): HttpResponse = http.get(OidcRoutes.PATH_CALLBACK) {
            url.parameters.appendAll(parameters)
        }

        suspend fun consentPage(redirectUri: String = OidcRedirectTargets.APP_TARGET): HttpResponse =
            callback(provider.approve(authorizationUrl(redirectUri)))

        suspend fun signIn(): Url {
            val response = callback(provider.approve(authorizationUrl()))
            assertEquals(HttpStatusCode.SeeOther, response.status, response.bodyAsText())
            return Url(response.headers[HttpHeaders.Location]!!)
        }

        suspend fun finish(code: String?, codeVerifier: String = verifier): HttpResponse =
            http.post("/auth/finishOidcLogin") {
                contentType(ContentType.Application.Json)
                header(HttpHeaders.UserAgent, "Agent/1.0")
                setBody(AppJson.encodeToString(OidcLoginCompletion(code.orEmpty(), codeVerifier)))
            }

        suspend fun link(user: UUID): HttpResponse {
            val start = get<OidcLoginService>().startLink(get<UserService>().findUserById(user)!!)
            return callback(provider.approve(start.authorizationUrl))
        }

        suspend fun confirm(token: String): HttpResponse =
            http.submitForm(OidcRoutes.PATH_CONFIRM, parametersOf(OidcRoutes.FIELD_TOKEN, token))
    }

    private fun addUser(name: String, admin: Boolean = false, password: String? = PASSWORD): UUID = transaction(database) {
        UserTable.insert {
            it[username] = name
            it[isAdmin] = admin
            it[passwordHash] = password?.let { text -> BCrypt.withDefaults().hashToString(4, text.toCharArray()) }.orEmpty()
        }[UserTable.id].value
    }

    private fun addIdentity(user: UUID, subject: String = provider.subject) = transaction(database) {
        UserIdentityTable.insert {
            it[userId] = user
            it[issuer] = provider.issuer
            it[UserIdentityTable.subject] = subject
            it[label] = "old label"
        }
    }

    private fun identities(): List<UUID> =
        transaction(database) { UserIdentityTable.selectAll().map { it[UserIdentityTable.userId].value } }

    private fun assertError(location: Url, code: String) {
        assertEquals(code, location.parameters["error"])
        assertTrue(location.parameters["error_description"]!!.isNotBlank())
        assertEquals(clientState, location.parameters["state"])
        assertNull(location.parameters["code"])
    }

    private suspend fun confirmationToken(page: HttpResponse): String =
        assertNotNull(Regex("""name="token" value="([^"]+)"""").find(page.bodyAsText())).groupValues[1]

    private suspend fun assertProtectedPage(response: HttpResponse, status: HttpStatusCode, vararg formActionSources: String) {
        assertEquals(status, response.status, response.bodyAsText())
        assertEquals(ContentType.Text.Html, response.contentType()?.withoutParameters())
        assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
        assertEquals("no-referrer", response.headers["Referrer-Policy"])
        assertEquals("DENY", response.headers["X-Frame-Options"])
        val policy = response.headers["Content-Security-Policy"]!!
        val directives = policy.split("; ")
        listOf(
            "default-src 'none'", "frame-ancestors 'none'", "base-uri 'none'", "sandbox allow-forms",
            (listOf("form-action 'self'") + formActionSources).joinToString(" "),
        ).forEach { assertContains(directives, it) }
        assertNull(response.headers[HttpHeaders.Location])
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a linked user signs in and gets a normal session`(dialect: DbDialect) = flow(dialect) {
        val user = addUser("alice")
        addIdentity(user)

        val authorization = Url(authorizationUrl())
        assertEquals("${provider.issuer}/authorize", authorization.toString().substringBefore('?'))
        val parameters = authorization.parameters
        assertEquals("dark", parameters["theme"])
        assertEquals("code", parameters["response_type"])
        assertEquals(FakeOidcProvider.CLIENT_ID, parameters["client_id"])
        assertEquals("https://proxy.example.com/instance-1/oidc/callback", parameters["redirect_uri"])
        assertEquals("openid profile email", parameters["scope"])
        assertEquals("S256", parameters["code_challenge_method"])
        assertNotEquals(Pkce.challenge(verifier), parameters["code_challenge"])
        assertNotEquals(clientState, parameters["state"])

        val callback = callback(provider.approve(authorization.toString()))
        assertEquals(HttpStatusCode.SeeOther, callback.status)
        assertEquals("no-store", callback.headers[HttpHeaders.CacheControl])
        assertEquals("no-referrer", callback.headers["Referrer-Policy"])
        val location = Url(callback.headers[HttpHeaders.Location]!!)
        assertEquals(adminPage, location.toString().substringBefore('?'))
        assertEquals(setOf("code", "state"), location.parameters.names())
        assertEquals(clientState, location.parameters["state"])

        val finished = finish(location.parameters["code"])
        assertEquals(HttpStatusCode.OK, finished.status, finished.bodyAsText())
        val tokens = AppJson.decodeFromString<AuthenticationResponse>(finished.bodyAsText())
        val sessions = get<SessionService>().getSessions(user)
        assertEquals(listOf("Agent/1.0"), sessions.map { it.userAgent })
        val info = http.get("/userInfo") { header(HttpHeaders.Authorization, "Bearer ${tokens.token}") }
        assertEquals(HttpStatusCode.OK, info.status)
        assertContains(info.bodyAsText(), "alice")
        assertNotNull(get<AuthService>().refreshToken(tokens.refreshToken))

        val identity = get<UserIdentityService>().identityOf(user)!!
        assertEquals("alice", identity.label)
        assertEquals(clock.millis(), identity.lastLoginAt)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `codes, tokens, verifiers and secrets are never logged`(dialect: DbDialect) = flow(dialect) {
        addIdentity(addUser("alice"))
        val idTokens = mutableListOf<String>()
        val sign = provider.idToken
        provider.idToken = { builder -> sign(builder).also { idTokens += it } }
        val approved = provider.approve(authorizationUrl())
        val code = Url(callback(approved).headers[HttpHeaders.Location]!!).parameters["code"]!!
        val tokens = AppJson.decodeFromString<AuthenticationResponse>(finish(code).bodyAsText())
        provider.idToken = { "broken.${idTokens.single()}" }
        callback(provider.approve(authorizationUrl()))
        provider.statuses = mapOf(FakeOidcProvider.TOKEN to 400)
        callback(provider.approve(authorizationUrl()))

        val started = rpc.startOidcLogin(OidcLoginRequest(adminPage, Pkce.challenge(verifier), clientState))
        provider.statuses = emptyMap()
        provider.idToken = { builder -> sign(builder).also { idTokens += it } }
        val rpcCode = Url(callback(provider.approve(started.authorizationUrl)).headers[HttpHeaders.Location]!!).parameters["code"]!!
        val rpcTokens = rpc.finishOidcLogin(OidcLoginCompletion(rpcCode, verifier))
        rpc.authenticate("alice", PASSWORD)
        val confirmation = confirmationToken(consentPage())
        val appCode = Url(confirm(confirmation).headers[HttpHeaders.Location]!!).parameters["code"]!!

        val providerVerifier = provider.requests.first { it.path == FakeOidcProvider.TOKEN }.form["code_verifier"]!!
        val messages = log.list.filter { it.level.isGreaterOrEqual(Level.INFO) }.joinToString("\n") { event ->
            event.formattedMessage + event.throwableProxy?.message.orEmpty()
        }
        assertContains(messages, "ID token")
        assertContains(messages, OidcRoutes.PATH_CALLBACK)
        assertContains(messages, "startOidcLogin(redirectUri=$adminPage)")
        assertContains(messages, "finishOidcLogin(***)")
        (
            listOf(
                approved["code"]!!, approved["state"]!!, code, verifier, providerVerifier, FakeOidcProvider.CLIENT_SECRET,
                FakeOidcProvider.ACCESS_TOKEN, tokens.token, tokens.refreshToken, rpcCode, rpcTokens.token, rpcTokens.refreshToken, PASSWORD,
                confirmation, appCode
            ) + idTokens
            ).forEach { assertFalse(it in messages, it) }
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `an app gets its code only after the confirmation`(dialect: DbDialect) = flow(dialect) {
        val user = addUser("alice<b>\u202E")
        addIdentity(user)
        listOf(
            OidcRedirectTargets.APP_TARGET to "synara:",
            "http://127.0.0.1:49152/callback" to "http://127.0.0.1:49152",
            "http://[::1]:49152/callback" to "http:",
        ).forEach { (target, formActionSource) ->
            val page = consentPage(target)
            assertProtectedPage(page, HttpStatusCode.OK, "https://proxy.example.com", formActionSource)
            val html = page.bodyAsText()
            assertContains(html, "Sign in to Synara?")
            assertContains(html, "<strong>alice&lt;b&gt;</strong>")
            assertContains(html, "action=\"https://proxy.example.com/instance-1/oidc/confirm\"")
            val token = confirmationToken(page)
            assertEquals(HttpStatusCode.BadRequest, finish(token).status)

            val confirmed = confirm(token)
            assertEquals(HttpStatusCode.SeeOther, confirmed.status)
            assertEquals("no-store", confirmed.headers[HttpHeaders.CacheControl])
            assertEquals("no-referrer", confirmed.headers["Referrer-Policy"])
            val location = Url(confirmed.headers[HttpHeaders.Location]!!)
            assertEquals(target, location.toString().substringBefore('?'))
            assertEquals(setOf("code", "state"), location.parameters.names())
            assertEquals(clientState, location.parameters["state"])
            assertProtectedPage(confirm(token), HttpStatusCode.BadRequest)
            assertEquals(HttpStatusCode.OK, finish(location.parameters["code"]).status)
        }
        assertEquals(3, get<SessionService>().getSessions(user).size)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a failed sign-in to an app goes back to it without a page`(dialect: DbDialect) = flow(dialect) {
        val response = consentPage()
        assertEquals(HttpStatusCode.SeeOther, response.status)
        val location = Url(response.headers[HttpHeaders.Location]!!)
        assertEquals(OidcRedirectTargets.APP_TARGET, location.toString().substringBefore('?'))
        assertError(location, "not_linked")
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `the confirmation of a sign-in expires after five minutes`(dialect: DbDialect) = flow(dialect) {
        addIdentity(addUser("alice"))
        val inTime = confirmationToken(consentPage())
        clock.advance(Duration.ofSeconds(299))
        assertEquals(HttpStatusCode.SeeOther, confirm(inTime).status)

        val late = confirmationToken(consentPage())
        clock.advance(Duration.ofSeconds(301))
        assertProtectedPage(confirm(late), HttpStatusCode.BadRequest)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `an account that is deleted before the confirmation gets no code`(dialect: DbDialect) = flow(dialect) {
        val user = addUser("alice")
        addIdentity(user)
        val token = confirmationToken(consentPage())
        transaction(database) { UserTable.deleteWhere { UserTable.id eq user } }
        val refused = confirm(token)
        assertProtectedPage(refused, HttpStatusCode.Conflict)
        assertContains(refused.bodyAsText(), OidcLoginService.ACCOUNT_MISSING)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `an unexpected failure of a confirmation ends on a page without details`(dialect: DbDialect) = flow(dialect) {
        addIdentity(addUser("alice"))
        val login = confirmationToken(consentPage())
        provider.subject = "another"
        val link = confirmationToken(link(addUser("bob")))
        transaction(database) { SchemaUtils.drop(UserIdentityTable, RefreshTokenTable, SessionTable, UserCapabilityTable, UserTable) }
        listOf(login, link).forEach { token ->
            val response = confirm(token)
            assertProtectedPage(response, HttpStatusCode.Conflict)
            assertContains(response.bodyAsText(), OidcLoginService.SERVER_FAILURE)
            assertProtectedPage(confirm(token), HttpStatusCode.BadRequest)
        }
        assertEquals(2, log.list.count { it.level == Level.ERROR && "confirmation" in it.formattedMessage })
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `redirect targets that are not listed are refused, also with a forged host`(dialect: DbDialect) = flow(dialect) {
        listOf(
            "https://evil.example/admin", "https://evil.example/instance-1/admin", "http://localhost:49152/callback",
            "$adminPage?next=x", "$adminPage#x", "https://proxy.example.com@evil.example/instance-1/admin"
        ).forEach { target ->
            assertEquals(HttpStatusCode.BadRequest, start(target, host = "evil.example").status, target)
        }
        assertEquals(0, provider.requests.size)

        val url = AppJson.decodeFromString<OidcLoginStart>(start(host = "evil.example").bodyAsText()).authorizationUrl
        assertFalse("evil.example" in url)
        assertEquals("${FakeOidcProvider.PUBLIC_URL}/oidc/callback", Url(url).parameters["redirect_uri"])
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a malformed code challenge or state is refused`(dialect: DbDialect) = flow(dialect) {
        val challenge = Pkce.challenge(verifier)
        listOf("", challenge.dropLast(1), challenge + "a", challenge.dropLast(1) + "=", challenge.dropLast(1) + "+").forEach {
            assertEquals(HttpStatusCode.BadRequest, start(codeChallenge = it).status, it)
        }
        listOf("", "a".repeat(513)).forEach { assertEquals(HttpStatusCode.BadRequest, start(state = it).status) }
        assertEquals(HttpStatusCode.OK, start(state = "a".repeat(512)).status)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `an unknown, used or expired state ends on a page without redirect`(dialect: DbDialect) = flow(dialect) {
        addIdentity(addUser("alice"))
        assertProtectedPage(callback(Parameters.Empty), HttpStatusCode.BadRequest)
        assertProtectedPage(callback(parametersOf("state" to listOf("foreign"), "code" to listOf("x"))), HttpStatusCode.BadRequest)
        assertProtectedPage(callback(parametersOf("state" to listOf("foreign"), "error" to listOf("x"))), HttpStatusCode.BadRequest)

        val approved = provider.approve(authorizationUrl())
        assertEquals(HttpStatusCode.SeeOther, callback(approved).status)
        val redeemed = provider.count(FakeOidcProvider.TOKEN)
        assertProtectedPage(callback(approved), HttpStatusCode.BadRequest)

        val late = provider.approve(authorizationUrl())
        clock.advance(Duration.ofSeconds(601))
        assertProtectedPage(callback(late), HttpStatusCode.BadRequest)
        assertEquals(redeemed, provider.count(FakeOidcProvider.TOKEN))
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a one-time code works once, for 60 seconds and only with its verifier`(dialect: DbDialect) = flow(dialect) {
        val user = addUser("alice")
        addIdentity(user)
        suspend fun assertInvalid(response: HttpResponse) {
            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals(OidcLoginService.INVALID_CODE, response.bodyAsText())
        }

        val used = signIn().parameters["code"]
        assertEquals(HttpStatusCode.OK, finish(used).status)
        assertInvalid(finish(used))

        val stolen = signIn().parameters["code"]
        assertInvalid(finish(stolen, Pkce.randomToken()))
        assertInvalid(finish(stolen))

        val short = signIn().parameters["code"]
        assertInvalid(finish(short, "short"))
        assertInvalid(finish(short))

        val late = signIn().parameters["code"]
        clock.advance(Duration.ofSeconds(61))
        assertInvalid(finish(late))

        assertInvalid(finish("unknown"))
        assertInvalid(finish(""))
        assertEquals(1, get<SessionService>().getSessions(user).size)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `every problem after a valid state goes back to the client as an error`(dialect: DbDialect) = flow(dialect) {
        assertError(signIn(), "not_linked")

        suspend fun answer(change: (Parameters) -> Parameters): Url {
            val response = callback(change(provider.approve(authorizationUrl())))
            assertEquals(HttpStatusCode.SeeOther, response.status)
            return Url(response.headers[HttpHeaders.Location]!!)
        }

        fun answered(state: Parameters, vararg values: Pair<String, String>) = Parameters.build {
            append("state", state["state"]!!)
            values.forEach { (name, value) -> append(name, value) }
        }

        assertError(answer { answered(it, "error" to "access_denied", "error_description" to "<b>x</b>") }, "access_denied")
        val foreign = answer { answered(it, "error" to "login_required", "error_description" to "<b>provider text</b>") }
        assertError(foreign, "provider_error")
        assertFalse("provider text" in foreign.toString())
        assertError(answer { answered(it) }, "provider_error")
        assertError(answer { answered(it, "code" to "unknown") }, "provider_error")
        assertError(answer { answered(it, "code" to it["code"]!!, "iss" to "https://other.example.com") }, "provider_error")

        provider.userInfo = mapOf("sub" to "someone-else")
        assertError(signIn(), "provider_error")
        provider.userInfo = emptyMap()
        assertError(signIn(), "provider_error")
        provider.userInfo = null
        provider.statuses = mapOf(FakeOidcProvider.USERINFO to 500)
        assertError(signIn(), "provider_error")
        provider.statuses = emptyMap()
        val sign = provider.idToken
        provider.idToken = { sign(it.withClaim("nonce", "another")) }
        assertError(signIn(), "provider_error")
        assertTrue(identities().isEmpty())
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a provider that is down is reported and recovers`(dialect: DbDialect) = flow(dialect) {
        addIdentity(addUser("alice"))
        provider.statuses = mapOf(FakeOidcProvider.DISCOVERY to 503)
        val response = start()
        assertEquals(HttpStatusCode.BadGateway, response.status)
        assertEquals(OidcProviderException.UNREACHABLE, response.bodyAsText())
        val error = assertFails { rpc.startOidcLogin(OidcLoginRequest(adminPage, Pkce.challenge(verifier), clientState)) }
        assertContains(error.message.orEmpty(), OidcProviderException.UNREACHABLE)

        provider.statuses = emptyMap()
        clock.advance(Duration.ofSeconds(6))
        assertEquals(HttpStatusCode.OK, finish(signIn().parameters["code"]).status)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `starting is limited per address and finishing is not`(dialect: DbDialect) = flow(dialect) {
        repeat(OidcLoginService.START_LIMIT) { assertEquals(HttpStatusCode.OK, start().status) }
        val refused = start()
        assertEquals(HttpStatusCode.TooManyRequests, refused.status)
        assertTrue(refused.headers[HttpHeaders.RetryAfter]!!.toLong() in 1..OidcLoginService.LIMIT_WINDOW.inWholeSeconds)
        repeat(OidcLoginService.START_LIMIT + 1) { assertEquals(HttpStatusCode.BadRequest, finish("x").status) }
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `an account is linked after the confirmation`(dialect: DbDialect) = flow(dialect) {
        provider.claims = mapOf("preferred_username" to "<script>alert('x')</script>")
        val user = addUser("bob<b>")
        val page = link(user)
        assertProtectedPage(page, HttpStatusCode.OK, "https://proxy.example.com")
        val html = page.bodyAsText()
        assertFalse("<script" in html)
        assertFalse("<b>" in html)
        assertContains(html, "&lt;script&gt;")
        assertContains(html, "bob&lt;b&gt;")
        assertContains(html, "action=\"https://proxy.example.com/instance-1/oidc/confirm\"")
        assertTrue(identities().isEmpty())

        assertProtectedPage(confirm("wrong"), HttpStatusCode.BadRequest)
        assertTrue(identities().isEmpty())

        val token = confirmationToken(page)
        val linked = confirm(token)
        assertProtectedPage(linked, HttpStatusCode.OK)
        assertFalse("<script" in linked.bodyAsText())
        assertEquals(listOf(user), identities())
        assertNull(get<UserIdentityService>().identityOf(user)!!.lastLoginAt)
        assertProtectedPage(confirm(token), HttpStatusCode.BadRequest)

        assertEquals(HttpStatusCode.OK, finish(signIn().parameters["code"]).status)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a confirmation expires after five minutes`(dialect: DbDialect) = flow(dialect) {
        val token = confirmationToken(link(addUser("bob")))
        clock.advance(Duration.ofSeconds(301))
        assertProtectedPage(confirm(token), HttpStatusCode.BadRequest)
        assertTrue(identities().isEmpty())
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `an identity or account that is already linked is refused`(dialect: DbDialect) = flow(dialect) {
        val alice = addUser("alice")
        val bob = addUser("bob")
        val service = get<OidcLoginService>()
        val bobPage = link(bob)
        val bobStart = service.startLink(get<UserService>().findUserById(bob)!!)
        assertEquals(HttpStatusCode.OK, confirm(confirmationToken(link(alice))).status)

        assertProtectedPage(confirm(confirmationToken(bobPage)), HttpStatusCode.Conflict)
        assertProtectedPage(callback(provider.approve(bobStart.authorizationUrl)), HttpStatusCode.Conflict)
        assertEquals(listOf(alice), identities())

        val error = assertFailsWith<IllegalArgumentException> { service.startLink(get<UserService>().findUserById(alice)!!) }
        assertEquals(OidcLoginService.ALREADY_LINKED, error.message)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a failed link ends on a page and never at a client`(dialect: DbDialect) = flow(dialect) {
        val start = get<OidcLoginService>().startLink(get<UserService>().findUserById(addUser("bob"))!!)
        val state = Url(start.authorizationUrl).parameters["state"]!!
        assertProtectedPage(
            callback(parametersOf("state" to listOf(state), "error" to listOf("access_denied"))), HttpStatusCode.Conflict
        )
        assertTrue(identities().isEmpty())
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a user has one pending link and links leave the pending logins alone`(dialect: DbDialect) = flow(dialect) {
        val bob = addUser("bob")
        val service = get<OidcLoginService>()
        val login = provider.approve(authorizationUrl())
        val replaced = provider.approve(service.startLink(get<UserService>().findUserById(bob)!!).authorizationUrl)
        val replacedPage = confirmationToken(link(bob))
        val currentPage = confirmationToken(link(bob))

        assertProtectedPage(callback(replaced), HttpStatusCode.BadRequest)
        assertProtectedPage(confirm(replacedPage), HttpStatusCode.BadRequest)
        assertTrue(identities().isEmpty())
        assertEquals(HttpStatusCode.OK, confirm(currentPage).status)
        assertEquals(listOf(bob), identities())
        assertEquals(HttpStatusCode.SeeOther, callback(login).status)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `the confirmation from a sandboxed page is accepted next to a cookie`(dialect: DbDialect) = flow(dialect) {
        addIdentity(addUser("alice"))
        val token = confirmationToken(consentPage())
        val confirmed = http.submitForm(OidcRoutes.PATH_CONFIRM, parametersOf(OidcRoutes.FIELD_TOKEN, token)) {
            cookie(JwtService.AUTH_COOKIE, "jwt")
            header(HttpHeaders.Origin, "null")
        }
        assertEquals(HttpStatusCode.SeeOther, confirmed.status)
        val other = http.post("/auth/startOidcLogin") {
            cookie(JwtService.AUTH_COOKIE, "jwt")
            header(HttpHeaders.Origin, "null")
        }
        assertEquals(HttpStatusCode.Forbidden, other.status)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a malformed or oversized confirmation is refused`(dialect: DbDialect) = flow(dialect) {
        listOf("token=%zz", "", "token=" + "a".repeat(100_000)).forEach { body ->
            val response = http.post(OidcRoutes.PATH_CONFIRM) {
                contentType(ContentType.Application.FormUrlEncoded)
                setBody(body)
            }
            assertProtectedPage(response, HttpStatusCode.BadRequest)
        }
    }

    private suspend fun Flow.passwordLogins(name: String, password: String = PASSWORD): List<HttpResponse> = listOf(
        http.post("/authenticate") {
            contentType(ContentType.Application.Json)
            setBody(AppJson.encodeToString(AuthenticationRequest(name, password)))
        },
        http.post("/auth/authenticate") {
            url.parameters.append("username", name)
            url.parameters.append("password", password)
        },
    )

    private suspend fun Flow.options(): LoginOptions =
        AppJson.decodeFromString<LoginOptions>(http.get("/auth/loginOptions").bodyAsText())
            .also { assertEquals(it, rpc.getLoginOptions()) }

    private suspend fun Flow.assertRpcRefuses(message: String, name: String, password: String = PASSWORD) {
        val error = assertFails { rpc.authenticate(name, password) }
        assertContains(error.message.orEmpty(), message)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `password login for everyone is the default`(dialect: DbDialect) = flow(dialect) {
        addUser("alice")
        assertEquals(LoginOptions(PasswordLogin.EVERYONE, OidcOption("SSO")), options())
        passwordLogins("alice").forEach { assertEquals(HttpStatusCode.OK, it.status) }
        assertTrue(rpc.authenticate("alice", PASSWORD).token.isNotEmpty())
        assertRpcRefuses(AuthService.INVALID_CREDENTIALS, "alice", "wrong")
        assertEquals(
            listOf(HttpStatusCode.Unauthorized, HttpStatusCode.BadRequest),
            passwordLogins("alice", "wrong").map { it.status }
        )
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `password login for admins tells others only after the right password`(dialect: DbDialect) =
        flow(dialect, "auth.passwordLogin" to "admins") {
            addUser("root", admin = true)
            val alice = addUser("alice")
            assertEquals(PasswordLogin.ADMINS, options().passwordLogin)
            passwordLogins("root").forEach { assertEquals(HttpStatusCode.OK, it.status) }

            assertTrue(rpc.authenticate("root", PASSWORD).token.isNotEmpty())
            assertRpcRefuses(AuthService.PASSWORD_LOGIN_ADMINS_ONLY, "alice")
            assertRpcRefuses(AuthService.INVALID_CREDENTIALS, "alice", "wrong")
            val refused = passwordLogins("alice")
            assertEquals(listOf(HttpStatusCode.Forbidden, HttpStatusCode.BadRequest), refused.map { it.status })
            refused.forEach { assertEquals(AuthService.PASSWORD_LOGIN_ADMINS_ONLY, it.bodyAsText()) }

            listOf(passwordLogins("alice", "wrong"), passwordLogins("nobody")).flatten().forEach {
                assertEquals(AuthService.INVALID_CREDENTIALS, it.bodyAsText())
            }
            assertTrue(get<SessionService>().getSessions(alice).isEmpty())
        }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `password login that is off refuses everybody alike`(dialect: DbDialect) =
        flow(dialect, "auth.passwordLogin" to "off") {
            val root = addUser("root", admin = true)
            addIdentity(root)
            assertEquals(PasswordLogin.OFF, options().passwordLogin)
            listOf(passwordLogins("root"), passwordLogins("root", "wrong"), passwordLogins("nobody")).forEach { responses ->
                assertEquals(listOf(HttpStatusCode.Forbidden, HttpStatusCode.BadRequest), responses.map { it.status })
                responses.forEach { assertEquals(AuthService.PASSWORD_LOGIN_OFF, it.bodyAsText()) }
            }
            assertRpcRefuses(AuthService.PASSWORD_LOGIN_OFF, "root")
            val tokens = AppJson.decodeFromString<AuthenticationResponse>(finish(signIn().parameters["code"]).bodyAsText())
            assertNotNull(get<AuthService>().refreshToken(tokens.refreshToken))
            val device = http.post("/auth/deviceSession") {
                url.parameters.append("userAgent", "TV")
                header(HttpHeaders.Authorization, "Bearer ${tokens.token}")
            }
            assertEquals(HttpStatusCode.OK, device.status)
        }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `an account without password refuses every password`(dialect: DbDialect) = flow(dialect) {
        addUser("alice", password = null)
        listOf("", " ", "x").forEach { password ->
            assertFailsWith<IllegalArgumentException> { get<AuthService>().validateUser("alice", password) }
        }
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `without a configuration only the password login is offered`(dialect: DbDialect) = flow(
        dialect,
        config = ServerConfig(MapApplicationConfig("auth.passwordLogin" to "off", *JWT_SETTINGS)),
    ) {
        val user = addUser("alice")
        assertEquals(LoginOptions(PasswordLogin.EVERYONE, null), options())
        passwordLogins("alice").forEach { assertEquals(HttpStatusCode.OK, it.status) }
        listOf(start(), finish("x")).forEach {
            assertEquals(HttpStatusCode.BadRequest, it.status)
            assertEquals(OidcLoginService.NOT_CONFIGURED, it.bodyAsText())
        }
        assertFalse(get<OidcLoginService>().isEnabled)
        assertNull(get<OidcLoginService>().label)
        assertNull(get<UserIdentityService>().identityOf(user))
        assertProtectedPage(callback(parametersOf("state", "x")), HttpStatusCode.BadRequest)
        assertEquals(0, provider.requests.size)
    }

    private companion object {
        const val PASSWORD = "securepassword"
        val JWT_SETTINGS = arrayOf(
            "jwt.audience" to "test-audience",
            "jwt.issuer" to "test-issuer",
            "jwt.realm" to "test-realm",
            "jwt.secret" to "test-secret-key-must-be-long-enough-for-hmac-sha-256-verification",
        )
    }
}
