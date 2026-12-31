package dev.dertyp.core

import java.security.MessageDigest
import java.security.SecureRandom
import kotlin.io.encoding.Base64

object Pkce {
    private const val TOKEN_BYTES = 32
    private val random = SecureRandom()
    private val base64 = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)

    fun randomToken(): String = base64.encode(ByteArray(TOKEN_BYTES).also(random::nextBytes))

    fun challenge(codeVerifier: String): String =
        base64.encode(MessageDigest.getInstance("SHA-256").digest(codeVerifier.toByteArray(Charsets.US_ASCII)))
}
