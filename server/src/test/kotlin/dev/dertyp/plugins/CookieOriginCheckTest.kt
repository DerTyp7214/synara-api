package dev.dertyp.plugins

import dev.dertyp.services.JwtService
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.cookie
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class CookieOriginCheckTest {

    private fun originCheck(block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        environment { config = MapApplicationConfig() }
        application {
            install(CookieOriginCheck) {
                trustedHosts = setOf("Proxy.Example")
                pathsWithoutCookieAuth = setOf("/confirm")
            }
            routing {
                post("/write") { call.respond(HttpStatusCode.OK) }
                post("/confirm") { call.respond(HttpStatusCode.OK) }
                post("/confirm/more") { call.respond(HttpStatusCode.OK) }
                get("/read") { call.respond(HttpStatusCode.OK) }
            }
        }
        block()
    }

    private fun HttpRequestBuilder.withCookie() = cookie(JwtService.AUTH_COOKIE, "jwt")

    @Test
    fun `a cookie write from a foreign origin is refused`() = originCheck {
        val response = client.post("/write") {
            withCookie()
            header(HttpHeaders.Origin, "https://evil.example")
        }
        assertEquals(HttpStatusCode.Forbidden, response.status)
    }

    @Test
    fun `a cookie write from the own origin passes`() = originCheck {
        val response = client.post("/write") {
            withCookie()
            header(HttpHeaders.Origin, "http://localhost")
        }
        assertEquals(HttpStatusCode.OK, response.status)
    }

    @Test
    fun `the referer is checked when there is no origin`() = originCheck {
        val foreign = client.post("/write") {
            withCookie()
            header(HttpHeaders.Referrer, "https://evil.example/page")
        }
        assertEquals(HttpStatusCode.Forbidden, foreign.status)

        val own = client.post("/write") {
            withCookie()
            header(HttpHeaders.Referrer, "http://localhost/app")
        }
        assertEquals(HttpStatusCode.OK, own.status)
    }

    @Test
    fun `a cookie write without origin and referer passes`() = originCheck {
        val response = client.post("/write") { withCookie() }
        assertEquals(HttpStatusCode.OK, response.status)
    }

    @Test
    fun `an opaque null origin is refused`() = originCheck {
        val response = client.post("/write") {
            withCookie()
            header(HttpHeaders.Origin, "null")
        }
        assertEquals(HttpStatusCode.Forbidden, response.status)
    }

    @Test
    fun `a path that ignores the cookie takes every origin and no other path does`() = originCheck {
        suspend fun writeTo(path: String, origin: String) = client.post(path) {
            withCookie()
            header(HttpHeaders.Origin, origin)
        }.status
        assertEquals(HttpStatusCode.OK, writeTo("/confirm", "null"))
        assertEquals(HttpStatusCode.OK, writeTo("/confirm", "https://evil.example"))
        assertEquals(HttpStatusCode.Forbidden, writeTo("/confirm/more", "null"))
        assertEquals(HttpStatusCode.Forbidden, writeTo("/write?path=/confirm", "null"))
    }

    @Test
    fun `requests with an authorization header or without the cookie are not checked`() = originCheck {
        val bearer = client.post("/write") {
            withCookie()
            header(HttpHeaders.Authorization, "Bearer jwt")
            header(HttpHeaders.Origin, "https://evil.example")
        }
        assertEquals(HttpStatusCode.OK, bearer.status)

        val noCookie = client.post("/write") {
            header(HttpHeaders.Origin, "https://evil.example")
        }
        assertEquals(HttpStatusCode.OK, noCookie.status)
    }

    @Test
    fun `safe methods are not checked`() = originCheck {
        val response = client.get("/read") {
            withCookie()
            header(HttpHeaders.Origin, "https://evil.example")
        }
        assertEquals(HttpStatusCode.OK, response.status)
    }

    @Test
    fun `a trusted host passes`() = originCheck {
        val response = client.post("/write") {
            withCookie()
            header(HttpHeaders.Origin, "https://proxy.example:8443")
        }
        assertEquals(HttpStatusCode.OK, response.status)
    }
}
