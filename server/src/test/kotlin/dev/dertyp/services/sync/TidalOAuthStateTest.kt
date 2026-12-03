package dev.dertyp.services.sync

import dev.dertyp.core.getUsername
import dev.dertyp.data.User
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.server.application.ApplicationCall
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.security.MessageDigest
import java.util.UUID
import kotlin.io.encoding.Base64

class TidalOAuthStateTest {
    private val user = User(UUID.randomUUID(), "alice")

    @BeforeEach
    fun setUp() {
        mockkStatic("dev.dertyp.core.CallKt")
        every { any<ApplicationCall>().getUsername() } returns user.username
        SyncService.authFlowCache.invalidateAll()
    }

    @AfterEach
    fun tearDown() {
        unmockkStatic("dev.dertyp.core.CallKt")
        SyncService.authFlowCache.invalidateAll()
    }

    private fun authUrls(count: Int): List<Url> {
        val urls = mutableListOf<Url>()
        testApplication {
            environment { config = MapApplicationConfig("tidal.clientId" to "client", "tidal.clientSecret" to "secret") }
            routing {
                get("/auth") {
                    urls += Url(TidalSyncService(application.environment, user).buildAuthUrl(call))
                    call.respondText("ok")
                }
            }
            repeat(count) { client.get("/auth") }
        }
        return urls
    }

    @Test
    fun `state is random and maps to the user and verifier in the auth flow cache`() {
        val (first, second) = authUrls(2)
        val firstState = first.parameters["state"]!!
        val secondState = second.parameters["state"]!!

        assertNotEquals(user.username, firstState)
        assertNotEquals(firstState, secondState)
        assertTrue(firstState.length >= 43)
        assertTrue(Regex("^[A-Za-z0-9_-]+$").matches(firstState))

        val flow = SyncService.authFlowCache.getIfPresent(firstState)!!
        assertEquals(user.username, flow.username)
        assertEquals(128, flow.codeVerifier.length)
        val digest = MessageDigest.getInstance("SHA-256").digest(flow.codeVerifier.toByteArray(Charsets.US_ASCII))
        val challenge = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(digest)
        assertEquals(challenge, first.parameters["code_challenge"])
        assertNull(SyncService.authFlowCache.getIfPresent(user.username))
    }

    @Test
    fun `callback with the username or an unknown state as state is rejected`() = testApplication {
        routing {
            syncCallbackRoute()
        }
        listOf(user.username, "unknown").forEach { state ->
            val response = client.get("/sync/tidal/callback") {
                parameter("code", "c")
                parameter("state", state)
            }
            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals("Invalid state", response.bodyAsText())
        }
    }
}
