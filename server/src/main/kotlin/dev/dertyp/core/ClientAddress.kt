package dev.dertyp.core

import dev.dertyp.config.ServerConfig
import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.origin
import org.koin.ktor.ext.get
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.HexFormat

object ForwardedClientAddress {
    const val ADDRESS_HEADER = "X-Synara-Forwarded-For"
    const val SECRET_HEADER = "X-Synara-Forwarded-Secret"

    val secret: String = HexFormat.of().formatHex(ByteArray(32).also { SecureRandom().nextBytes(it) })

    private val secretBytes = secret.toByteArray(Charsets.US_ASCII)

    fun isTrusted(presented: String?): Boolean =
        presented != null && MessageDigest.isEqual(presented.toByteArray(Charsets.US_ASCII), secretBytes)

    fun isForwardingHeader(name: String): Boolean =
        name.equals(ADDRESS_HEADER, ignoreCase = true) || name.equals(SECRET_HEADER, ignoreCase = true)
}

fun ApplicationCall.clientAddress(): String {
    val peer = request.origin.remoteAddress
    if (isProxied) return peer
    val headers = request.headers
    if (ForwardedClientAddress.isTrusted(headers.getAll(ForwardedClientAddress.SECRET_HEADER)?.singleOrNull())) {
        val reported = headers.getAll(ForwardedClientAddress.ADDRESS_HEADER)?.singleOrNull()?.trim()
        return if (reported.isNullOrEmpty() || ',' in reported) peer else reported
    }
    val forwardedFor = headers.getAll(HttpHeaders.XForwardedFor) ?: return peer
    return get<ServerConfig>().trustedProxies.clientAddress(peer, forwardedFor)
}
