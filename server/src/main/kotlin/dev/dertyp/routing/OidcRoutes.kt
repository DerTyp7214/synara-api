package dev.dertyp.routing

import dev.dertyp.services.oidc.OidcCallbackResult
import dev.dertyp.services.oidc.OidcConfirmation
import dev.dertyp.services.oidc.OidcConfirmationForm
import dev.dertyp.services.oidc.OidcLoginService
import io.github.smiley4.ktoropenapi.config.ResponsesConfig
import io.github.smiley4.ktoropenapi.get
import io.github.smiley4.ktoropenapi.post
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.URLDecodeException
import io.ktor.http.parseQueryString
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.html.respondHtml
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.request.path
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.application
import io.ktor.utils.io.readRemaining
import kotlinx.html.*
import kotlinx.io.readByteArray
import java.security.MessageDigest
import kotlin.io.encoding.Base64

object OidcRoutes {
    const val PATH_CALLBACK = "/oidc/callback"
    const val PATH_CONFIRM = "/oidc/confirm"
    const val FIELD_TOKEN = "token"
    const val MAX_BODY_BYTES = 1024L

    val HTTP_ROUTES: List<Pair<HttpMethod, String>> = listOf(
        HttpMethod.Get to PATH_CALLBACK,
        HttpMethod.Post to PATH_CONFIRM,
    )
}

private const val PAGE_STYLE =
    ":root{color-scheme:light dark}" +
        "body{font-family:system-ui,sans-serif;max-width:32rem;margin:15vh auto 0;padding:0 1.5rem;line-height:1.5}" +
        "h1{font-size:1.4rem}" +
        "strong{overflow-wrap:anywhere}" +
        "button{font:inherit;padding:.6rem 1.4rem;border:0;border-radius:.5rem;background:#5b4bd6;color:#fff;cursor:pointer}"

private val styleHash = Base64.encode(MessageDigest.getInstance("SHA-256").digest(PAGE_STYLE.toByteArray()))

private fun contentSecurityPolicy(formActionSources: List<String>): String =
    "default-src 'none'; style-src 'sha256-$styleHash'; form-action ${(listOf("'self'") + formActionSources).joinToString(" ")}; " +
        "frame-ancestors 'none'; base-uri 'none'; sandbox allow-forms"

private fun ApplicationCall.protectAnswer() {
    response.header(HttpHeaders.CacheControl, "no-store")
    response.header("Referrer-Policy", "no-referrer")
}

private suspend fun ApplicationCall.redirectBrowser(url: String) {
    protectAnswer()
    response.header(HttpHeaders.Location, url)
    respond(HttpStatusCode.SeeOther)
}

private suspend fun ApplicationCall.respondPage(
    status: HttpStatusCode,
    heading: String,
    formActionSources: List<String> = emptyList(),
    content: BODY.() -> Unit,
) {
    protectAnswer()
    response.header("Content-Security-Policy", contentSecurityPolicy(formActionSources))
    response.header("X-Frame-Options", "DENY")
    response.header("X-Content-Type-Options", "nosniff")
    respondHtml(status) {
        attributes["lang"] = "en"
        head {
            meta { charset = "utf-8" }
            meta {
                name = "viewport"
                this.content = "width=device-width, initial-scale=1"
            }
            title("$heading - Synara")
            style { unsafe { +PAGE_STYLE } }
        }
        body {
            h1 { +heading }
            content()
        }
    }
}

private suspend fun ApplicationCall.respondMessage(status: HttpStatusCode, heading: String, message: String) =
    respondPage(status, heading) { p { +message } }

private suspend fun ApplicationCall.respondUnknownState() = respondMessage(
    HttpStatusCode.BadRequest,
    "This sign-in is no longer valid",
    "It has expired or was already used. Go back to Synara and start again."
)

private fun ApplicationCall.hasReadableQuery(): Boolean = try {
    request.queryParameters.names()
    true
} catch (_: URLDecodeException) {
    false
} catch (_: BadRequestException) {
    false
}

private fun BODY.confirmationForm(form: OidcConfirmationForm, buttonText: String) =
    form(action = form.url, method = FormMethod.post) {
        hiddenInput(name = OidcRoutes.FIELD_TOKEN) { value = form.token }
        button(type = ButtonType.submit) { +buttonText }
    }

private suspend fun ApplicationCall.respondLoginConfirmation(result: OidcCallbackResult.ConfirmLogin) =
    respondPage(HttpStatusCode.OK, "Sign in to Synara?", result.form.formActionSources) {
        p {
            +"An app on this device wants to sign in to the Synara account "
            strong { +result.username }
            +"."
        }
        p { +"If you did not start this in a Synara app, close this page." }
        confirmationForm(result.form, "Sign in")
    }

private suspend fun ApplicationCall.respondLinkConfirmation(result: OidcCallbackResult.ConfirmLink) =
    respondPage(HttpStatusCode.OK, "Connect this identity?", result.form.formActionSources) {
        p {
            +"Connect "
            strong { +result.identity }
            +" to the Synara account "
            strong { +result.username }
            +"?"
        }
        p { +"Whoever signs in with this identity then has access to that account. If you did not start this in Synara, close this page." }
        confirmationForm(result.form, "Connect")
    }

private fun ResponsesConfig.page(status: HttpStatusCode, text: String) {
    status to {
        description = text
        body<String> { mediaTypes(ContentType.Text.Html) }
    }
}

fun Route.oidcRoutes(oidcLoginService: OidcLoginService) {
    application.intercept(ApplicationCallPipeline.Plugins) {
        if (call.request.path() == OidcRoutes.PATH_CALLBACK && !call.hasReadableQuery()) {
            call.respondUnknownState()
            finish()
        }
    }

    get(OidcRoutes.PATH_CALLBACK, {
        tags("oidc")
        summary = "Return address of the OpenID Connect provider."
        description = "The provider sends the browser here after a sign-in. A sign-in to the web admin continues at its address " +
            "with code and state. A sign-in to an app and the connection of an identity to an account continue with a page " +
            "that asks for confirmation. A failed sign-in continues at the redirect address of the client with error, " +
            "error_description and state."
        request {
            queryParameter<String>("state") { description = "The value this server gave the provider. It is valid once." }
            queryParameter<String>("code") {
                description = "The authorization code of the provider."
                required = false
            }
            queryParameter<String>("iss") {
                description = "The issuer of the answer."
                required = false
            }
            queryParameter<String>("error") {
                description = "The error of the provider, sent in place of a code."
                required = false
            }
        }
        response {
            HttpStatusCode.SeeOther to {
                description = "The sign-in continues at the redirect address of the client."
                header<String>(HttpHeaders.Location) { description = "The redirect address with the answer." }
            }
            page(HttpStatusCode.OK, "A page that asks to confirm the sign-in to an app or the connection of the identity.")
            page(HttpStatusCode.BadRequest, "The state is unknown, expired or used.")
            page(HttpStatusCode.Conflict, "The identity was not connected to the account, for example because the provider refused it.")
        }
    }) {
        when (val result = oidcLoginService.handleCallback(call.request.queryParameters)) {
            is OidcCallbackResult.Redirect -> call.redirectBrowser(result.url)

            is OidcCallbackResult.ConfirmLogin -> call.respondLoginConfirmation(result)

            is OidcCallbackResult.ConfirmLink -> call.respondLinkConfirmation(result)

            is OidcCallbackResult.LinkRefused ->
                call.respondMessage(HttpStatusCode.Conflict, "The identity was not connected", result.message)

            OidcCallbackResult.UnknownState -> call.respondUnknownState()
        }
    }

    post(OidcRoutes.PATH_CONFIRM, {
        tags("oidc")
        summary = "Confirm the sign-in to an app or the connection of an identity to an account."
        description = "Sent by the confirmation page of the callback."
        request {
            body<String> {
                description = "The form with the field ${OidcRoutes.FIELD_TOKEN}, which holds the confirmation of the page. It is " +
                    "valid once and for five minutes."
                mediaTypes(ContentType.Application.FormUrlEncoded)
            }
        }
        response {
            HttpStatusCode.SeeOther to {
                description = "The sign-in continues at the redirect address of the app."
                header<String>(HttpHeaders.Location) { description = "The redirect address with code and state." }
            }
            page(HttpStatusCode.OK, "The identity is connected.")
            page(HttpStatusCode.BadRequest, "The confirmation is unknown, expired or used.")
            page(HttpStatusCode.Conflict, "The sign-in cannot be completed or the identity cannot be connected to the account.")
        }
    }) {
        val body = call.receiveChannel().readRemaining(OidcRoutes.MAX_BODY_BYTES).readByteArray().decodeToString()
        val token = try {
            parseQueryString(body)[OidcRoutes.FIELD_TOKEN].orEmpty()
        } catch (_: URLDecodeException) {
            ""
        }
        when (val result = oidcLoginService.confirm(token)) {
            is OidcConfirmation.SignedIn -> call.redirectBrowser(result.url)

            is OidcConfirmation.SignInRefused ->
                call.respondMessage(HttpStatusCode.Conflict, "You were not signed in", result.message)

            is OidcConfirmation.Linked -> call.respondPage(HttpStatusCode.OK, "Identity connected") {
                p {
                    strong { +result.identity }
                    +" now signs in to the Synara account "
                    strong { +result.username }
                    +". You can close this page and return to Synara."
                }
            }

            is OidcConfirmation.LinkRefused ->
                call.respondMessage(HttpStatusCode.Conflict, "The identity was not connected", result.message)

            OidcConfirmation.UnknownToken -> call.respondMessage(
                HttpStatusCode.BadRequest,
                "This confirmation is no longer valid",
                "It has expired or was already used. Go back to Synara and start again."
            )
        }
    }
}
