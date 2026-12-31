package dev.dertyp.plugins

import dev.dertyp.services.JwtService
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.request.host
import io.ktor.server.request.path
import io.ktor.server.response.respond

class CookieOriginCheckConfig {
    var trustedHosts: Set<String> = emptySet()
    var pathsWithoutCookieAuth: Set<String> = emptySet()
}

private val SAFE_METHODS = setOf(HttpMethod.Get, HttpMethod.Head, HttpMethod.Options)

val CookieOriginCheck = createApplicationPlugin(
    name = "CookieOriginCheck",
    createConfiguration = ::CookieOriginCheckConfig
) {
    val trustedHosts = pluginConfig.trustedHosts.map { it.lowercase() }.toSet()
    val pathsWithoutCookieAuth = pluginConfig.pathsWithoutCookieAuth

    onCall { call ->
        if (call.request.path() !in pathsWithoutCookieAuth && call.isCrossSiteCookieWrite(trustedHosts)) {
            call.respond(HttpStatusCode.Forbidden, "Cross-origin request with the auth cookie refused")
        }
    }
}

private fun ApplicationCall.isCrossSiteCookieWrite(trustedHosts: Set<String>): Boolean {
    if (request.local.method in SAFE_METHODS) return false
    if (request.cookies[JwtService.AUTH_COOKIE] == null) return false
    if (request.headers.contains(HttpHeaders.Authorization)) return false

    val source = request.headers[HttpHeaders.Origin] ?: request.headers[HttpHeaders.Referrer] ?: return false
    val sourceHost = hostOf(source) ?: return true
    return sourceHost != request.host().lowercase() && sourceHost !in trustedHosts
}

private fun hostOf(value: String): String? = value.takeIf { it.contains("://") }
    ?.let { runCatching { Url(it) }.getOrNull() }
    ?.takeIf { it.protocol.name == "http" || it.protocol.name == "https" }
    ?.host
    ?.lowercase()
    ?.takeIf { it.isNotEmpty() }
