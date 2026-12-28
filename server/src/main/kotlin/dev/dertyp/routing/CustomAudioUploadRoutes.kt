package dev.dertyp.routing

import dev.dertyp.core.getUser
import dev.dertyp.data.CustomMetadata
import dev.dertyp.data.UserCapability
import dev.dertyp.serializers.AppJson
import dev.dertyp.services.ApiKeyPrincipal
import dev.dertyp.services.ApiPermissionCatalogue
import dev.dertyp.services.CustomAudioService
import dev.dertyp.services.CustomAudioTooLargeException
import dev.dertyp.services.ICustomAudioService
import io.github.smiley4.ktoropenapi.post
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.ContentDisposition
import io.ktor.http.HttpHeaders
import io.ktor.http.cio.MultipartEvent
import io.ktor.http.cio.parseMultipart
import io.ktor.server.application.ApplicationCall
import io.ktor.server.auth.principal
import io.ktor.server.request.contentLength
import io.ktor.server.request.contentType
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.discard
import io.ktor.utils.io.readRemaining
import kotlinx.coroutines.coroutineScope
import kotlinx.io.readByteArray
import java.io.File
import java.io.IOException
import java.util.UUID

object CustomAudioUploadRoutes {
    const val PATH_UPLOAD = "/customAudio/upload"
    const val PARAMETER_FILE_NAME = "fileName"
    const val PART_FILE = "file"
    const val PART_METADATA = "metadata"
    const val PART_COVER = "cover"
    const val MAX_UPLOAD_BYTES = 4L * 1024 * 1024 * 1024
    const val MAX_METADATA_BYTES = 1L * 1024 * 1024
    const val MAX_COVER_BYTES = 32L * 1024 * 1024
    const val GRANT_FUNCTION = "uploadCustomAudio"

    val TEXT_PARAMETERS: List<Pair<String, String>> = listOf(
        "title" to "The title of the song.",
        "album" to "The name of the album.",
        "year" to "The release year. Ignored when releaseDate is given.",
        "releaseDate" to "The release date as yyyy, yyyy-MM or yyyy-MM-dd.",
        "genre" to "The musical genre.",
        "isrc" to "The ISRC of the recording.",
        "barcode" to "The barcode (UPC or EAN) of the release.",
        "musicBrainzRecordingId" to "The MusicBrainz recording id, written as MUSICBRAINZ_TRACKID.",
        "musicBrainzReleaseId" to "The MusicBrainz release id, written as MUSICBRAINZ_ALBUMID.",
        "musicBrainzReleaseGroupId" to "The MusicBrainz release group id.",
        "sourceUrl" to "The URL the track comes from, written as the URL tag.",
    )
    val LIST_PARAMETERS: List<Pair<String, String>> = listOf(
        "artist" to "An artist name. Repeat the parameter for several artists.",
        "albumArtist" to "An album artist name. Repeat the parameter for several album artists.",
    )
    val INT_PARAMETERS: List<Pair<String, String>> = listOf(
        "trackNumber" to "The position of the track on its disc.",
        "trackTotal" to "The number of tracks on the disc.",
        "discNumber" to "The number of the disc.",
        "discTotal" to "The number of discs of the release.",
    )
    const val PARAMETER_EXPLICIT = "explicit"

    val HTTP_ROUTES: List<Pair<HttpMethod, String>> = listOf(
        HttpMethod.Post to PATH_UPLOAD,
    )
}

private class UploadRejected(val status: HttpStatusCode, message: String) : Exception(message)

private val refusedContentTypes = listOf(
    ContentType.Application.Json,
    ContentType.Application.FormUrlEncoded,
)

private fun Parameters.text(name: String): String? = this[name]?.trim()?.takeIf { it.isNotEmpty() }

private fun Parameters.int(name: String): Int? = text(name)?.let {
    it.toIntOrNull() ?: throw UploadRejected(HttpStatusCode.BadRequest, "Query parameter $name must be a number")
}

private fun Parameters.list(name: String): List<String>? =
    getAll(name)?.map { it.trim() }?.filter { it.isNotEmpty() }?.takeIf { it.isNotEmpty() }

private fun queryMetadata(query: Parameters): CustomMetadata? {
    val explicit = query.text(CustomAudioUploadRoutes.PARAMETER_EXPLICIT)?.let {
        it.toBooleanStrictOrNull()
            ?: throw UploadRejected(HttpStatusCode.BadRequest, "Query parameter explicit must be true or false")
    }
    val metadata = CustomMetadata(
        title = query.text("title"),
        artists = query.list("artist"),
        album = query.text("album"),
        year = query.text("year"),
        genre = query.text("genre"),
        albumArtists = query.list("albumArtist"),
        trackNumber = query.int("trackNumber"),
        trackTotal = query.int("trackTotal"),
        discNumber = query.int("discNumber"),
        discTotal = query.int("discTotal"),
        releaseDate = query.text("releaseDate"),
        isrc = query.text("isrc"),
        barcode = query.text("barcode"),
        musicBrainzRecordingId = query.text("musicBrainzRecordingId"),
        musicBrainzReleaseId = query.text("musicBrainzReleaseId"),
        musicBrainzReleaseGroupId = query.text("musicBrainzReleaseGroupId"),
        sourceUrl = query.text("sourceUrl"),
        explicit = explicit,
    )
    return metadata.takeUnless { it == CustomMetadata() }
}

private fun parseMetadataPart(text: String): CustomMetadata = try {
    AppJson.decodeFromString(CustomMetadata.serializer(), text)
} catch (e: Exception) {
    throw UploadRejected(HttpStatusCode.BadRequest, "The metadata part is not valid CustomMetadata JSON: ${e.message}")
}

private fun ApplicationCall.uploadGranted(catalogue: ApiPermissionCatalogue): Boolean {
    val apiKey = principal<ApiKeyPrincipal>() ?: return true
    return catalogue.allows(apiKey.scopes, ICustomAudioService::class.java, CustomAudioUploadRoutes.GRANT_FUNCTION)
}

private class ReceivedUpload(val file: File, val metadata: CustomMetadata?)

private suspend fun ApplicationCall.receiveRawUpload(service: CustomAudioService, fileName: String?): ReceivedUpload {
    val name = fileName ?: throw UploadRejected(HttpStatusCode.BadRequest, "Missing query parameter fileName")
    val metadata = queryMetadata(request.queryParameters)
    return ReceivedUpload(service.receiveUpload(receiveChannel(), name, CustomAudioUploadRoutes.MAX_UPLOAD_BYTES), metadata)
}

private suspend fun ByteReadChannel.readLimited(limit: Long, part: String): ByteArray {
    val bytes = readRemaining(limit + 1).readByteArray()
    if (bytes.size > limit) {
        throw UploadRejected(HttpStatusCode.PayloadTooLarge, "The $part part is larger than $limit bytes")
    }
    return bytes
}

private suspend fun ApplicationCall.receiveMultipartUpload(
    service: CustomAudioService,
    fileName: String?,
): ReceivedUpload = coroutineScope {
    val fromQuery = queryMetadata(request.queryParameters)
    val contentTypeHeader = request.headers[HttpHeaders.ContentType].orEmpty()
    var file: File? = null
    var metadata: CustomMetadata? = null
    var cover: ByteArray? = null
    var rejected: UploadRejected? = null
    try {
        val events = parseMultipart(
            receiveChannel(),
            contentTypeHeader,
            request.contentLength(),
            CustomAudioUploadRoutes.MAX_UPLOAD_BYTES,
        )
        for (event in events) {
            if (event !is MultipartEvent.MultipartPart) {
                event.release()
                continue
            }
            try {
                val disposition = event.headers.await()[HttpHeaders.ContentDisposition]
                    ?.let { ContentDisposition.parse(it.toString()) }
                val partName = disposition?.parameter(ContentDisposition.Parameters.Name)
                if (rejected != null) {
                    event.body.discard()
                    continue
                }
                try {
                    when (partName) {
                        CustomAudioUploadRoutes.PART_FILE -> {
                            if (file != null) throw UploadRejected(HttpStatusCode.BadRequest, "Only one file part is allowed")
                            val name = fileName
                                ?: disposition?.parameter(ContentDisposition.Parameters.FileName)?.trim()?.takeIf { it.isNotEmpty() }
                                ?: throw UploadRejected(HttpStatusCode.BadRequest, "The file part has no file name")
                            file = service.receiveUpload(event.body, name, CustomAudioUploadRoutes.MAX_UPLOAD_BYTES)
                        }

                        CustomAudioUploadRoutes.PART_METADATA -> {
                            val text = event.body.readLimited(CustomAudioUploadRoutes.MAX_METADATA_BYTES, "metadata")
                                .decodeToString()
                            if (text.isNotBlank()) metadata = parseMetadataPart(text)
                        }

                        CustomAudioUploadRoutes.PART_COVER -> {
                            val bytes = event.body.readLimited(CustomAudioUploadRoutes.MAX_COVER_BYTES, "cover")
                            if (bytes.isNotEmpty()) cover = bytes
                        }

                        else -> event.body.discard()
                    }
                } catch (e: UploadRejected) {
                    if (e.status == HttpStatusCode.PayloadTooLarge) throw e
                    rejected = e
                    event.body.discard()
                }
            } finally {
                event.release()
            }
        }
        rejected?.let { throw it }
    } catch (e: Throwable) {
        file?.delete()
        throw e
    }
    val received = file ?: throw UploadRejected(HttpStatusCode.BadRequest, "Missing file part")
    val base = metadata ?: fromQuery
    val merged = cover?.let { (base ?: CustomMetadata()).copy(coverData = it) } ?: base
    ReceivedUpload(received, merged)
}

fun Route.customAudioUploadRoutes(customAudioService: CustomAudioService, catalogue: ApiPermissionCatalogue) {
    post(CustomAudioUploadRoutes.PATH_UPLOAD, {
        tags("customAudio")
        summary = "Upload a custom audio file without encoding it as JSON."
        description = "Send either the raw file as the body (application/octet-stream or audio/*) with fileName and " +
            "the metadata as query parameters, or multipart/form-data with a file part, an optional metadata part " +
            "holding CustomMetadata as JSON and an optional cover part with the cover image. The file is streamed " +
            "to disk. A lossless file in the configured format is stored as is, any other file is converted. Given " +
            "metadata overwrites the matching tags, everything else keeps the tags of the file. Needs the EDIT " +
            "capability; an API key needs the grant of ICustomAudioService.uploadCustomAudio."
        request {
            queryParameter<String>(CustomAudioUploadRoutes.PARAMETER_FILE_NAME) {
                description = "The original name of the file. Required for a raw body; for multipart the file " +
                    "name of the file part is used when it is missing."
            }
            CustomAudioUploadRoutes.TEXT_PARAMETERS.forEach { (name, text) ->
                queryParameter<String>(name) { description = "$text Raw body only." }
            }
            CustomAudioUploadRoutes.LIST_PARAMETERS.forEach { (name, text) ->
                queryParameter<List<String>>(name) { description = "$text Raw body only." }
            }
            CustomAudioUploadRoutes.INT_PARAMETERS.forEach { (name, text) ->
                queryParameter<Int>(name) { description = "$text Raw body only." }
            }
            queryParameter<Boolean>(CustomAudioUploadRoutes.PARAMETER_EXPLICIT) {
                description = "Whether the track is explicit. Raw body only."
            }
            body<ByteArray> {
                description = "The raw bytes of the audio file, or multipart/form-data with the parts file, " +
                    "metadata (CustomMetadata as JSON) and cover."
                mediaTypes(ContentType.Application.OctetStream, ContentType("audio", "*"), ContentType.MultiPart.FormData)
            }
        }
        response {
            HttpStatusCode.OK to {
                description = "The id of the stored file as a JSON string."
                body<String> { mediaTypes(ContentType.Application.Json) }
            }
            HttpStatusCode.BadRequest to { description = "The file name, the file part or a parameter is missing or invalid." }
            HttpStatusCode.Unauthorized to { description = "No user is signed in." }
            HttpStatusCode.Forbidden to { description = "The user lacks EDIT or the API key lacks the grant." }
            HttpStatusCode.PayloadTooLarge to {
                description = "The file is larger than 4 GiB, the cover larger than 32 MiB or the metadata larger than 1 MiB."
            }
            HttpStatusCode.UnsupportedMediaType to {
                description = "The body is JSON, a URL encoded form or multipart other than form-data."
            }
            HttpStatusCode.UnprocessableEntity to { description = "The file could not be stored, converted or indexed." }
        }
    }) {
        val user = call.getUser() ?: return@post call.respond(HttpStatusCode.Unauthorized)
        if (!user.hasCapability(UserCapability.EDIT)) {
            return@post call.respond(HttpStatusCode.Forbidden, "User does not have required capability: EDIT")
        }
        if (!call.uploadGranted(catalogue)) {
            return@post call.respond(HttpStatusCode.Forbidden, "The API key has no grant for this route")
        }
        val contentType = call.request.contentType()
        val multipart = contentType.match(ContentType.MultiPart.FormData)
        val refused = refusedContentTypes.any { contentType.match(it) } ||
            (!multipart && contentType.match(ContentType.MultiPart.Any))
        if (refused) {
            return@post call.respond(
                HttpStatusCode.UnsupportedMediaType,
                "Send the raw file with Content-Type: application/octet-stream or use multipart/form-data",
            )
        }
        val declared = call.request.contentLength()
        if (declared != null && declared > CustomAudioUploadRoutes.MAX_UPLOAD_BYTES + CustomAudioUploadRoutes.MAX_COVER_BYTES) {
            return@post call.respond(HttpStatusCode.PayloadTooLarge)
        }
        val fileName = call.request.queryParameters.text(CustomAudioUploadRoutes.PARAMETER_FILE_NAME)

        val upload = try {
            if (multipart) {
                call.receiveMultipartUpload(customAudioService, fileName)
            } else {
                call.receiveRawUpload(customAudioService, fileName)
            }
        } catch (e: UploadRejected) {
            return@post call.respond(e.status, e.message ?: e.status.description)
        } catch (e: CustomAudioTooLargeException) {
            return@post call.respond(HttpStatusCode.PayloadTooLarge, e.message ?: "Payload too large")
        } catch (e: IOException) {
            if (!multipart) throw e
            return@post call.respond(HttpStatusCode.BadRequest, "Malformed multipart body: ${e.message}")
        }

        val uuid: UUID? = try {
            customAudioService.importCustomAudio(upload.file, upload.metadata)
        } finally {
            upload.file.delete()
        }
        if (uuid == null) return@post call.respond(HttpStatusCode.UnprocessableEntity, "The file could not be processed")
        call.respondText("\"$uuid\"", ContentType.Application.Json)
    }
}
