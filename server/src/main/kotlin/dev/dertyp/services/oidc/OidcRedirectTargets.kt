package dev.dertyp.services.oidc

import dev.dertyp.config.OidcConfig
import dev.dertyp.config.ProxyConfig
import java.net.URI
import java.net.URISyntaxException

sealed interface RedirectTarget {
    val url: String

    data class WebAdmin(override val url: String) : RedirectTarget
    data class App(override val url: String, val formActionSource: String) : RedirectTarget
}

class OidcRedirectTargets(config: OidcConfig, proxy: ProxyConfig) {
    private data class Address(val scheme: String, val host: String, val port: Int, val path: String)

    private val publicUri = URI(config.publicUrl)
    private val proxyAddress: Address? = addressOf(publicUri).takeIf {
        proxy.configured && proxy.id != null && publicUri.path.substringAfterLast('/') == proxy.id
    }
    private val webAdmins: Map<Address, RedirectTarget> = (listOf(config.publicUrl) + config.webUrls)
        .filter { addressOf(URI(it)) != proxyAddress }
        .map { "$it$ADMIN_PATH" }
        .associate { addressOf(URI(it)) to RedirectTarget.WebAdmin(it) }
    private val appAddress = addressOf(URI(APP_TARGET))

    fun accept(redirectUri: String): RedirectTarget? {
        if (redirectUri.length > MAX_LENGTH) return null
        val uri = try {
            URI(redirectUri)
        } catch (_: URISyntaxException) {
            return null
        }
        if (uri.scheme == null || uri.host == null) return null
        if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) return null
        val address = addressOf(uri)
        webAdmins[address]?.let { return it }
        if (address == appAddress) return RedirectTarget.App(APP_TARGET, "$APP_SCHEME:")
        val loopback = address.scheme == "http" && address.host in LOOPBACK_HOSTS &&
            uri.port in 1..MAX_PORT && address.path.startsWith('/')
        if (!loopback) return null
        val origin = "http://${address.host}:${uri.port}"
        val formActionSource = if (address.host == IPV6_LOOPBACK) "http:" else origin
        return RedirectTarget.App("$origin${address.path}", formActionSource)
    }

    private fun addressOf(uri: URI): Address {
        val scheme = uri.scheme.lowercase()
        val port = uri.port.takeIf { it != -1 } ?: when (scheme) {
            "https" -> 443
            "http" -> 80
            else -> -1
        }
        return Address(scheme, uri.host.lowercase(), port, uri.rawPath.orEmpty())
    }

    companion object {
        const val ADMIN_PATH = "/admin"
        const val MAX_LENGTH = 512
        private const val APP_SCHEME = "synara"
        const val APP_TARGET = "$APP_SCHEME://auth/oidc"
        private const val MAX_PORT = 65535
        private const val IPV6_LOOPBACK = "[::1]"
        private val LOOPBACK_HOSTS = setOf("127.0.0.1", IPV6_LOOPBACK)
    }
}
