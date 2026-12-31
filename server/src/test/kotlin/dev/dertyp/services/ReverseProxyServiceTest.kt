package dev.dertyp.services

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.UnsynchronizedAppenderBase
import com.auth0.jwt.interfaces.Claim
import com.auth0.jwt.interfaces.Payload
import dev.dertyp.Indexer
import dev.dertyp.config.ServerConfig
import dev.dertyp.core.HttpClientFactory
import dev.dertyp.data.OidcLoginRequest
import dev.dertyp.data.OidcLoginStart
import dev.dertyp.data.User
import dev.dertyp.platformDateFromEpochMilliseconds
import dev.dertyp.proxy.FrameLimits
import dev.dertyp.proxy.ProxyMessage
import dev.dertyp.serializers.AppCbor
import dev.dertyp.services.import.ImportService
import dev.dertyp.services.import.ImporterProxy
import dev.dertyp.services.metadata.MusicBrainzService
import dev.dertyp.services.oidc.OidcLoginService
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.http.HttpHeaders
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.auth.jwt.JWTPrincipal
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.rpc.krpc.ktor.client.installKrpc
import kotlinx.rpc.krpc.ktor.client.rpc
import kotlinx.rpc.krpc.serialization.cbor.cbor
import kotlinx.rpc.withService
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.koin.test.KoinTest
import org.slf4j.LoggerFactory
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class ReverseProxyServiceTest : KoinTest {

    class WhenTheFirstAttemptStarts(private val action: () -> Unit) : UnsynchronizedAppenderBase<ILoggingEvent>() {
        val attempts = AtomicInteger(0)

        override fun append(event: ILoggingEvent) {
            if (event.formattedMessage.startsWith("Attempting to connect") && attempts.getAndIncrement() == 0) action()
        }
    }

    class ErrorMessages : UnsynchronizedAppenderBase<ILoggingEvent>() {
        val messages = CopyOnWriteArrayList<String>()

        override fun append(event: ILoggingEvent) {
            if (event.level == Level.ERROR) messages.add(event.formattedMessage)
        }
    }

    private fun tearDown() {
        stopKoin()
    }

    private fun setupKoin(application: Application) {
        startKoin {
            modules(module {
                single { application }
                single { mockk<JwtService>(relaxed = true) }
                single { mockk<UserService>(relaxed = true) }
                single { mockk<ServerStatsService>(relaxed = true) }
                single { mockk<AuthService>(relaxed = true) }
                single { mockk<SessionService>(relaxed = true) }
                single { mockk<Indexer>(relaxed = true) }
                single { mockk<SongService>(relaxed = true) }
                single { mockk<AlbumService>(relaxed = true) }
                single { mockk<ImageService>(relaxed = true) }
                single { mockk<LyricsSearch>(relaxed = true) }
                single { mockk<ArtistService>(relaxed = true) }
                single { mockk<FavSyncService>(relaxed = true) }
                single { mockk<PlaylistService>(relaxed = true) }
                single { mockk<ImportService>(relaxed = true) }
                single { mockk<UserPlaylistService>(relaxed = true) }
                single { mockk<ImporterProxy>(relaxed = true) }
                single { mockk<PlaybackService>(relaxed = true) }
                single { mockk<CustomAudioService>(relaxed = true) }
                single { mockk<DbManagementService>(relaxed = true) }
                single { mockk<BackupService>(relaxed = true) }
                single { mockk<UserPlaylistBackupService>(relaxed = true) }
                single { mockk<MirrorService>(relaxed = true) }
                single { mockk<RemoteMirrorService>(relaxed = true) }
                single { mockk<ScheduledTaskLogService>(relaxed = true) }
                single { mockk<ReleaseService>(relaxed = true) }
                single { mockk<MusicBrainzService>(relaxed = true) }
                single { HttpClientFactory() }
                single { ReverseProxyHttpGateway() }
            })
        }
    }

    @Test
    fun `should connect and receive assigned ID`() = runBlocking {
        val assignedId = "test-id-123"
        val connectionReceived = CompletableDeferred<Unit>()

        val server = embeddedServer(Netty, port = 0) {
            install(WebSockets)
            routing {
                webSocket("/proxy/server") {
                    send(ProxyMessage.AssignedId(assignedId).toFrame())
                    connectionReceived.complete(Unit)
                    delay(2.seconds)
                }
            }
        }.start(wait = false)

        val port = server.engine.resolvedConnectors().first().port

        val config = MapApplicationConfig(
            "proxy.hostname" to "127.0.0.1",
            "proxy.controlPort" to port.toString(),
            "proxy.ssl" to "false",
            "proxy.id" to "synara-server",
            "proxy.name" to "Synara",
            "proxy.key" to "secret-key"
        )

        val mockApp = mockk<Application>(relaxed = true)
        setupKoin(mockApp)

        try {
            val service = ReverseProxyService(ServerConfig(config))
            val job = launch {
                service.startService()
            }

            withTimeout(10.seconds) {
                connectionReceived.await()
                while (service.proxyId == null) delay(10.milliseconds)
            }

            assertEquals(assignedId, service.proxyId)
            job.cancelAndJoin()
        } finally {
            server.stop(500, 500)
            tearDown()
        }
    }

    @Test
    fun `should reconnect after server-side close`() = runBlocking {
        val connectionCount = Channel<Int>(Channel.UNLIMITED)

        val server = embeddedServer(Netty, port = 0) {
            install(WebSockets)
            routing {
                webSocket("/proxy/server") {
                    val count = connectionCount.receive()
                    if (count == 1) {
                        send(ProxyMessage.AssignedId("id-1").toFrame())
                        delay(100.milliseconds)
                        close(CloseReason(CloseReason.Codes.SERVICE_RESTART, "Reconnecting"))
                    } else {
                        send(ProxyMessage.AssignedId("id-2").toFrame())
                        delay(2.seconds)
                    }
                }
            }
        }.start(wait = false)

        val port = server.engine.resolvedConnectors().first().port

        val config = MapApplicationConfig(
            "proxy.hostname" to "127.0.0.1",
            "proxy.controlPort" to port.toString(),
            "proxy.ssl" to "false"
        )

        val mockApp = mockk<Application>(relaxed = true)
        setupKoin(mockApp)

        try {
            val service = ReverseProxyService(ServerConfig(config))
            val job = launch {
                service.startService()
            }

            connectionCount.send(1)

            withTimeout(10.seconds) {
                while (service.proxyId != "id-1") delay(10.milliseconds)
            }

            connectionCount.send(2)

            withTimeout(10.seconds) {
                while (service.proxyId != "id-2") delay(10.milliseconds)
            }

            assertEquals("id-2", service.proxyId)
            job.cancelAndJoin()
        } finally {
            server.stop(500, 500)
            tearDown()
        }
    }

    @Test
    fun `should retry after exception`() = runBlocking {
        val firstAttempt = CompletableDeferred<Unit>()
        val secondAttempt = CompletableDeferred<Unit>()
        var attempt = 0

        val server = embeddedServer(Netty, port = 0) {
            install(WebSockets)
            routing {
                webSocket("/proxy/server") {
                    attempt++
                    if (attempt == 1) {
                        firstAttempt.complete(Unit)
                        close(CloseReason(CloseReason.Codes.PROTOCOL_ERROR, "CRASH"))
                    } else {
                        send(ProxyMessage.AssignedId("ok").toFrame())
                        secondAttempt.complete(Unit)
                        delay(2.seconds)
                    }
                }
            }
        }.start(wait = false)

        val port = server.engine.resolvedConnectors().first().port

        val config = MapApplicationConfig(
            "proxy.hostname" to "127.0.0.1",
            "proxy.controlPort" to port.toString()
        )

        val mockApp = mockk<Application>(relaxed = true)
        setupKoin(mockApp)

        try {
            val service = ReverseProxyService(ServerConfig(config))
            val job = launch {
                service.startService()
            }

            withTimeout(10.seconds) {
                firstAttempt.await()
            }

            withTimeout(15.seconds) {
                while (service.proxyId == null) delay(10.milliseconds)
            }

            assertEquals("ok", service.proxyId)
            job.cancelAndJoin()
        } finally {
            server.stop(500, 500)
            tearDown()
        }
    }

    @Test
    fun `a registration rejected before an ID was assigned is retried after the delay`() = runBlocking {
        val attempts = AtomicInteger(0)
        val accepting = AtomicBoolean(false)

        val server = embeddedServer(Netty, port = 0) {
            install(WebSockets)
            routing {
                webSocket("/proxy/server") {
                    attempts.incrementAndGet()
                    if (accepting.get()) {
                        send(ProxyMessage.AssignedId("accepted").toFrame())
                        delay(2.seconds)
                    } else {
                        close(CloseReason(CloseReason.Codes.CANNOT_ACCEPT, "Requested ID already in use"))
                    }
                }
            }
        }.start(wait = false)

        val port = server.engine.resolvedConnectors().first().port

        val config = MapApplicationConfig(
            "proxy.hostname" to "127.0.0.1",
            "proxy.controlPort" to port.toString(),
            "proxy.id" to "synara-server"
        )

        val mockApp = mockk<Application>(relaxed = true)
        setupKoin(mockApp)

        val serviceLogger = LoggerFactory.getLogger(ReverseProxyService::class.simpleName) as Logger
        val errors = ErrorMessages()
        errors.context = serviceLogger.loggerContext
        errors.start()
        serviceLogger.addAppender(errors)
        val service = ReverseProxyService(ServerConfig(config))
        val job = launch {
            service.startService()
        }

        try {
            withTimeout(10.seconds) {
                while (attempts.get() == 0) delay(10.milliseconds)
            }
            delay(2.seconds)

            assertEquals(1, attempts.get())
            assertNull(service.proxyId)
            assertEquals(1, errors.messages.size)
            assertTrue(errors.messages.single().contains("CANNOT_ACCEPT Requested ID already in use"))

            accepting.set(true)

            withTimeout(10.seconds) {
                while (service.proxyId == null) delay(10.milliseconds)
            }

            assertEquals("accepted", service.proxyId)
            assertEquals(2, attempts.get())
        } finally {
            serviceLogger.detachAppender(errors)
            job.cancelAndJoin()
            server.stop(500, 500)
            tearDown()
        }
    }

    @Test
    fun `should handle NewClient and ClientFrame`() = runBlocking {
        val clientId = UUID.randomUUID()
        val connectionReceived = CompletableDeferred<Unit>()

        val server = embeddedServer(Netty, port = 0) {
            install(WebSockets)
            routing {
                webSocket("/proxy/server") {
                    send(ProxyMessage.AssignedId("server-1").toFrame())
                    send(
                        ProxyMessage.NewClient(clientId, "/rpc", mapOf("Authorization" to "Bearer valid-token"))
                            .toFrame()
                    )
                    send(ProxyMessage.ClientFrame(clientId, "test-data".toByteArray(), false).toFrame())
                    connectionReceived.complete(Unit)
                    delay(2.seconds)
                }
            }
        }.start(wait = false)

        val port = server.engine.resolvedConnectors().first().port

        val config = MapApplicationConfig(
            "proxy.hostname" to "127.0.0.1",
            "proxy.controlPort" to port.toString()
        )

        val mockApp = mockk<Application>(relaxed = true)
        setupKoin(mockApp)

        try {
            val service = ReverseProxyService(ServerConfig(config))
            val job = launch {
                service.startService()
            }

            withTimeout(10.seconds) {
                connectionReceived.await()
                while (service.proxyId == null) delay(10.milliseconds)
            }

            assertEquals("server-1", service.proxyId)
            delay(1.seconds)
            job.cancelAndJoin()
        } finally {
            server.stop(500, 500)
            tearDown()
        }
    }

    @Test
    fun `only an authenticated services client raises its frame limit and closing clients keeps the tunnel`(): Unit = runBlocking {
        val anonymous = UUID.randomUUID()
        val publicClient = UUID.randomUUID()
        val authenticated = UUID.randomUUID()
        val seen = Channel<ProxyMessage>(Channel.UNLIMITED)
        val toServer = Channel<ProxyMessage>(Channel.UNLIMITED)
        val connections = AtomicInteger(0)

        val server = embeddedServer(Netty, port = 0) {
            install(WebSockets)
            routing {
                webSocket("/proxy/server") {
                    connections.incrementAndGet()
                    launch { for (message in toServer) send(message.toFrame()) }
                    send(ProxyMessage.AssignedId("server-1").toFrame())
                    send(ProxyMessage.NewClient(anonymous, "/rpc/services", emptyMap(), "203.0.113.5").toFrame())
                    send(ProxyMessage.NewClient(publicClient, "/rpc", mapOf("Authorization" to "Bearer valid-token")).toFrame())
                    send(
                        ProxyMessage.NewClient(
                            authenticated,
                            "/rpc/services",
                            mapOf("Authorization" to "Bearer valid-token"),
                            "203.0.113.6"
                        ).toFrame()
                    )
                    for (frame in incoming) {
                        ProxyMessage.fromFrame(frame)?.let { seen.send(it) }
                    }
                }
            }
        }.start(wait = false)

        val port = server.engine.resolvedConnectors().first().port
        val config = MapApplicationConfig(
            "proxy.hostname" to "127.0.0.1",
            "proxy.controlPort" to port.toString()
        )
        setupKoin(mockk<Application>(relaxed = true))
        val claim = mockk<Claim> { every { asString() } returns "alice" }
        val payload = mockk<Payload>(relaxed = true) { every { getClaim(JwtService.CLAIM_USERNAME) } returns claim }
        coEvery { getKoin().get<JwtService>().validateToken("valid-token") } returns JWTPrincipal(payload)
        coEvery { getKoin().get<UserService>().findUserByUsername("alice") } returns mockk<User>(relaxed = true)

        try {
            val service = ReverseProxyService(ServerConfig(config))
            val job = launch { service.startService() }

            val limit = withTimeout(10.seconds) {
                var message = seen.receive()
                while (message !is ProxyMessage.ClientFrameLimit) message = seen.receive()
                message
            }
            assertEquals(ProxyMessage.ClientFrameLimit(authenticated, FrameLimits.AUTHENTICATED_MAX_FRAME_SIZE), limit)

            toServer.send(ProxyMessage.ClientDisconnected(authenticated))
            toServer.send(ProxyMessage.ClientDisconnected(publicClient))
            delay(1.seconds)
            val later = generateSequence { seen.tryReceive().getOrNull() }.toList()
            assertTrue(later.none { it is ProxyMessage.ClientFrameLimit }, later.toString())
            assertEquals(1, connections.get())
            assertTrue(service.isConnected)
            job.cancelAndJoin()
        } finally {
            server.stop(500, 500)
            tearDown()
        }
    }

    @Test
    fun `an rpc client behind the tunnel cannot claim an address, also when loopback is trusted`(): Unit = runBlocking {
        val reported = Channel<String?>(Channel.UNLIMITED)
        val fromClient = Channel<ProxyMessage>(Channel.UNLIMITED)
        val toClients = ConcurrentHashMap<UUID, Channel<Frame>>()
        val server = embeddedServer(Netty, port = 0) {
            install(WebSockets)
            routing {
                webSocket("/proxy/server") {
                    launch { for (message in fromClient) send(message.toFrame()) }
                    send(ProxyMessage.AssignedId("server-1").toFrame())
                    for (frame in incoming) {
                        val message = ProxyMessage.fromFrame(frame) as? ProxyMessage.ClientFrame ?: continue
                        toClients.getValue(message.clientId).send(Frame.Binary(true, message.data))
                    }
                }
                webSocket("/rpc/auth") {
                    val id = UUID.randomUUID()
                    val outgoing = Channel<Frame>(Channel.UNLIMITED).also { toClients[id] = it }
                    launch { for (frame in outgoing) send(frame) }
                    val headers = mapOf(HttpHeaders.XForwardedFor to "203.0.113.9")
                    fromClient.send(ProxyMessage.NewClient(id, "/rpc/auth", headers, reported.receive()))
                    for (frame in incoming) fromClient.send(ProxyMessage.ClientFrame(id, frame.data, true))
                }
            }
        }.start(wait = false)

        val port = server.engine.resolvedConnectors().first().port
        val config = ServerConfig(
            MapApplicationConfig(
                "proxy.hostname" to "127.0.0.1",
                "proxy.controlPort" to port.toString(),
                "server.trustedProxies" to "127.0.0.0/8, ::1",
            )
        )
        val application = mockk<Application>(relaxed = true) { every { coroutineContext } returns Dispatchers.Default }
        setupKoin(application)
        val logins = mockk<OidcLoginService>()
        getKoin().loadModules(
            listOf(
                module {
                    single { config }
                    single { RpcMetricsCollector(MetricsConfig(enabled = false)) }
                    single { logins }
                }
            )
        )
        val seen = mutableListOf<String>()
        val start = OidcLoginStart("https://auth.example.com", platformDateFromEpochMilliseconds(0))
        coEvery { logins.startLogin(any(), capture(seen)) } returns start

        val client = HttpClient(CIO) { installKrpc { serialization { cbor(AppCbor) } } }
        val job = launch(Dispatchers.Default) { ReverseProxyService(config).startService() }
        try {
            withTimeout(30.seconds) {
                listOf(null, "198.51.100.4").forEach { address ->
                    reported.send(address)
                    client.rpc("ws://127.0.0.1:$port/rpc/auth").withService<IAuthService>()
                        .startOidcLogin(OidcLoginRequest("synara://auth/oidc", "challenge", "state"))
                }
            }
            assertEquals(listOf("127.0.0.1", "198.51.100.4"), seen)
        } finally {
            job.cancelAndJoin()
            client.close()
            server.stop(500, 500)
            tearDown()
        }
    }

    @Test
    fun `should ping the proxy and record the last interaction`() = runBlocking {
        val pingsReceived = Channel<Unit>(Channel.UNLIMITED)
        val connectionCount = AtomicInteger(0)

        val server = embeddedServer(Netty, port = 0) {
            install(WebSockets)
            routing {
                webSocket("/proxy/server") {
                    val count = connectionCount.incrementAndGet()
                    send(ProxyMessage.AssignedId("server-$count").toFrame())

                    for (frame in incoming) {
                        val msg = ProxyMessage.fromFrame(frame)
                        if (msg is ProxyMessage.Ping) {
                            pingsReceived.send(Unit)
                        }
                    }
                }
            }
        }.start(wait = false)

        val port = server.engine.resolvedConnectors().first().port

        val config = MapApplicationConfig(
            "proxy.hostname" to "127.0.0.1",
            "proxy.controlPort" to port.toString()
        )

        val mockApp = mockk<Application>(relaxed = true)
        setupKoin(mockApp)

        try {
            val service = ReverseProxyService(ServerConfig(config))
            val job = launch {
                service.startService()
            }

            withTimeout(15.seconds) {
                pingsReceived.receive()
            }

            assertNotNull(service.lastInteraction)

            job.cancelAndJoin()
        } finally {
            server.stop(500, 500)
            tearDown()
        }
    }

    @Test
    fun `a restart requested the moment a connection attempt starts ends that attempt`() = runBlocking {
        val server = embeddedServer(Netty, port = 0) {
            install(WebSockets)
            routing {
                webSocket("/proxy/server") {
                    send(ProxyMessage.AssignedId("held").toFrame())
                    awaitCancellation()
                }
            }
        }.start(wait = false)

        val port = server.engine.resolvedConnectors().first().port

        val config = MapApplicationConfig(
            "proxy.hostname" to "127.0.0.1",
            "proxy.controlPort" to port.toString()
        )

        val mockApp = mockk<Application>(relaxed = true)
        setupKoin(mockApp)

        val serviceLogger = LoggerFactory.getLogger(ReverseProxyService::class.simpleName) as Logger
        val service = ReverseProxyService(ServerConfig(config))
        val appender = WhenTheFirstAttemptStarts { service.restartService() }
        appender.context = serviceLogger.loggerContext
        appender.start()
        serviceLogger.addAppender(appender)
        val inPlace = Executor { it.run() }.asCoroutineDispatcher()
        val job = launch(inPlace) {
            service.startService()
        }

        try {
            withTimeout(5.seconds) {
                while (appender.attempts.get() < 2) delay(10.milliseconds)
            }
        } finally {
            serviceLogger.detachAppender(appender)
            job.cancelAndJoin()
            server.stop(500, 500)
            tearDown()
        }
    }
}
