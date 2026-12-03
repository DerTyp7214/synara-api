package dev.dertyp.proxy

import io.ktor.client.call.body
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.testing.testApplication
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.ktor.websocket.send
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class ProxyApplicationTest {

    @Test
    fun `server should connect with valid key`() = testApplication {
        keyedProxy()
        val client = createClient {
            install(WebSockets)
        }

        client.webSocket("/proxy/server", {
            header("X-Proxy-Key", TEST_PROXY_KEY)
        }) {
            val frame = incoming.receive() as Frame.Binary
            val msg = ProxyMessage.fromFrame(frame) as ProxyMessage.AssignedId
            assertTrue(msg.id.isNotEmpty())
        }
    }

    @Test
    fun `server should be rejected with invalid key`() = testApplication {
        keyedProxy()
        val client = createClient {
            install(WebSockets)
        }

        for (key in listOf("wrong", TEST_PROXY_KEY.dropLast(1), "${TEST_PROXY_KEY}x")) {
            client.webSocket("/proxy/server?id=s1", {
                header("X-Proxy-Key", key)
            }) {
                val reason = closeReason.await()
                assertEquals(CloseReason.Codes.CANNOT_ACCEPT.code, reason?.code, key)
                assertNull(incoming.receiveCatching().getOrNull(), key)
            }
            client.webSocket("/proxy/server?id=s1&key=$key") {
                assertEquals(CloseReason.Codes.CANNOT_ACCEPT.code, closeReason.await()?.code, key)
            }
        }
        assertEquals("[]", client.get("/instances").bodyAsText())
    }

    @Test
    fun `server without a key is rejected`() = testApplication {
        keyedProxy()
        val client = createClient {
            install(WebSockets)
        }

        client.webSocket("/proxy/server?id=s1") {
            assertEquals(CloseReason.Codes.CANNOT_ACCEPT.code, closeReason.await()?.code)
        }
        assertEquals("[]", client.get("/instances").bodyAsText())
    }

    @Test
    fun `a proxy without a configured key rejects every tunnel`() = testApplication {
        application {
            module()
        }
        val client = createClient {
            install(WebSockets)
        }

        for (query in listOf("id=s1", "id=s1&key=", "id=s1&key=anything")) {
            client.webSocket("/proxy/server?$query") {
                assertEquals(CloseReason.Codes.CANNOT_ACCEPT.code, closeReason.await()?.code, query)
            }
        }
        client.webSocket("/proxy/server?id=s1", {
            header("X-Proxy-Key", "")
        }) {
            assertEquals(CloseReason.Codes.CANNOT_ACCEPT.code, closeReason.await()?.code)
        }
        assertEquals("[]", client.get("/instances").bodyAsText())
    }

    @Test
    fun `an oversized client frame closes the client connection`() = testApplication {
        keyedProxy()
        val client = createClient {
            install(WebSockets)
        }

        client.webSocket("/proxy/server?key=$TEST_PROXY_KEY&id=s1") {
            incoming.receive()

            client.webSocket("/s1/rpc/test") {
                send(Frame.Binary(true, ByteArray(OVERSIZED)))
                assertEquals(CloseReason.Codes.TOO_BIG.code, closeReason.await()?.code)
            }

            val opened = ProxyMessage.fromFrame(incoming.receive()) as ProxyMessage.NewClient
            val closed = ProxyMessage.fromFrame(incoming.receive())
            assertEquals(ProxyMessage.ClientDisconnected(opened.clientId), closed)
        }
    }

    @Test
    fun `a frame limit from the server lets its client send larger frames`() = testApplication {
        keyedProxy()
        val client = createClient {
            install(WebSockets)
        }

        client.webSocket("/proxy/server?key=$TEST_PROXY_KEY&id=s1") {
            incoming.receive()
            val upload = ByteArray(OVERSIZED) { it.toByte() }

            val clientExchange = launch {
                client.webSocket("/s1/rpc/services") {
                    assertEquals("go", (incoming.receive() as Frame.Text).readText())
                    send(Frame.Binary(true, upload))
                    assertEquals("done", (incoming.receive() as Frame.Text).readText())
                }
            }

            val opened = ProxyMessage.fromFrame(incoming.receive()) as ProxyMessage.NewClient
            send(ProxyMessage.ClientFrameLimit(opened.clientId, FrameLimits.AUTHENTICATED_MAX_FRAME_SIZE).toFrame())
            send(ProxyMessage.ClientFrame(opened.clientId, "go".toByteArray(), false).toFrame())

            val received = ProxyMessage.fromFrame(incoming.receive()) as ProxyMessage.ClientFrame
            assertEquals(ProxyMessage.ClientFrame(opened.clientId, upload, true), received)
            send(ProxyMessage.ClientFrame(opened.clientId, "done".toByteArray(), false).toFrame())
            clientExchange.join()
        }
    }

    @Test
    fun `the tunnel carries server frames larger than the client limit`() = testApplication {
        keyedProxy()
        val client = createClient {
            install(WebSockets)
        }

        client.webSocket("/proxy/server?key=$TEST_PROXY_KEY&id=s1") {
            incoming.receive()
            val chunk = ByteArray(OVERSIZED) { (it * 7).toByte() }

            val clientExchange = launch {
                client.webSocket("/s1/rpc/services") {
                    assertContentEquals(chunk, (incoming.receive() as Frame.Binary).data)
                }
            }

            val opened = ProxyMessage.fromFrame(incoming.receive()) as ProxyMessage.NewClient
            send(ProxyMessage.ClientFrame(opened.clientId, chunk, true).toFrame())
            clientExchange.join()
        }
    }

    @Test
    fun `a new client carries the address the proxy sees and never one the client sends`() = testApplication {
        keyedProxy()
        val client = createClient {
            install(WebSockets)
        }

        client.webSocket("/proxy/server?key=$TEST_PROXY_KEY&id=s1") {
            incoming.receive()

            client.webSocket("/s1/rpc/test", {
                header(ProxyMessage.CLIENT_ADDRESS_HEADER, "203.0.113.9")
                header("X-Forwarded-For", "203.0.113.9")
            }) {
            }

            val opened = ProxyMessage.fromFrame(incoming.receive()) as ProxyMessage.NewClient
            assertNotNull(opened.clientAddress)
            assertNotEquals("203.0.113.9", opened.clientAddress)
            assertTrue(opened.headers.keys.none { it.equals(ProxyMessage.CLIENT_ADDRESS_HEADER, ignoreCase = true) })
        }
    }

    @Test
    fun `client request for unknown server should fail`() = testApplication {
        keyedProxy()
        val client = createClient {
            install(WebSockets)
        }

        client.webSocket("/unknown-id/rpc/test") {
            val reason = closeReason.await()
            assertEquals(CloseReason.Codes.TRY_AGAIN_LATER.code, reason?.code)
        }
    }

    @Test
    fun `client request for non-rpc path should fail`() = testApplication {
        keyedProxy()
        val client = createClient {
            install(WebSockets)
        }

        client.webSocket("/some-id/not-rpc/test") {
            val reason = closeReason.await()
            assertEquals(CloseReason.Codes.CANNOT_ACCEPT.code, reason?.code)
        }
    }

    @Test
    fun `full proxy flow should work`() = testApplication {
        keyedProxy()
        val client = createClient {
            install(WebSockets)
        }

        client.webSocket("/proxy/server?key=$TEST_PROXY_KEY&id=test-server") {
            val assigned = ProxyMessage.fromFrame(incoming.receive()) as ProxyMessage.AssignedId
            assertEquals("test-server", assigned.id)

            val clientExchange = launch {
                client.webSocket("/test-server/rpc/hello") {
                    send("Hello from client")
                    val response = incoming.receive() as Frame.Text
                    assertEquals("Hello from server", response.readText())
                }
            }

            val newClientMsg = ProxyMessage.fromFrame(incoming.receive()) as ProxyMessage.NewClient
            assertEquals("/rpc/hello", newClientMsg.uri)
            val clientId = newClientMsg.clientId

            val clientFrame = ProxyMessage.fromFrame(incoming.receive()) as ProxyMessage.ClientFrame
            assertEquals(clientId, clientFrame.clientId)
            assertEquals("Hello from client", String(clientFrame.data))

            send(ProxyMessage.ClientFrame(clientId, "Hello from server".toByteArray(), false).toFrame())
            clientExchange.join()
        }
    }

    @Test
    fun `server should be rejected if ID is already in use`() = testApplication {
        keyedProxy()
        val client = createClient {
            install(WebSockets)
        }

        client.webSocket("/proxy/server?key=$TEST_PROXY_KEY&id=duplicate") {
            client.webSocket("/proxy/server?key=$TEST_PROXY_KEY&id=duplicate") {
                val reason = closeReason.await()
                assertEquals(CloseReason.Codes.CANNOT_ACCEPT.code, reason?.code)
                assertEquals("Requested ID already in use", reason?.message)
            }
        }
    }

    @Test
    fun `instances endpoint should list connected servers`() = testApplication {
        keyedProxy()
        val client = createClient {
            install(WebSockets)
            install(ContentNegotiation) {
                json()
            }
        }

        client.webSocket("/proxy/server?key=$TEST_PROXY_KEY&id=s1&name=Server1") {
            incoming.receive()
            val instances = client.get("/instances").body<List<InstanceInfo>>()
            assertEquals(1, instances.size)
            assertEquals("s1", instances[0].id)
            assertEquals("Server1", instances[0].name)
        }
    }

    @Test
    fun `server disconnect should close client connections`() = testApplication {
        keyedProxy()
        val client = createClient {
            install(WebSockets)
        }

        val clientDisconnected = CompletableDeferred<Unit>()

        client.webSocket("/proxy/server?key=$TEST_PROXY_KEY&id=s1") {
            incoming.receive()

            launch {
                try {
                    client.webSocket("/s1/rpc/test") {
                        incoming.receive()
                    }
                } catch (_: Exception) {
                    clientDisconnected.complete(Unit)
                }
            }

            delay(100.milliseconds)
        }

        clientDisconnected.await()
    }

    @Test
    fun `client disconnect should notify server`() = testApplication {
        keyedProxy()
        val client = createClient {
            install(WebSockets)
        }

        client.webSocket("/proxy/server?key=$TEST_PROXY_KEY&id=s1") {
            incoming.receive()

            client.webSocket("/s1/rpc/test") {
            }

            val msg1 = ProxyMessage.fromFrame(incoming.receive())
            assertTrue(msg1 is ProxyMessage.NewClient)
            val msg2 = ProxyMessage.fromFrame(incoming.receive())
            assertTrue(msg2 is ProxyMessage.ClientDisconnected)
            assertEquals(msg1.clientId, msg2.clientId)
        }
    }

    @Test
    fun `proxy should respond to ping with pong`() = testApplication {
        keyedProxy()
        val client = createClient {
            install(WebSockets)
        }

        client.webSocket("/proxy/server?key=$TEST_PROXY_KEY") {
            incoming.receive()

            send(ProxyMessage.Ping.toFrame())
            val response = ProxyMessage.fromFrame(incoming.receive())
            assertTrue(response is ProxyMessage.Pong)
        }
    }

    private companion object {
        const val OVERSIZED = 5 * 1024 * 1024
    }
}
