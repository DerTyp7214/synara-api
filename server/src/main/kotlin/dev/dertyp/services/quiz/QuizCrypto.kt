package dev.dertyp.services.quiz

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

object QuizCrypto {
    const val KEY_BYTES = 32
    const val ID_BYTES = 16
    const val NONCE_BYTES = 12
    const val TAG_BITS = 128
    const val CIPHER_OVERHEAD_BYTES = NONCE_BYTES + TAG_BITS / 8
    const val SESSION_BYTES = 16
    const val ACCESS_TOKEN_BYTES = 32
    const val ACCESS_INFO = "synara-quiz-access"

    private const val HMAC_ALGORITHM = "HmacSHA256"
    private const val HASH_LENGTH = 32
    private const val CIPHER = "AES/GCM/NoPadding"

    private val random = SecureRandom()
    private val urlEncoder = Base64.getUrlEncoder().withoutPadding()
    private val hexId = Regex("^[0-9a-f]{32}$")

    fun randomBytes(size: Int): ByteArray = ByteArray(size).also(random::nextBytes)

    fun base64Url(bytes: ByteArray): String = urlEncoder.encodeToString(bytes)

    fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        require(length in 1..255 * HASH_LENGTH) { "HKDF output length $length is out of range" }
        val prk = hmac(if (salt.isEmpty()) ByteArray(HASH_LENGTH) else salt).doFinal(ikm)
        val output = ByteArray(length)
        var previous = ByteArray(0)
        var offset = 0
        var counter = 1
        while (offset < length) {
            val mac = hmac(prk)
            mac.update(previous)
            mac.update(info)
            mac.update(counter.toByte())
            previous = mac.doFinal()
            val count = minOf(previous.size, length - offset)
            previous.copyInto(output, offset, 0, count)
            offset += count
            counter++
        }
        return output
    }

    fun accessToken(key: ByteArray): String =
        base64Url(hkdfSha256(key, ByteArray(0), ACCESS_INFO.toByteArray(Charsets.UTF_8), ACCESS_TOKEN_BYTES))

    fun tokenMatches(key: ByteArray, presented: String?): Boolean {
        if (presented.isNullOrEmpty()) return false
        return MessageDigest.isEqual(
            accessToken(key).toByteArray(Charsets.US_ASCII),
            presented.toByteArray(Charsets.UTF_8),
        )
    }

    fun encrypt(plaintext: ByteArray, key: ByteArray): ByteArray {
        require(key.size == KEY_BYTES) { "Quiz keys are $KEY_BYTES bytes" }
        val nonce = randomBytes(NONCE_BYTES)
        val cipher = Cipher.getInstance(CIPHER)
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
        return nonce + cipher.doFinal(plaintext)
    }

    fun newId(): UUID = idFromBytes(randomBytes(ID_BYTES))

    fun idFromBytes(bytes: ByteArray): UUID {
        require(bytes.size == ID_BYTES) { "Quiz ids are $ID_BYTES bytes" }
        val buffer = ByteBuffer.wrap(bytes)
        return UUID(buffer.long, buffer.long)
    }

    fun idBytes(id: UUID): ByteArray =
        ByteBuffer.allocate(ID_BYTES).putLong(id.mostSignificantBits).putLong(id.leastSignificantBits).array()

    fun idToHex(id: UUID): String = id.toString().replace("-", "")

    fun idFromHex(hex: String?): UUID? {
        if (hex == null || !hexId.matches(hex)) return null
        return UUID(hex.substring(0, 16).toULong(16).toLong(), hex.substring(16).toULong(16).toLong())
    }

    private fun hmac(key: ByteArray): Mac = Mac.getInstance(HMAC_ALGORITHM).apply {
        init(SecretKeySpec(key, HMAC_ALGORITHM))
    }
}
