package dev.dertyp.services.quiz

import dev.dertyp.data.QuizLink
import java.io.ByteArrayOutputStream
import java.util.UUID

data class QuizLinkTarget(
    val host: String,
    val port: Int,
    val tls: Boolean,
    val instanceId: String,
)

object QuizLinks {
    const val BASE_URL = "https://synara.audio/quiz#"
    const val VERSION = 1
    const val FLAG_TLS = 0x01

    fun encode(target: QuizLinkTarget, quizId: UUID, key: ByteArray): ByteArray {
        val host = target.host.toByteArray(Charsets.UTF_8)
        val instance = target.instanceId.toByteArray(Charsets.UTF_8)
        require(host.size in 1..255) { "Proxy host must be 1 to 255 bytes" }
        require(instance.size in 1..255) { "Instance id must be 1 to 255 bytes" }
        require(target.port in 0..0xFFFF) { "Proxy port ${target.port} is out of range" }
        require(key.size == QuizCrypto.KEY_BYTES) { "Quiz keys are ${QuizCrypto.KEY_BYTES} bytes" }
        return ByteArrayOutputStream().apply {
            write(VERSION)
            write(if (target.tls) FLAG_TLS else 0)
            write(target.port ushr 8 and 0xFF)
            write(target.port and 0xFF)
            write(host.size)
            write(host)
            write(instance.size)
            write(instance)
            write(QuizCrypto.idBytes(quizId))
            write(key)
        }.toByteArray()
    }

    fun link(target: QuizLinkTarget, quizId: UUID, key: ByteArray): QuizLink = QuizLink(
        url = BASE_URL + QuizCrypto.base64Url(encode(target, quizId, key)),
        proxyHost = target.host,
        proxyPort = target.port,
        tls = target.tls,
        instanceId = target.instanceId,
        quizId = QuizCrypto.idToHex(quizId),
        key = QuizCrypto.base64Url(key),
    )
}
