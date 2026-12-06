package dev.dertyp.services.quiz

import dev.dertyp.data.QuizQuestionType
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.math.roundToInt

@Serializable
data class QuizManifest(
    val formatVersion: Int,
    val title: String,
    val displayName: String,
    val expiresAt: Long,
    val clipSeconds: Int,
    val scoring: QuizScoring,
    val assets: List<QuizManifestAsset>,
    val questions: List<QuizManifestQuestion>,
)

@Serializable
data class QuizScoring(val base: Int, val speed: Int)

@Serializable
data class QuizManifestAsset(val ref: String, val offset: Long, val length: Long, val mime: String)

@Serializable
data class QuizManifestQuestion(
    val type: QuizQuestionType,
    val prompt: String,
    val variants: List<QuizManifestVariant>,
)

@Serializable
data class QuizManifestVariant(
    val clip: String?,
    val options: List<QuizManifestOption>,
    val correct: Int,
)

@Serializable
data class QuizManifestOption(val title: String, val artist: String?, val cover: String?)

class QuizAsset(val ref: String, val mime: String, val bytes: ByteArray)

object QuizBundle {
    const val MAGIC = "SQZ1"
    const val FORMAT_VERSION = 1
    const val SCORE_BASE = 50
    const val SCORE_SPEED = 50
    const val MIME_CLIP = "audio/mp4"
    const val MIME_COVER = "image/jpeg"
    const val FILE_EXTENSION = "bin"
    const val HEADER_BYTES = 8
    const val ESTIMATE_TEXT_LENGTH = 100
    const val COVER_ESTIMATE_BYTES = 30_000L

    fun points(correct: Boolean, ms: Int, clipSeconds: Int): Int {
        if (!correct) return 0
        val clipMs = clipSeconds * 1000.0
        return (SCORE_BASE + SCORE_SPEED * (1 - ms / clipMs)).roundToInt()
    }

    fun plaintext(
        title: String,
        displayName: String,
        expiresAt: Long,
        clipSeconds: Int,
        questions: List<QuizManifestQuestion>,
        assets: List<QuizAsset>,
    ): ByteArray {
        val entries = layout(assets.map { QuizManifestAsset(it.ref, 0, it.bytes.size.toLong(), it.mime) })
        val manifestBytes = manifestBytes(title, displayName, expiresAt, clipSeconds, questions, entries)
        return ByteArrayOutputStream(HEADER_BYTES + manifestBytes.size + entries.sumOf { it.length }.toInt()).apply {
            write(MAGIC.toByteArray(Charsets.US_ASCII))
            write(ByteBuffer.allocate(4).putInt(manifestBytes.size).array())
            write(manifestBytes)
            assets.forEach { write(it.bytes) }
        }.toByteArray()
    }

    fun encryptedSize(
        title: String,
        displayName: String,
        expiresAt: Long,
        clipSeconds: Int,
        questions: List<QuizManifestQuestion>,
        assets: List<QuizManifestAsset>,
    ): Long {
        val entries = layout(assets)
        val manifestBytes = manifestBytes(title, displayName, expiresAt, clipSeconds, questions, entries)
        return HEADER_BYTES + manifestBytes.size + entries.sumOf { it.length } + QuizCrypto.CIPHER_OVERHEAD_BYTES
    }

    private fun layout(assets: List<QuizManifestAsset>): List<QuizManifestAsset> {
        var offset = 0L
        return assets.map { asset -> asset.copy(offset = offset).also { offset += asset.length } }
    }

    private fun manifestBytes(
        title: String,
        displayName: String,
        expiresAt: Long,
        clipSeconds: Int,
        questions: List<QuizManifestQuestion>,
        assets: List<QuizManifestAsset>,
    ): ByteArray {
        val manifest = QuizManifest(
            formatVersion = FORMAT_VERSION,
            title = title,
            displayName = displayName,
            expiresAt = expiresAt,
            clipSeconds = clipSeconds,
            scoring = QuizScoring(SCORE_BASE, SCORE_SPEED),
            assets = assets,
            questions = questions,
        )
        return Json.encodeToString(QuizManifest.serializer(), manifest).toByteArray(Charsets.UTF_8)
    }

    fun file(directory: File, hexId: String): File = directory.resolve("$hexId.$FILE_EXTENSION")

    fun write(directory: File, hexId: String, plaintext: ByteArray, key: ByteArray): Long {
        directory.mkdirs()
        val encrypted = QuizCrypto.encrypt(plaintext, key)
        val target = file(directory, hexId)
        val temp = Files.createTempFile(directory.toPath(), "$hexId.", ".tmp")
        try {
            Files.write(temp, encrypted)
            Files.move(temp, target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
        return encrypted.size.toLong()
    }
}
