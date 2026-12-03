package dev.dertyp.core

import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.origin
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
    val headers = request.headers
    val forwarded = headers.getAll(ForwardedClientAddress.ADDRESS_HEADER)?.singleOrNull()?.trim()
    val secrets = headers.getAll(ForwardedClientAddress.SECRET_HEADER)
    if (!forwarded.isNullOrEmpty() && ',' !in forwarded && secrets?.size == 1 && ForwardedClientAddress.isTrusted(secrets.single())) {
        return forwarded
    }
    return request.origin.remoteAddress
}
