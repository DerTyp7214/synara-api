package dev.dertyp.services.oidc

import dev.dertyp.config.OidcConfig
import dev.dertyp.config.ServerConfig
import dev.dertyp.core.Pkce
import dev.dertyp.data.AuthenticationResponse
import dev.dertyp.data.LoginOptions
import dev.dertyp.data.OidcLoginCompletion
import dev.dertyp.data.OidcLoginRequest
import dev.dertyp.data.OidcLoginStart
import dev.dertyp.data.OidcOption
import dev.dertyp.data.PasswordLogin
import dev.dertyp.data.User
import dev.dertyp.platformDateFromEpochMilliseconds
import dev.dertyp.routing.OidcRoutes
import dev.dertyp.services.AuthService
import dev.dertyp.services.RequestLimiter
import dev.dertyp.services.Service
import dev.dertyp.services.ThrottledException
import dev.dertyp.services.UserService
import io.ktor.http.Parameters
import io.ktor.http.encodeURLParameter
import kotlinx.coroutines.CancellationException
import java.security.MessageDigest
import java.time.Clock
import java.util.UUID
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

sealed interface OidcCallbackResult {
    data class Redirect(val url: String) : OidcCallbackResult
    data class ConfirmLogin(val form: OidcConfirmationForm, val username: String) : OidcCallbackResult
    data class ConfirmLink(val form: OidcConfirmationForm, val identity: String, val username: String) : OidcCallbackResult
    data class LinkRefused(val message: String) : OidcCallbackResult
    data object UnknownState : OidcCallbackResult
}

data class OidcConfirmationForm(val url: String, val token: String, val formActionSources: List<String>)

sealed interface OidcConfirmation {
    data class SignedIn(val url: String) : OidcConfirmation
    data class SignInRefused(val message: String) : OidcConfirmation
    data class Linked(val identity: String, val username: String) : OidcConfirmation
    data class LinkRefused(val message: String) : OidcConfirmation
    data object UnknownToken : OidcConfirmation
}

class OidcLoginService(
    private val serverConfig: ServerConfig,
    private val providerClient: OidcProviderClient,
    private val tokenVerifier: OidcTokenVerifier,
    private val userIdentityService: UserIdentityService,
    private val userService: UserService,
    private val authService: AuthService,
    private val clock: Clock,
) : Service() {
    private sealed interface Purpose {
        class Login(val target: RedirectTarget, val clientState: String, val codeChallenge: String) : Purpose
        class Link(val userId: UUID) : Purpose
    }

    private class PendingSignIn(val purpose: Purpose, val nonce: String, val codeVerifier: String)

    private class IssuedCode(val userId: UUID, val codeChallenge: String)

    private sealed interface PendingConfirmation {
        class Login(val userId: UUID, val purpose: Purpose.Login) : PendingConfirmation
        class Link(val userId: UUID, val username: String, val identity: OidcIdentity) : PendingConfirmation
    }

    private val pendingLogins = OneTimeStore<PendingSignIn>(SIGN_IN_LIFETIME, clock)
    private val pendingLinks = OneTimeStorePerOwner<UUID, PendingSignIn>(SIGN_IN_LIFETIME, clock)
    private val loginConfirmations = OneTimeStore<PendingConfirmation.Login>(CONFIRMATION_LIFETIME, clock)
    private val linkConfirmations = OneTimeStorePerOwner<UUID, PendingConfirmation.Link>(CONFIRMATION_LIFETIME, clock)
    private val issuedCodes = OneTimeStore<IssuedCode>(CODE_LIFETIME, clock)
    private val startLimiter = RequestLimiter(START_LIMIT, LIMIT_WINDOW)
    private val passwordLogin: PasswordLogin = serverConfig.passwordLogin
    private val redirectTargets by lazy { OidcRedirectTargets(config(), serverConfig.proxy) }

    val isEnabled: Boolean get() = serverConfig.oidc != null
    val label: String? get() = serverConfig.oidc?.label

    fun loginOptions(): LoginOptions = LoginOptions(
        passwordLogin = passwordLogin,
        oidc = label?.let(::OidcOption),
    )

    suspend fun startLogin(request: OidcLoginRequest, clientAddress: String): OidcLoginStart {
        config()
        startLimiter.tryAcquire(clientAddress)?.let { throw ThrottledException("Too many sign-in attempts", it) }
        require(request.codeChallenge.matches(CODE_CHALLENGE)) { "The code challenge is not a base64url SHA-256 hash" }
        require(request.state.length in 1..MAX_STATE_LENGTH) { "The state must have 1 to $MAX_STATE_LENGTH characters" }
        val target = redirectTargets.accept(request.redirectUri)
            ?: throw IllegalArgumentException("This server does not allow the sign-in to return to this redirect address")
        return start(Purpose.Login(target, request.state, request.codeChallenge))
    }

    suspend fun finishLogin(
        completion: OidcLoginCompletion,
        clientAddress: String,
        userAgent: String,
    ): AuthenticationResponse {
        config()
        val issued = issuedCodes.take(completion.code)
        if (issued == null || !provesChallenge(completion.codeVerifier, issued.codeChallenge)) {
            throw IllegalArgumentException(INVALID_CODE)
        }
        val user = userService.findUserById(issued.userId) ?: throw IllegalArgumentException(INVALID_CODE)
        return authService.openSession(user, clientAddress, userAgent)
    }

    suspend fun startLink(user: User): OidcLoginStart {
        config()
        require(userIdentityService.identityOf(user.id) == null) { ALREADY_LINKED }
        return start(Purpose.Link(user.id))
    }

    suspend fun handleCallback(parameters: Parameters): OidcCallbackResult {
        val pending = parameters["state"]?.let { pendingLogins.take(it) ?: pendingLinks.take(it) }
            ?: return OidcCallbackResult.UnknownState
        return try {
            val identity = authenticate(pending, parameters)
            when (val purpose = pending.purpose) {
                is Purpose.Login -> completeLogin(purpose, identity)
                is Purpose.Link -> requestConfirmation(purpose, identity)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: OidcException) {
            failed(pending.purpose, e.error, e.message)
        } catch (e: Exception) {
            logger.error("OpenID Connect sign-in failed", e)
            failed(pending.purpose, OidcError.SERVER_ERROR, SERVER_FAILURE)
        }
    }

    suspend fun confirm(confirmationToken: String): OidcConfirmation {
        val pending = loginConfirmations.take(confirmationToken)
            ?: linkConfirmations.take(confirmationToken)
            ?: return OidcConfirmation.UnknownToken
        return try {
            when (pending) {
                is PendingConfirmation.Login -> confirmLogin(pending)
                is PendingConfirmation.Link -> confirmLink(pending)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("The confirmation of an OpenID Connect sign-in failed", e)
            when (pending) {
                is PendingConfirmation.Login -> OidcConfirmation.SignInRefused(SERVER_FAILURE)
                is PendingConfirmation.Link -> OidcConfirmation.LinkRefused(SERVER_FAILURE)
            }
        }
    }

    private suspend fun confirmLogin(pending: PendingConfirmation.Login): OidcConfirmation {
        val user = userService.findUserById(pending.userId) ?: return OidcConfirmation.SignInRefused(ACCOUNT_MISSING)
        return OidcConfirmation.SignedIn(answerWithCode(pending.purpose, user))
    }

    private suspend fun confirmLink(pending: PendingConfirmation.Link): OidcConfirmation {
        val result = userIdentityService.link(pending.userId, pending.identity)
        if (result != LinkResult.LINKED) return OidcConfirmation.LinkRefused(refusalOf(result))
        logger.info("\"${pending.username.forLog()}\" connected an OpenID Connect identity")
        return OidcConfirmation.Linked(pending.identity.label, pending.username.withoutHiddenCharacters())
    }

    private suspend fun start(purpose: Purpose): OidcLoginStart {
        val config = config()
        val pending = PendingSignIn(purpose, nonce = Pkce.randomToken(), codeVerifier = Pkce.randomToken())
        val expiresAt = clock.millis() + SIGN_IN_LIFETIME.inWholeMilliseconds
        val authorizationUrl = providerClient.authorizationUrl(
            callbackUrl = callbackUrl(config),
            state = when (purpose) {
                is Purpose.Login -> pendingLogins.put(pending)
                is Purpose.Link -> pendingLinks.put(purpose.userId, pending)
            },
            nonce = pending.nonce,
            codeChallenge = Pkce.challenge(pending.codeVerifier),
        )
        return OidcLoginStart(authorizationUrl, platformDateFromEpochMilliseconds(expiresAt))
    }

    private suspend fun authenticate(pending: PendingSignIn, parameters: Parameters): OidcIdentity {
        val config = config()
        parameters["iss"]?.let { issuer ->
            if (issuer != config.issuer) refuse("The callback names another issuer than OIDC_ISSUER")
        }
        parameters["error"]?.let { error ->
            logger.warn("The OpenID Connect provider ended the sign-in with the error \"${error.forLog()}\"")
            if (error == OidcError.ACCESS_DENIED.code) {
                throw OidcException(OidcError.ACCESS_DENIED, "The sign-in was cancelled or refused at the provider.")
            }
            throw OidcProviderException("The sign-in provider ended the sign-in with an error.")
        }
        val code = parameters["code"]?.takeIf { it.isNotEmpty() } ?: refuse("The callback has no code")
        val tokens = providerClient.redeem(callbackUrl(config), code, pending.codeVerifier)
        val claims = tokenVerifier.verify(config, tokens.idToken, pending.nonce)
        val userInfo = providerClient.userInfo(tokens.accessToken)
        if (userInfo != null && userInfo.text("sub") != claims.text("sub")) {
            refuse("The userinfo endpoint answered for another subject than the ID token")
        }
        return OidcIdentity.of(config.issuer, config.groupsClaim, claims, userInfo)
            ?: refuse("The ID token has no usable subject")
    }

    private suspend fun completeLogin(purpose: Purpose.Login, identity: OidcIdentity): OidcCallbackResult {
        val user = userIdentityService.signIn(config(), identity)
        return when (val target = purpose.target) {
            is RedirectTarget.WebAdmin -> OidcCallbackResult.Redirect(answerWithCode(purpose, user))
            is RedirectTarget.App -> OidcCallbackResult.ConfirmLogin(
                form = confirmationForm(
                    loginConfirmations.put(PendingConfirmation.Login(user.id, purpose)), target.formActionSource
                ),
                username = user.username.withoutHiddenCharacters(),
            )
        }
    }

    private suspend fun requestConfirmation(purpose: Purpose.Link, identity: OidcIdentity): OidcCallbackResult {
        userIdentityService.linkConflict(purpose.userId, identity)
            ?.let { return OidcCallbackResult.LinkRefused(refusalOf(it)) }
        val user = userService.findUserById(purpose.userId)
            ?: return OidcCallbackResult.LinkRefused(refusalOf(LinkResult.ACCOUNT_MISSING))
        return OidcCallbackResult.ConfirmLink(
            form = confirmationForm(linkConfirmations.put(user.id, PendingConfirmation.Link(user.id, user.username, identity))),
            identity = identity.label,
            username = user.username.withoutHiddenCharacters(),
        )
    }

    private fun confirmationForm(token: String, vararg redirectSources: String): OidcConfirmationForm {
        val config = config()
        return OidcConfirmationForm(
            url = "${config.publicUrl}${OidcRoutes.PATH_CONFIRM}",
            token = token,
            formActionSources = listOf(config.publicOrigin, *redirectSources),
        )
    }

    private fun answerWithCode(purpose: Purpose.Login, user: User): String =
        answer(purpose, "code" to issuedCodes.put(IssuedCode(user.id, purpose.codeChallenge)))

    private fun failed(purpose: Purpose, error: OidcError, message: String): OidcCallbackResult = when (purpose) {
        is Purpose.Login -> OidcCallbackResult.Redirect(
            answer(purpose, "error" to error.code, "error_description" to message)
        )

        is Purpose.Link -> OidcCallbackResult.LinkRefused(message)
    }

    private fun answer(purpose: Purpose.Login, vararg values: Pair<String, String>): String {
        val query = (values.toList() + ("state" to purpose.clientState))
            .joinToString("&") { (name, value) -> "$name=${value.encodeURLParameter()}" }
        return "${purpose.target.url}?$query"
    }

    private fun refusalOf(result: LinkResult): String = when (result) {
        LinkResult.IDENTITY_TAKEN -> "This identity is already connected to another Synara account."
        LinkResult.ACCOUNT_ALREADY_LINKED -> ALREADY_LINKED
        LinkResult.ACCOUNT_MISSING -> ACCOUNT_MISSING
        LinkResult.LINKED -> error("A stored link is no refusal")
    }

    private fun provesChallenge(codeVerifier: String, codeChallenge: String): Boolean =
        codeVerifier.matches(CODE_VERIFIER) &&
            MessageDigest.isEqual(Pkce.challenge(codeVerifier).toByteArray(), codeChallenge.toByteArray())

    private fun callbackUrl(config: OidcConfig): String = "${config.publicUrl}${OidcRoutes.PATH_CALLBACK}"

    private fun config(): OidcConfig = requireNotNull(serverConfig.oidc) { NOT_CONFIGURED }

    private fun refuse(reason: String): Nothing {
        logger.error(reason)
        throw OidcProviderException(OidcProviderException.INVALID_ANSWER)
    }

    companion object {
        val SIGN_IN_LIFETIME = 10.minutes
        val CODE_LIFETIME = 60.seconds
        val CONFIRMATION_LIFETIME = 5.minutes
        val LIMIT_WINDOW = 10.minutes
        const val START_LIMIT = 300
        const val NOT_CONFIGURED = "This server offers no single sign-on"
        const val INVALID_CODE = "The sign-in code is invalid or expired. Sign in again."
        const val ALREADY_LINKED = "This Synara account is already connected to an identity. Disconnect it first."
        const val ACCOUNT_MISSING = "The Synara account no longer exists."
        const val SERVER_FAILURE = "Something went wrong on the Synara server."
        private const val MAX_STATE_LENGTH = 512
        private val CODE_CHALLENGE = Regex("[A-Za-z0-9_-]{43}")
        private val CODE_VERIFIER = Regex("[A-Za-z0-9._~-]{43,128}")
    }
}
