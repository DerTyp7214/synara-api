package dev.dertyp.config

import io.ktor.server.config.MapApplicationConfig
import kotlin.test.Test
import kotlin.test.assertEquals

class LinkResolverConfigTest {
    private fun parse(vararg entries: Pair<String, String>) =
        ServerConfig(MapApplicationConfig(*entries)).providers.linkResolver

    @Test
    fun `an unset or blank address uses the default link resolver`() {
        assertEquals(LinkResolverConfig.DEFAULT_URL, parse().url)
        assertEquals(LinkResolverConfig.DEFAULT_URL, parse("linkresolver.url" to "").url)
        assertEquals(LinkResolverConfig.DEFAULT_URL, parse("linkresolver.url" to "  ").url)
        assertEquals("linkresolver.synara.audio", parse().host)
    }

    @Test
    fun `the configured address is used without its trailing slash`() {
        val config = parse("linkresolver.url" to " https://resolver.example.com/base/ ", "linkresolver.apiKey" to "key")
        assertEquals(LinkResolverConfig(apiKey = "key", url = "https://resolver.example.com/base"), config)
        assertEquals("resolver.example.com", config.host)
    }

    @Test
    fun `an address without a scheme is read as http`() {
        val config = parse("linkresolver.url" to "resolver.local:8080")
        assertEquals("http://resolver.local:8080", config.url)
        assertEquals("resolver.local", config.host)
    }
}
