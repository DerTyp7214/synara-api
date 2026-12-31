package dev.dertyp.core

import dev.dertyp.config.ServerConfig
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.plugins.origin
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module

class ClientAddressTest {

    @AfterEach
    fun tearDown() {
        stopKoin()
    }

    private fun ApplicationTestBuilder.addressRoutes() {
        startKoin { modules(module { single { ServerConfig(MapApplicationConfig()) } }) }
        routing {
            get("/address") { call.respondText(call.clientAddress()) }
            get("/origin") { call.respondText(call.request.origin.remoteAddress) }
        }
    }

    @Test
    fun `without forwarding headers the peer address is used`() = testApplication {
        addressRoutes()
        val peer = client.get("/origin").bodyAsText()

        assertEquals(peer, client.get("/address").bodyAsText())
    }

    @Test
    fun `the forwarded address is trusted only together with the secret`() = testApplication {
        addressRoutes()
        val peer = client.get("/origin").bodyAsText()
        assertNotEquals(FORWARDED, peer)

        val trusted = client.get("/address") {
            header(ForwardedClientAddress.ADDRESS_HEADER, FORWARDED)
            header(ForwardedClientAddress.SECRET_HEADER, ForwardedClientAddress.secret)
        }
        assertEquals(FORWARDED, trusted.bodyAsText())

        val withoutSecret = client.get("/address") { header(ForwardedClientAddress.ADDRESS_HEADER, FORWARDED) }
        assertEquals(peer, withoutSecret.bodyAsText())

        val wrongSecret = client.get("/address") {
            header(ForwardedClientAddress.ADDRESS_HEADER, FORWARDED)
            header(ForwardedClientAddress.SECRET_HEADER, ForwardedClientAddress.secret.dropLast(1) + if (ForwardedClientAddress.secret.last() == '0') "1" else "0")
        }
        assertEquals(peer, wrongSecret.bodyAsText())

        val emptySecret = client.get("/address") {
            header(ForwardedClientAddress.ADDRESS_HEADER, FORWARDED)
            header(ForwardedClientAddress.SECRET_HEADER, "")
        }
        assertEquals(peer, emptySecret.bodyAsText())

        val twoSecrets = client.get("/address") {
            header(ForwardedClientAddress.ADDRESS_HEADER, FORWARDED)
            header(ForwardedClientAddress.SECRET_HEADER, "guess")
            header(ForwardedClientAddress.SECRET_HEADER, ForwardedClientAddress.secret)
        }
        assertEquals(peer, twoSecrets.bodyAsText())

        val twoAddresses = client.get("/address") {
            header(ForwardedClientAddress.ADDRESS_HEADER, FORWARDED)
            header(ForwardedClientAddress.ADDRESS_HEADER, "203.0.113.10")
            header(ForwardedClientAddress.SECRET_HEADER, ForwardedClientAddress.secret)
        }
        assertEquals(peer, twoAddresses.bodyAsText())

        val otherForwarding = client.get("/address") { header("X-Forwarded-For", FORWARDED) }
        assertEquals(peer, otherForwarding.bodyAsText())
    }

    @Test
    fun `the secret is 32 random bytes and compared exactly`() {
        assertEquals(64, ForwardedClientAddress.secret.length)
        assertTrue(ForwardedClientAddress.isTrusted(ForwardedClientAddress.secret))
        assertFalse(ForwardedClientAddress.isTrusted(null))
        assertFalse(ForwardedClientAddress.isTrusted(ForwardedClientAddress.secret.dropLast(1)))
        assertFalse(ForwardedClientAddress.isTrusted(ForwardedClientAddress.secret + "0"))
    }

    private companion object {
        const val FORWARDED = "203.0.113.9"
    }
}
