package dev.dertyp

import dev.dertyp.data.CustomMetadata
import dev.dertyp.proxy.FrameLimits
import dev.dertyp.serializers.AppCbor
import dev.dertyp.services.ICustomAudioService
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import kotlinx.coroutines.withTimeout
import kotlinx.rpc.krpc.ktor.client.installKrpc
import kotlinx.rpc.krpc.ktor.client.rpc
import kotlinx.rpc.krpc.ktor.server.rpc
import kotlinx.rpc.krpc.serialization.cbor.cbor
import kotlinx.rpc.withService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertFails
import kotlin.time.Duration.Companion.seconds

class WebSocketFrameLimitTest {

    class SizeOfUpload : ICustomAudioService {
        override suspend fun uploadCustomAudio(fileData: ByteArray, fileName: String, metadata: CustomMetadata?): UUID =
            UUID(0, fileData.size.toLong())
    }

    private fun ApplicationTestBuilder.uploadRoutes() {
        application {
            configureWebSockets()
        }
        routing {
            rpc("/rpc") {
                rpcConfig { serialization { cbor(AppCbor) } }
                registerService(ICustomAudioService::class) { SizeOfUpload() }
            }
            rpc("/rpc/services") {
                rpcConfig { serialization { cbor(AppCbor) } }
                registerService(ICustomAudioService::class) { SizeOfUpload() }
                maxFrameSize = FrameLimits.AUTHENTICATED_MAX_FRAME_SIZE
            }
        }
    }

    @Test
    fun `an oversized frame before authentication closes the connection`() = testApplication {
        uploadRoutes()
        val client = createClient {
            install(WebSockets)
        }

        client.webSocket("/rpc") {
            send(Frame.Binary(true, ByteArray(OVERSIZED)))
            val reason = withTimeout(20.seconds) { closeReason.await() }
            assertEquals(CloseReason.Codes.TOO_BIG.code, reason?.code)
        }
    }

    @Test
    fun `small uploads pass and an oversized one fails before authentication`() = testApplication {
        uploadRoutes()
        val client = createClient {
            installKrpc {
                serialization { cbor(AppCbor) }
            }
        }

        val service = client.rpc("/rpc").withService<ICustomAudioService>()
        assertEquals(UUID(0, 1024), service.uploadCustomAudio(ByteArray(1024), "small.flac"))
        assertFails {
            withTimeout(30.seconds) { service.uploadCustomAudio(ByteArray(OVERSIZED), "big.flac") }
        }
    }

    @Test
    fun `an authenticated session accepts uploads larger than the unauthenticated limit`() = testApplication {
        uploadRoutes()
        val client = createClient {
            installKrpc {
                serialization { cbor(AppCbor) }
            }
        }

        val service = client.rpc("/rpc/services").withService<ICustomAudioService>()
        val size = 3 * OVERSIZED
        assertEquals(UUID(0, size.toLong()), service.uploadCustomAudio(ByteArray(size), "big.flac"))
    }

    private companion object {
        const val OVERSIZED = (FrameLimits.UNAUTHENTICATED_MAX_FRAME_SIZE + 1024 * 1024).toInt()
    }
}
