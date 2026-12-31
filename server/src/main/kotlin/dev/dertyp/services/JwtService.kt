package dev.dertyp.services

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import com.auth0.jwt.interfaces.Payload
import dev.dertyp.config.ServerConfig
import dev.dertyp.core.clientAddress
import dev.dertyp.core.date
import dev.dertyp.core.getUser
import dev.dertyp.core.plus
import dev.dertyp.core.toUUIDOrNull
import dev.dertyp.data.*
import io.github.smiley4.ktoropenapi.config.descriptors.ValueExampleDescriptor
import io.github.smiley4.ktoropenapi.delete
import io.github.smiley4.ktoropenapi.get
import io.github.smiley4.ktoropenapi.post
import io.github.smiley4.ktoropenapi.route
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.auth.HttpAuthHeader
import io.ktor.server.application.Application
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.authentication
import io.ktor.server.auth.jwt.JWTPrincipal
import io.ktor.server.auth.jwt.jwt
import io.ktor.server.auth.parseAuthorizationHeader
import io.ktor.server.request.path
import io.ktor.server.request.receive
import io.ktor.server.request.userAgent
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import kotlinx.coroutines.CancellationException
import org.koin.core.component.inject
import java.security.SecureRandom
import java.time.Instant
import java.util.UUID
import kotlin.io.encoding.Base64
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours

class JwtService(
    config: ServerConfig,
    private val userService: UserService,
    private val refreshTokenService: RefreshTokenService,
    private val sessionService: SessionService
) : Service() {
    private val authService by inject<AuthService>()

    val jwtAudience = config.jwt.audience
    val jwtIssuer = config.jwt.issuer
    val jwtRealm = config.jwt.realm
    val jwtSecret = config.jwt.secret

    fun authenticated(route: Route, routeBuilder: Route.() -> Unit) = route.authenticate(AUTH_PROVIDER) {
        route({
            securitySchemeNames("UserAuth")
        }) { routeBuilder() }
    }

    fun authenticate(application: Application) =
        application.authentication {
            jwt(AUTH_PROVIDER) {
                realm = jwtRealm
                verifier(
                    JWT
                        .require(Algorithm.HMAC256(jwtSecret))
                        .withAudience(jwtAudience)
                        .withIssuer(jwtIssuer)
                        .build()
                )
                authHeader { call ->
                    val token = call.request.cookies[AUTH_COOKIE]
                    if (token != null) return@authHeader HttpAuthHeader.Single("Bearer", token)
                    call.request.parseAuthorizationHeader()
                        ?.takeUnless { it is HttpAuthHeader.Single && it.blob.startsWith(ApiKeyService.KEY_PREFIX) }
                }
                validate { credential ->
                    validateToken(credential.payload)
                }
                challenge { _, _ ->
                    call.respond(HttpStatusCode.Unauthorized, "Token is not valid or has expired")
                }
                skipWhen { call ->
                    call.request.path() in UNAUTHENTICATED_PATHS
                }
            }
        }

    suspend fun validateToken(payload: Payload): JWTPrincipal? {
        if (!payload.audience.contains(jwtAudience)) return null
        val sessionId = payload.getClaim(CLAIM_SESSION).asString()?.toUUIDOrNull() ?: return null
        val username = payload.getClaim(CLAIM_USERNAME).asString() ?: return null
        val user = userService.findUserByUsername(username) ?: return null

        if (!sessionService.isSessionActive(sessionId)) return null
        if (!sessionService.sessionBelongsTo(sessionId, user.id)) return null

        return JWTPrincipal(payload)
    }

    suspend fun validateToken(token: String): JWTPrincipal? {
        return try {
            val verifier = JWT
                .require(Algorithm.HMAC256(jwtSecret))
                .withAudience(jwtAudience)
                .withIssuer(jwtIssuer)
                .build()
            val decoded = verifier.verify(token)
            validateToken(decoded)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    fun authenticate(route: Route) = route.apply {
        post(PATH_AUTHENTICATE, {
            request {
                body<AuthenticationRequest>()
            }
            response {
                HttpStatusCode.OK to {
                    body<AuthenticationResponse>()
                }
                HttpStatusCode.Unauthorized to {
                    body<String> {
                        example(ValueExampleDescriptor("message", AuthService.INVALID_CREDENTIALS))
                    }
                }
                HttpStatusCode.Forbidden to {
                    description = "The server does not accept passwords from this user."
                    body<String>()
                }
                HttpStatusCode.TooManyRequests to {
                    description = "Too many failed login attempts. The Retry-After header holds the seconds to wait."
                    body<String>()
                }
            }
        }) {
            val authenticationRequest = call.receive<AuthenticationRequest>()

            val token = try {
                authService.login(
                    username = authenticationRequest.username,
                    password = authenticationRequest.password,
                    clientAddress = call.clientAddress(),
                    userAgent = call.request.userAgent() ?: "Unknown"
                )
            } catch (e: LoginThrottledException) {
                call.response.header(HttpHeaders.RetryAfter, e.retryAfterSeconds)
                return@post call.respond(HttpStatusCode.TooManyRequests, e.message.orEmpty())
            } catch (e: PasswordLoginDisabledException) {
                return@post call.respond(HttpStatusCode.Forbidden, e.message.orEmpty())
            } catch (e: IllegalArgumentException) {
                return@post call.respond(HttpStatusCode.Unauthorized, e.message ?: AuthService.INVALID_CREDENTIALS)
            } catch (e: IllegalStateException) {
                return@post call.respond(HttpStatusCode.InternalServerError, e.message ?: AuthService.TOKEN_INSERT_FAILED)
            }

            call.respond(HttpStatusCode.OK, token)
        }

        post(PATH_REFRESH_TOKEN, {
            request {
                body<RefreshTokenRequest>()
            }
            response {
                HttpStatusCode.OK to {
                    body<AuthenticationResponse>()
                }
                HttpStatusCode.Unauthorized to {
                    body<String> {
                        example(ValueExampleDescriptor("message", AuthService.INVALID_REFRESH_TOKEN))
                    }
                }
            }
        }) {
            val refreshToken = call.receive<RefreshTokenRequest>().refreshToken

            val newToken = try {
                authService.refreshToken(refreshToken)
            } catch (e: IllegalArgumentException) {
                return@post call.respond(HttpStatusCode.Unauthorized, e.message ?: AuthService.INVALID_REFRESH_TOKEN)
            } catch (e: IllegalStateException) {
                return@post call.respond(HttpStatusCode.InternalServerError, e.message ?: AuthService.TOKEN_INSERT_FAILED)
            }

            call.respond(HttpStatusCode.OK, newToken)
        }

        authenticated(this) {
            post(PATH_REGISTER, {
                request {
                    body<AuthenticationRequest>()
                }

                response {
                    HttpStatusCode.OK to {
                        body<Map<String, String>> {
                            example(
                                ValueExampleDescriptor(
                                    "UserResponse",
                                    mapOf("userId" to UUID.randomUUID().toString())
                                )
                            )
                        }
                    }
                }
            }) {
                val callingUser =
                    call.getUser() ?: return@post call.respond(HttpStatusCode.Unauthorized, "Invalid user")
                if (!callingUser.isAdmin) return@post call.respond(
                    HttpStatusCode.Forbidden,
                    "Only admins can register new users"
                )

                val authenticationRequest = call.receive<AuthenticationRequest>()

                val user = userService.findUserByUsername(authenticationRequest.username)
                if (user != null) return@post call.respond(HttpStatusCode.Conflict, "User already exists")

                val newUser =
                    userService.createUser(authenticationRequest) ?: return@post call.respond(HttpStatusCode.BadRequest)

                call.respond(HttpStatusCode.OK, mapOf("userId" to newUser.id.toString()))
            }
            get(PATH_USER_INFO, {
                response {
                    HttpStatusCode.OK to {
                        body<UserInfo> {}
                    }
                }
            }) {
                val user = call.getUser() ?: return@get call.respond(HttpStatusCode.Unauthorized, "Invalid user")

                call.respond(HttpStatusCode.OK, UserInfo.fromUser(user))
            }
            get(PATH_SESSIONS, {
                response {
                    HttpStatusCode.OK to {
                        body<List<Session>> {}
                    }
                }
            }) {
                val user = call.getUser() ?: return@get call.respond(HttpStatusCode.Unauthorized, "Invalid user")
                val sessions = sessionService.getSessions(user.id)
                call.respond(HttpStatusCode.OK, sessions)
            }
            delete(PATH_SESSION, {
                request {
                    pathParameter<String>("sessionId") {
                        description = "The session id to deactivate."
                    }
                }
                response {
                    HttpStatusCode.OK to {
                        description = "Session deactivated."
                    }
                }
            }) {
                val user = call.getUser() ?: return@delete call.respond(HttpStatusCode.Unauthorized, "Invalid user")
                val sessionId = call.parameters["sessionId"]?.toUUIDOrNull() ?: return@delete call.respond(
                    HttpStatusCode.BadRequest
                )

                sessionService.deactivateSession(sessionId, user.id)
                call.respond(HttpStatusCode.OK)
            }
        }
    }

    suspend fun generateToken(user: User, sessionId: UUID?): AuthenticationResponse? {
        val expiresAt = Instant.now().toEpochMilli().date + ACCESS_TOKEN_LIFETIME

        val token = JWT.create()
            .withAudience(jwtAudience)
            .withIssuer(jwtIssuer)
            .withClaim(CLAIM_USERNAME, user.username)
            .apply {
                if (sessionId != null) {
                    withClaim(CLAIM_SESSION, sessionId.toString())
                }
            }
            .withExpiresAt(expiresAt)
            .sign(Algorithm.HMAC256(jwtSecret))

        val refreshToken = generateRefreshToken()

        if (refreshTokenService.createToken(user.id, REFRESH_TOKEN_LIFETIME, refreshToken, sessionId) == null)
            return null

        return AuthenticationResponse(
            token = token,
            refreshToken = refreshToken,
            expiresAt = expiresAt
        )
    }

    fun generateRefreshToken(): String {
        val random = SecureRandom.getInstanceStrong()
        val bytes = ByteArray(192)
        random.nextBytes(bytes)
        return Base64.UrlSafe.encode(bytes).take(255)
    }

    companion object {
        val ACCESS_TOKEN_LIFETIME = 24.hours
        val REFRESH_TOKEN_LIFETIME = 30.days

        const val AUTH_PROVIDER = "synara-auth"
        const val AUTH_COOKIE = "synara-auth"
        const val CLAIM_USERNAME = "usr"
        const val CLAIM_SESSION = "ses"

        const val PATH_AUTHENTICATE = "/authenticate"
        const val PATH_REFRESH_TOKEN = "/refresh-token"
        const val PATH_REGISTER = "/register"
        const val PATH_USER_INFO = "/userInfo"
        const val PATH_SESSIONS = "/sessions"
        const val PATH_SESSION = "/sessions/{sessionId}"

        val UNAUTHENTICATED_PATHS: Set<String> = ISyncService.SyncServiceType.entries
            .map { "/sync/${it.name}/callback" }
            .toSet()

        val HTTP_ROUTES: List<Pair<HttpMethod, String>> = listOf(
            HttpMethod.Post to PATH_AUTHENTICATE,
            HttpMethod.Post to PATH_REFRESH_TOKEN,
            HttpMethod.Post to PATH_REGISTER,
            HttpMethod.Get to PATH_USER_INFO,
            HttpMethod.Get to PATH_SESSIONS,
            HttpMethod.Delete to PATH_SESSION,
        )
    }
}
