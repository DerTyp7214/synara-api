package dev.dertyp.routing

import dev.dertyp.data.CustomMetadata
import dev.dertyp.data.User
import dev.dertyp.data.UserCapability
import dev.dertyp.serializers.AppJson
import dev.dertyp.services.ApiKeyPrincipal
import dev.dertyp.services.ApiPermissionCatalogue
import dev.dertyp.services.CustomAudioService
import dev.dertyp.services.CustomAudioTooLargeException
import dev.dertyp.services.ReverseProxyRouteAllowlist
import io.github.smiley4.ktoropenapi.OpenApi
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import java.util.UUID

class CustomAudioUploadRoutesTest {
    @TempDir
    lateinit var tempDir: Path

    private val service = mockk<CustomAudioService>()
    private val catalogue = ApiPermissionCatalogue()
    private val editor = User(id = UUID.randomUUID(), username = "editor", capabilities = listOf(UserCapability.EDIT))
    private val listener = User(id = UUID.randomUUID(), username = "listener")
    private val uploadScope = ApiPermissionCatalogue.methodScope("customAudio", "uploadCustomAudio")
    private val keys = mapOf(
        "editor" to ApiKeyPrincipal(editor, UUID.randomUUID(), setOf(uploadScope)),
        "service" to ApiKeyPrincipal(editor, UUID.randomUUID(), setOf(ApiPermissionCatalogue.serviceScope("customAudio"))),
        "ungranted" to ApiKeyPrincipal(editor, UUID.randomUUID(), setOf(ApiPermissionCatalogue.serviceScope("song"))),
        "listener" to ApiKeyPrincipal(listener, UUID.randomUUID(), setOf(uploadScope)),
    )

    private class Received(val name: String, val bytes: ByteArray, val reads: Int, val file: File)

    private val received = mutableListOf<Received>()
    private val imported = slot<File>()
    private val importedMetadata = mutableListOf<CustomMetadata?>()

    private fun uploadApplication(block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        environment { config = MapApplicationConfig() }
        application {
            install(OpenApi)
            install(Authentication) {
                provider(TEST_PROVIDER) {
                    authenticate { context ->
                        keys[context.call.request.headers[KEY_HEADER]]?.let { context.principal(it) }
                    }
                }
            }
            routing {
                authenticate(TEST_PROVIDER) {
                    customAudioUploadRoutes(service, catalogue)
                }
            }
        }
        block()
    }

    private fun streamingService(uuid: UUID?) {
        coEvery { service.receiveUpload(any(), any(), any()) } coAnswers {
            val channel = firstArg<ByteReadChannel>()
            val file = File(tempDir.toFile(), "received-${received.size}")
            val buffer = ByteArray(64 * 1024)
            var reads = 0
            file.outputStream().use { out ->
                while (true) {
                    val read = channel.readAvailable(buffer, 0, buffer.size)
                    if (read == -1) break
                    out.write(buffer, 0, read)
                    reads++
                }
            }
            received += Received(secondArg(), file.readBytes(), reads, file)
            file
        }
        coEvery { service.importCustomAudio(capture(imported), captureNullable(importedMetadata)) } returns uuid
    }

    @Test
    fun `a raw body is streamed and filed with the metadata of the query`() = uploadApplication {
        val uuid = UUID.randomUUID()
        streamingService(uuid)
        val body = ByteArray(48 * 1024 * 1024) { (it % 253).toByte() }

        val response = client.post(
            "${CustomAudioUploadRoutes.PATH_UPLOAD}?fileName=Song%2C%20Live.flac&title=Song&artist=A%2C%20B&artist=C" +
                "&albumArtist=A&year=2024&releaseDate=2024-03-01&trackNumber=3&trackTotal=12&discNumber=1&discTotal=2" +
                "&isrc=USRC17607839&barcode=0602445790364&musicBrainzRecordingId=rec&musicBrainzReleaseId=rel" +
                "&musicBrainzReleaseGroupId=group&sourceUrl=https%3A%2F%2Fexample.org%2Ft%2F1&explicit=true",
        ) {
            header(KEY_HEADER, "editor")
            contentType(ContentType.Application.OctetStream)
            setBody(body)
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("\"$uuid\"", response.bodyAsText())
        assertEquals("Song, Live.flac", received.single().name)
        assertArrayEquals(body, received.single().bytes)
        assertTrue(received.single().reads > 1, "the body arrived in ${received.single().reads} read(s)")
        assertEquals(received.single().file, imported.captured)
        assertFalse(imported.captured.exists())
        assertEquals(
            CustomMetadata(
                title = "Song",
                artists = listOf("A, B", "C"),
                year = "2024",
                albumArtists = listOf("A"),
                trackNumber = 3,
                trackTotal = 12,
                discNumber = 1,
                discTotal = 2,
                releaseDate = "2024-03-01",
                isrc = "USRC17607839",
                barcode = "0602445790364",
                musicBrainzRecordingId = "rec",
                musicBrainzReleaseId = "rel",
                musicBrainzReleaseGroupId = "group",
                sourceUrl = "https://example.org/t/1",
                explicit = true,
            ),
            importedMetadata.single(),
        )
        coVerify(exactly = 1) { service.receiveUpload(any(), any(), CustomAudioUploadRoutes.MAX_UPLOAD_BYTES) }
    }

    @Test
    fun `a raw body without metadata parameters passes no metadata and the service grant is enough`() = uploadApplication {
        streamingService(UUID.randomUUID())

        val response = client.post("${CustomAudioUploadRoutes.PATH_UPLOAD}?fileName=a.flac") {
            header(KEY_HEADER, "service")
            contentType(ContentType("audio", "flac"))
            setBody(ByteArray(1024))
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertNull(importedMetadata.single())
    }

    @Test
    fun `a multipart upload streams the file part and takes metadata and cover from their parts`() = uploadApplication {
        val uuid = UUID.randomUUID()
        streamingService(uuid)
        val audio = ByteArray(8 * 1024 * 1024 + 3) { (it % 199).toByte() }
        val cover = ByteArray(5000) { (it % 7).toByte() }
        val metadata = CustomMetadata(
            title = "Track",
            albumArtists = listOf("Band"),
            album = "Record",
            trackNumber = 4,
            musicBrainzReleaseId = "rel",
            barcode = "123",
        )

        val response = client.post(CustomAudioUploadRoutes.PATH_UPLOAD) {
            header(KEY_HEADER, "editor")
            setBody(
                MultiPartFormDataContent(
                    formData {
                        append(CustomAudioUploadRoutes.PART_METADATA, AppJson.encodeToString(CustomMetadata.serializer(), metadata))
                        append(
                            CustomAudioUploadRoutes.PART_FILE,
                            audio,
                            Headers.build {
                                append(HttpHeaders.ContentType, "audio/flac")
                                append(HttpHeaders.ContentDisposition, "filename=\"04 Track.flac\"")
                            },
                        )
                        append(
                            CustomAudioUploadRoutes.PART_COVER,
                            cover,
                            Headers.build {
                                append(HttpHeaders.ContentType, "image/jpeg")
                                append(HttpHeaders.ContentDisposition, "filename=\"cover.jpg\"")
                            },
                        )
                    },
                ),
            )
        }

        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        assertEquals("\"$uuid\"", response.bodyAsText())
        assertEquals("04 Track.flac", received.single().name)
        assertArrayEquals(audio, received.single().bytes)
        assertEquals(metadata.copy(coverData = cover), importedMetadata.single())
        assertFalse(imported.captured.exists())
    }

    @Test
    fun `a multipart upload without a file part or with broken metadata is refused`() = uploadApplication {
        streamingService(UUID.randomUUID())

        val noFile = client.post(CustomAudioUploadRoutes.PATH_UPLOAD) {
            header(KEY_HEADER, "editor")
            setBody(MultiPartFormDataContent(formData { append(CustomAudioUploadRoutes.PART_METADATA, "{}") }))
        }
        val brokenMetadata = client.post(CustomAudioUploadRoutes.PATH_UPLOAD) {
            header(KEY_HEADER, "editor")
            setBody(
                MultiPartFormDataContent(
                    formData {
                        append(CustomAudioUploadRoutes.PART_METADATA, "{\"trackNumber\": \"x\"}")
                        append(
                            CustomAudioUploadRoutes.PART_FILE,
                            ByteArray(10),
                            Headers.build { append(HttpHeaders.ContentDisposition, "filename=\"a.flac\"") },
                        )
                    },
                ),
            )
        }

        assertEquals(HttpStatusCode.BadRequest, noFile.status)
        assertEquals(HttpStatusCode.BadRequest, brokenMetadata.status)
        coVerify(exactly = 0) { service.importCustomAudio(any(), any()) }
    }

    @Test
    fun `requests the route refuses never reach the service`() = uploadApplication {
        streamingService(UUID.randomUUID())
        suspend fun upload(key: String?, query: String, type: ContentType = ContentType.Application.OctetStream) =
            client.post("${CustomAudioUploadRoutes.PATH_UPLOAD}$query") {
                if (key != null) header(KEY_HEADER, key)
                contentType(type)
                setBody(ByteArray(16))
            }.status

        assertEquals(HttpStatusCode.Unauthorized, upload(null, "?fileName=a.flac"))
        assertEquals(HttpStatusCode.Forbidden, upload("listener", "?fileName=a.flac"))
        assertEquals(HttpStatusCode.Forbidden, upload("ungranted", "?fileName=a.flac"))
        assertEquals(HttpStatusCode.BadRequest, upload("editor", ""))
        assertEquals(HttpStatusCode.BadRequest, upload("editor", "?fileName=%20"))
        assertEquals(HttpStatusCode.BadRequest, upload("editor", "?fileName=a.flac&trackNumber=three"))
        assertEquals(HttpStatusCode.BadRequest, upload("editor", "?fileName=a.flac&explicit=maybe"))
        assertEquals(HttpStatusCode.UnsupportedMediaType, upload("editor", "?fileName=a.flac", ContentType.Application.Json))
        assertEquals(
            HttpStatusCode.UnsupportedMediaType,
            upload("editor", "?fileName=a.flac", ContentType.Application.FormUrlEncoded),
        )
        coVerify(exactly = 0) { service.receiveUpload(any(), any(), any()) }
        coVerify(exactly = 0) { service.importCustomAudio(any(), any()) }
    }

    @Test
    fun `an upload above the limit answers 413 and a failed import 422`() = uploadApplication {
        streamingService(null)
        coEvery { service.receiveUpload(any(), "big.flac", any()) } throws
            CustomAudioTooLargeException(CustomAudioUploadRoutes.MAX_UPLOAD_BYTES)

        val tooLarge = client.post("${CustomAudioUploadRoutes.PATH_UPLOAD}?fileName=big.flac") {
            header(KEY_HEADER, "editor")
            setBody(ByteArray(16))
        }
        val broken = client.post("${CustomAudioUploadRoutes.PATH_UPLOAD}?fileName=broken.flac") {
            header(KEY_HEADER, "editor")
            setBody(ByteArray(16))
        }

        assertEquals(HttpStatusCode.PayloadTooLarge, tooLarge.status)
        assertEquals(HttpStatusCode.UnprocessableEntity, broken.status)
    }

    @Test
    fun `the route is forwarded by the reverse proxy`() {
        assertTrue(ReverseProxyRouteAllowlist.isAllowed(HttpMethod.Post, CustomAudioUploadRoutes.PATH_UPLOAD))
        assertFalse(ReverseProxyRouteAllowlist.isAllowed(HttpMethod.Get, CustomAudioUploadRoutes.PATH_UPLOAD))
    }

    private companion object {
        const val TEST_PROVIDER = "test-api-key"
        const val KEY_HEADER = "X-Test-Key"
    }
}
