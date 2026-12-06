package dev.dertyp.routing

import dev.dertyp.core.clientAddress
import dev.dertyp.services.quiz.QuizRequestLimiter
import dev.dertyp.services.quiz.QuizResultRequest
import dev.dertyp.services.quiz.QuizResultResponse
import dev.dertyp.services.quiz.QuizService
import dev.dertyp.services.quiz.QuizSubmitOutcome
import io.github.smiley4.ktoropenapi.config.RequestConfig
import io.github.smiley4.ktoropenapi.get
import io.github.smiley4.ktoropenapi.post
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.http.content.LocalFileContent
import io.ktor.server.application.ApplicationCall
import io.ktor.server.http.content.suppressCompression
import io.ktor.server.request.contentLength
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.utils.io.readRemaining
import kotlinx.io.readByteArray

object QuizPublicRoutes {
    const val PARAMETER_QUIZ_ID = "quizId"
    const val PATH_BUNDLE = "/quiz/{$PARAMETER_QUIZ_ID}/bundle"
    const val PATH_RESULT = "/quiz/{$PARAMETER_QUIZ_ID}/result"
    const val SESSION_HEADER = "X-Quiz-Session"
    const val MAX_BODY_BYTES = 4096L

    val HTTP_ROUTES: List<Pair<HttpMethod, String>> = listOf(
        HttpMethod.Get to PATH_BUNDLE,
        HttpMethod.Post to PATH_RESULT,
    )
}

private fun ApplicationCall.bearerToken(): String? {
    val header = request.headers[HttpHeaders.Authorization]?.trim() ?: return null
    val parts = header.split(' ', limit = 2)
    if (parts.size != 2 || !parts[0].equals("Bearer", ignoreCase = true)) return null
    return parts[1].trim().takeIf { it.isNotEmpty() }
}

private suspend fun ApplicationCall.refuseThrottled(quizService: QuizService, kind: QuizRequestLimiter.Kind): Boolean {
    val retryAfter = quizService.throttle(kind, clientAddress()) ?: return false
    response.header(HttpHeaders.RetryAfter, retryAfter.inWholeSeconds.coerceAtLeast(1))
    respond(HttpStatusCode.TooManyRequests)
    return true
}

private fun RequestConfig.quizAccess() {
    pathParameter<String>(QuizPublicRoutes.PARAMETER_QUIZ_ID) {
        description = "The id of the quiz as 32 lowercase hexadecimal characters."
    }
    headerParameter<String>(HttpHeaders.Authorization) {
        description = "Bearer followed by the access token derived from the quiz key."
        required = true
    }
}

fun Route.quizPublicRoutes(quizService: QuizService) {
    get(QuizPublicRoutes.PATH_BUNDLE, {
        tags("quiz")
        summary = "Download the encrypted bundle of a friend quiz."
        description = "Each download starts a new play session for one result. An unknown, ended or expired quiz, a wrong " +
            "token or turned off friend quizzes all answer the same 404."
        request { quizAccess() }
        response {
            HttpStatusCode.OK to {
                description = "The encrypted bundle."
                header<String>(QuizPublicRoutes.SESSION_HEADER) {
                    description = "The play session to send with the result. It is valid for 30 minutes and one result."
                }
                body<ByteArray> {
                    mediaTypes(ContentType.Application.OctetStream)
                }
            }
            HttpStatusCode.NotFound to { description = "The quiz cannot be played with this token." }
            HttpStatusCode.TooManyRequests to {
                description = "Too many requests from this address. The Retry-After header holds the seconds to wait."
            }
        }
    }) {
        if (call.refuseThrottled(quizService, QuizRequestLimiter.Kind.BUNDLE)) return@get
        val access = quizService.openBundle(call.parameters[QuizPublicRoutes.PARAMETER_QUIZ_ID], call.bearerToken())
            ?: return@get call.respond(HttpStatusCode.NotFound)
        call.suppressCompression()
        call.response.header(QuizPublicRoutes.SESSION_HEADER, access.sessionId)
        call.respond(LocalFileContent(access.file, ContentType.Application.OctetStream))
    }

    post(QuizPublicRoutes.PATH_RESULT, {
        tags("quiz")
        summary = "Submit the answers of a friend to a quiz."
        description = "The server scores the answers and stores the result for the creator of the quiz. The response holds " +
            "only the own score."
        request {
            quizAccess()
            headerParameter<String>(QuizPublicRoutes.SESSION_HEADER) {
                description = "The play session from the bundle download."
                required = true
            }
            body<QuizResultRequest> {
                description = "The name of the player, 1 to 24 characters, and one answer per question in question order. " +
                    "option is the picked index or -1 when the time ran out, ms the time taken in milliseconds."
            }
        }
        response {
            HttpStatusCode.OK to {
                description = "The score of the result and the points of each answer."
                body<QuizResultResponse>()
            }
            HttpStatusCode.BadRequest to { description = "The body is not a valid result for this quiz." }
            HttpStatusCode.NotFound to { description = "The quiz cannot be played with this token." }
            HttpStatusCode.Conflict to { description = "The play session is missing, expired, used or belongs to another quiz." }
            HttpStatusCode.Gone to { description = "The quiz holds the maximum number of results." }
            HttpStatusCode.PayloadTooLarge to { description = "The body is larger than 4096 bytes." }
            HttpStatusCode.UnprocessableEntity to { description = "The answers took longer than the play session has lasted." }
            HttpStatusCode.TooManyRequests to {
                description = "Too many requests from this address. The Retry-After header holds the seconds to wait."
            }
        }
    }) {
        if (call.refuseThrottled(quizService, QuizRequestLimiter.Kind.RESULT)) return@post
        val quiz = quizService.playableQuiz(call.parameters[QuizPublicRoutes.PARAMETER_QUIZ_ID], call.bearerToken())
            ?: return@post call.respond(HttpStatusCode.NotFound)
        val declared = call.request.contentLength()
        if (declared != null && declared > QuizPublicRoutes.MAX_BODY_BYTES) return@post call.respond(HttpStatusCode.PayloadTooLarge)
        val body = call.receiveChannel().readRemaining(QuizPublicRoutes.MAX_BODY_BYTES + 1).readByteArray()
        if (body.size > QuizPublicRoutes.MAX_BODY_BYTES) return@post call.respond(HttpStatusCode.PayloadTooLarge)

        when (val outcome = quizService.submitResult(quiz, call.request.headers[QuizPublicRoutes.SESSION_HEADER], body)) {
            is QuizSubmitOutcome.Accepted -> call.respond(HttpStatusCode.OK, outcome.response)
            QuizSubmitOutcome.Malformed -> call.respond(HttpStatusCode.BadRequest)
            QuizSubmitOutcome.SessionInvalid -> call.respond(HttpStatusCode.Conflict)
            QuizSubmitOutcome.TooFast -> call.respond(HttpStatusCode.UnprocessableEntity)
            QuizSubmitOutcome.Full -> call.respond(HttpStatusCode.Gone)
        }
    }
}
