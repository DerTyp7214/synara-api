package dev.dertyp.services.oidc

import dev.dertyp.config.OidcConfig
import dev.dertyp.config.ServerConfig
import io.ktor.server.config.MapApplicationConfig
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class OidcRedirectTargetsTest {
    private val targets = targets()

    private fun targets(
        publicUrl: String = "https://proxy.example.com/instance-1",
        webUrls: List<String> = listOf("https://music.example.com", "http://localhost:8080"),
        vararg settings: Pair<String, String>,
    ) = OidcRedirectTargets(
        OidcConfig(
            issuer = "https://auth.example.com",
            clientId = "synara",
            clientSecret = null,
            publicUrl = publicUrl,
            webUrls = webUrls,
        ),
        ServerConfig(MapApplicationConfig(*settings)).proxy,
    )

    @Test
    fun `the web admin of every configured address is accepted`() {
        listOf(
            "https://proxy.example.com/instance-1/admin",
            "https://music.example.com/admin",
            "http://localhost:8080/admin",
        ).forEach { assertEquals(RedirectTarget.WebAdmin(it), targets.accept(it)) }
        assertEquals("https://music.example.com/admin", targets.accept("HTTPS://Music.Example.com:443/admin")?.url)
    }

    @Test
    fun `the address on the Synara proxy has no web admin`() {
        val onProxy = targets(
            webUrls = listOf("https://music.example.com", "https://PROXY.example.com:443/instance-1", "https://proxy.example.com/other"),
            settings = arrayOf("proxy.hostname" to "proxy.internal", "proxy.controlPort" to "8081", "proxy.id" to "instance-1"),
        )
        assertNull(onProxy.accept("https://proxy.example.com/instance-1/admin"))
        listOf("https://music.example.com/admin", "https://proxy.example.com/other/admin").forEach {
            assertEquals(RedirectTarget.WebAdmin(it), onProxy.accept(it))
        }
        assertEquals("synara://auth/oidc", onProxy.accept("synara://auth/oidc")?.url)
    }

    @Test
    fun `a public address that is not the one on the Synara proxy keeps its web admin`() {
        val address = "https://proxy.example.com/instance-1"
        listOf(
            arrayOf("proxy.hostname" to "proxy.internal", "proxy.controlPort" to "8081", "proxy.id" to "another"),
            arrayOf("proxy.controlPort" to "8081", "proxy.id" to "instance-1"),
            arrayOf("proxy.hostname" to "proxy.internal", "proxy.controlPort" to "8081"),
        ).forEach { settings ->
            assertEquals(RedirectTarget.WebAdmin("$address/admin"), targets(address, settings = settings).accept("$address/admin"))
        }
    }

    @Test
    fun `the app address and loopback addresses with any port are accepted`() {
        mapOf(
            "synara://auth/oidc" to "synara:",
            "http://127.0.0.1:49152/callback" to "http://127.0.0.1:49152",
            "http://127.0.0.1:1/" to "http://127.0.0.1:1",
            "http://[::1]:65535/a/b" to "http:",
        ).forEach { (url, formActionSource) -> assertEquals(RedirectTarget.App(url, formActionSource), targets.accept(url)) }
    }

    @Test
    fun `a redirect address has at most 512 characters`() {
        val address = "http://127.0.0.1:49152/"
        val longest = address + "a".repeat(512 - address.length)
        assertEquals(longest, targets.accept(longest)?.url)
        assertNull(targets.accept(longest + "a"))
    }

    @Test
    fun `everything else is refused`() {
        listOf(
            "",
            "/admin",
            "//music.example.com/admin",
            "https://evil.example/admin",
            "https://music.example.com",
            "https://music.example.com/",
            "https://music.example.com/admin/",
            "https://music.example.com/admin/tasks",
            "https://music.example.com/x/../admin",
            "https://music.example.com/%61dmin",
            "https://music.example.com:8443/admin",
            "http://music.example.com/admin",
            "https://proxy.example.com/admin",
            "https://proxy.example.com/instance-2/admin",
            "https://music.example.com.evil.example/admin",
            "https://music.example.com@evil.example/admin",
            "https://user@music.example.com/admin",
            "https://user:pass@music.example.com/admin",
            "https://music.example.com/admin#fragment",
            "https://music.example.com/admin#",
            "https://music.example.com/admin?next=https://evil.example",
            "https://music.example.com/admin?",
            "https://evil.example\\@music.example.com/admin",
            "https://evil.example#@music.example.com/admin",
            "https://music.example.com/admin\r\nX: y",
            "synara://auth/oidc/other",
            "synara://auth/oidc?x=1",
            "synara://auth/oidc#x",
            "synara://evil/oidc",
            "synara:auth/oidc",
            "javascript:alert(1)",
            "http://localhost:49152/callback",
            "http://localhost.evil.example:80/callback",
            "http://127.0.0.1/callback",
            "http://127.0.0.1:0/callback",
            "http://127.0.0.1:65536/callback",
            "http://127.0.0.1:49152",
            "http://127.0.0.1:49152/callback?x=1",
            "http://127.0.0.1:49152/callback#x",
            "http://127.0.0.1:49152@evil.example/callback",
            "http://user@127.0.0.1:49152/callback",
            "http://127.0.0.1.evil.example:49152/callback",
            "http://127.0.0.2:49152/callback",
            "http://127.1:49152/callback",
            "http://2130706433:49152/callback",
            "http://0.0.0.0:49152/callback",
            "http://[::]:49152/callback",
            "http://[::ffff:127.0.0.1]:49152/callback",
            "https://127.0.0.1:49152/callback",
        ).forEach { assertNull(targets.accept(it), it) }
    }
}
