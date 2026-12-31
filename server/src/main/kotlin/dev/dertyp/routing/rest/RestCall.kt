package dev.dertyp.routing.rest

import dev.dertyp.core.UnauthorizedException
import dev.dertyp.core.clientInfo
import dev.dertyp.core.getUser
import dev.dertyp.core.jsonFor
import dev.dertyp.core.sniffMediaType
import dev.dertyp.core.wire.WireJson
import dev.dertyp.services.ApiKeyPrincipal
import dev.dertyp.services.ApiPermissionCatalogue
import dev.dertyp.services.ThrottledException
import dev.dertyp.services.oidc.OidcProviderException
import dev.dertyp.utils.ResponseShaper
import dev.dertyp.utils.unwrapProxyTarget
import dev.dertyp.utils.withApiKeyGrants
import dev.dertyp.utils.withClientCompat
import io.ktor.http.CacheControl
import io.ktor.http.ContentDisposition
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.auth.principal
import io.ktor.server.request.receiveText
import io.ktor.server.response.cacheControl
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondFile
import io.ktor.server.response.respondText
import io.ktor.server.routing.RoutingContext
import io.ktor.server.sse.SSEServerContent
import io.ktor.sse.ServerSentEvent
import io.ktor.util.AttributeKey
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.serializer
import org.koin.ktor.ext.get
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.UndeclaredThrowableException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val RestBodyTextKey = AttributeKey<String>("RestBodyText")
private val RestBodyObjectKey = AttributeKey<JsonObject>("RestBodyObject")
private const val BodyMustBeObject = "Request body must be a JSON object with the fields of the request"

const val SseKeepAliveComment: String = "keep-alive"
val SseKeepAlivePeriod: Duration = 5.seconds

class RestCall<S : Any>(
    val call: ApplicationCall,
    val service: S,
    private val fileProvider: RestFileProvider?,
    private val fileAllowed: (String) -> Boolean,
) {
    @PublishedApi
    internal val json: WireJson = jsonFor(call.clientInfo)

    fun <T : Any> pathParam(name: String, convert: RestConverter<T>): T {
        val raw = call.parameters[name] ?: throw RestBindingException("Missing path parameter $name")
        return convert.convert(raw)
    }

    fun <T : Any> queryParam(name: String, convert: RestConverter<T>): T? {
        val raw = call.request.queryParameters[name]
        if (raw.isNullOrBlank()) return null
        return convert.convert(raw)
    }

    fun <T : Any> queryList(name: String, convert: RestConverter<T>): List<T>? {
        val values = call.request.queryParameters.getAll(name) ?: return null
        return values
            .flatMap { it.split(",") }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map(convert::convert)
    }

    fun <T : Any> querySet(name: String, convert: RestConverter<T>): Set<T>? = queryList(name, convert)?.toSet()

    suspend inline fun <reified T> queryJson(name: String): T? {
        val raw = call.request.queryParameters[name]
        if (raw.isNullOrBlank()) return null
        return try {
            json.decodeFromString(json.serializersModule.serializer<T>(), raw)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw RestBindingException("Invalid value for parameter $name: ${e.message}", e)
        }
    }

    suspend fun restBodyText(): String {
        call.attributes.getOrNull(RestBodyTextKey)?.let { return it }
        val text = call.receiveText()
        call.attributes.put(RestBodyTextKey, text)
        return text
    }

    suspend inline fun <reified T> receiveJsonBody(name: String): T {
        val text = restBodyText()
        return try {
            json.decodeFromString(json.serializersModule.serializer<T>(), text)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw RestBindingException("Invalid value for parameter $name: ${e.message}", e)
        }
    }

    suspend inline fun <reified T> receiveJsonBodyOrNull(name: String): T? =
        try {
            receiveJsonBody<T>(name)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

    @PublishedApi
    internal suspend fun restBodyObject(): JsonObject {
        call.attributes.getOrNull(RestBodyObjectKey)?.let { return it }
        val text = restBodyText()
        val parsed = if (text.isBlank()) {
            JsonObject(emptyMap())
        } else {
            val element = try {
                json.format.parseToJsonElement(text)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw RestBindingException(BodyMustBeObject, e)
            }
            element as? JsonObject ?: throw RestBindingException(BodyMustBeObject)
        }
        call.attributes.put(RestBodyObjectKey, parsed)
        return parsed
    }

    suspend inline fun <reified T> receiveJsonField(name: String): T {
        val serializer = json.serializersModule.serializer<T>()
        val element = restBodyObject()[name] ?: JsonNull
        if (element is JsonNull && !serializer.descriptor.isNullable) {
            throw RestBindingException("Missing body field '$name'")
        }
        return try {
            json.decodeFromJsonElement(serializer, element)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw RestBindingException("Invalid value for parameter $name: ${e.message}", e)
        }
    }

    suspend inline fun <reified T> receiveJsonFieldOrNull(name: String): T? {
        val element = restBodyObject()[name] ?: return null
        if (element is JsonNull) return null
        return try {
            json.decodeFromJsonElement(json.serializersModule.serializer<T>(), element)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    fun <T : Any> required(name: String, value: T?): T =
        value ?: throw IllegalArgumentException("Missing required parameter '$name'")

    suspend inline fun <R : Any> restInvoke(
        nullStatus: HttpStatusCode = HttpStatusCode.NotFound,
        block: () -> R?,
    ): R? {
        val result = try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return respondFailure(e)
        }
        if (result == null) {
            call.respond(nullStatus)
            return null
        }
        return result
    }

    @PublishedApi
    internal suspend fun respondFailure(e: Exception): Nothing? {
        val cause = when (e) {
            is UndeclaredThrowableException -> e.undeclaredThrowable ?: e
            is InvocationTargetException -> e.targetException ?: e
            else -> e
        }
        if (cause is CancellationException) throw cause
        if (cause !is Exception) throw cause
        if (call.response.isCommitted) throw cause
        val causes = generateSequence<Throwable>(cause) { it.cause }
        val throttled = causes.filterIsInstance<ThrottledException>().firstOrNull()
        if (throttled != null) {
            call.response.header(HttpHeaders.RetryAfter, throttled.retryAfterSeconds.toString())
            call.respond(HttpStatusCode.TooManyRequests, throttled.message ?: "Too many failed login attempts")
            return null
        }
        if (causes.any { it is OidcProviderException }) {
            call.respond(HttpStatusCode.BadGateway, cause.message.orEmpty())
            return null
        }
        when (cause) {
            is IllegalArgumentException -> call.respond(HttpStatusCode.BadRequest, cause.message ?: "Invalid arguments")
            is UnauthorizedException -> call.respond(HttpStatusCode.Forbidden, cause.message ?: "Unauthorized")
            else -> call.respond(HttpStatusCode.InternalServerError, cause.message ?: "Internal Server Error")
        }
        return null
    }

    suspend fun respondOk() {
        call.respond(HttpStatusCode.OK)
    }

    suspend inline fun <reified T> respondJson(value: T) {
        call.respondText(
            json.encodeToString(json.serializersModule.serializer<T>(), value),
            ContentType.Application.Json,
        )
    }

    suspend fun respondBytes(bytes: ByteArray) {
        val sniffed = sniffMediaType(bytes)?.takeIf {
            it.contentType.equals("image", ignoreCase = true) ||
                it.contentType.equals("video", ignoreCase = true)
        }
        if (sniffed == null) {
            call.respondBytes(bytes, ContentType.Application.OctetStream)
            return
        }
        call.response.header(HttpHeaders.ContentDisposition, ContentDisposition.Inline.toString())
        call.respondBytes(bytes, sniffed)
    }

    suspend fun respondBytesFlow(flow: Flow<ByteArray>) {
        call.respondBytesWriter {
            flow.collect { writeFully(it) }
        }
    }

    suspend inline fun <reified T : Any> respondSse(flow: Flow<T?>) {
        val itemSerializer = json.serializersModule.serializer<T>()
        call.response.cacheControl(CacheControl.NoCache(null))
        call.respond(SSEServerContent(call, handle = {
            send(ServerSentEvent(comments = SseKeepAliveComment))
            coroutineScope {
                val keepAlive = launch {
                    while (true) {
                        delay(SseKeepAlivePeriod)
                        send(ServerSentEvent(comments = SseKeepAliveComment))
                    }
                }
                try {
                    flow.collect { item ->
                        if (item != null) {
                            send(ServerSentEvent(data = json.encodeToString(itemSerializer, item)))
                        }
                    }
                } finally {
                    keepAlive.cancel()
                }
            }
        }))
    }

    suspend fun respondFile(functionName: String, args: List<Any?>): Boolean {
        if (!fileAllowed(functionName)) return false
        val streamInfo = fileProvider?.getFile(functionName, args) ?: return false
        call.response.header(HttpHeaders.AcceptRanges, "bytes")
        if (call.request.local.method == HttpMethod.Head) {
            call.respond(
                NoOutputWithContentLength(
                    contentType = streamInfo.contentType,
                    status = HttpStatusCode.OK,
                    contentLength = streamInfo.contentLength,
                ),
            )
        } else {
            call.response.header(HttpHeaders.ContentDisposition, inlineFileDisposition(streamInfo.fileName))
            call.respondFile(streamInfo.file)
        }
        return true
    }
}

private fun inlineFileDisposition(fileName: String): String {
    if (fileName.all { it.code < 0x80 }) {
        return ContentDisposition.Inline.withParameter(ContentDisposition.Parameters.FileName, fileName).toString()
    }
    val ascii = buildString {
        fileName.codePoints().forEach { appendCodePoint(if (it < 0x80) it else '_'.code) }
    }
    return ContentDisposition.Inline
        .withParameter(ContentDisposition.Parameters.FileName, ascii)
        .withParameter(ContentDisposition.Parameters.FileNameAsterisk, fileName)
        .toString()
}

suspend fun <S : Any> RoutingContext.restRoute(
    requireUser: Boolean,
    serviceInterface: Class<S>,
    factory: suspend RoutingContext.() -> S,
    body: suspend RestCall<S>.() -> Unit,
) {
    val user = if (requireUser) call.getUser() else null
    if (requireUser && user == null) {
        call.respond(HttpStatusCode.Unauthorized)
        return
    }
    val raw = factory()
    val fileProvider = unwrapProxyTarget(raw) as? RestFileProvider
    val apiKey = call.principal<ApiKeyPrincipal>()
    val catalogue = apiKey?.let { call.get<ApiPermissionCatalogue>() }
    val granted = if (apiKey != null && catalogue != null) {
        raw.withApiKeyGrants(serviceInterface, catalogue, apiKey.scopes)
    } else {
        raw
    }
    val fileAllowed: (String) -> Boolean = { functionName ->
        apiKey == null || catalogue?.allows(apiKey.scopes, serviceInterface, functionName) == true
    }
    val service = granted.withClientCompat(serviceInterface, ResponseShaper(call.clientInfo, user = user, call = call))
    try {
        RestCall(call, service, fileProvider, fileAllowed).body()
    } catch (e: RestBindingException) {
        if (call.response.isCommitted) throw e
        call.respond(HttpStatusCode.BadRequest, e.message ?: "Invalid arguments")
    }
}
