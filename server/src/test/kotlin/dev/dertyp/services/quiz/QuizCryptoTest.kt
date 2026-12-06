package dev.dertyp.services.quiz

import dev.dertyp.data.QuizQuestionType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.ByteBuffer
import java.util.Base64
import java.util.HexFormat
import java.util.UUID
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class QuizCryptoTest {
    private val hex = HexFormat.of()

    @TempDir
    lateinit var directory: File

    private class DecodedLink(
        val version: Int,
        val tls: Boolean,
        val port: Int,
        val host: String,
        val instanceId: String,
        val quizId: ByteArray,
        val key: ByteArray,
    )

    private fun decodeLink(url: String): DecodedLink {
        assertTrue(url.startsWith(QuizLinks.BASE_URL))
        val fragment = url.removePrefix(QuizLinks.BASE_URL)
        assertFalse('=' in fragment)
        val buffer = ByteBuffer.wrap(Base64.getUrlDecoder().decode(fragment))
        val version = buffer.get().toInt() and 0xFF
        val flags = buffer.get().toInt() and 0xFF
        val port = buffer.short.toInt() and 0xFFFF
        val host = ByteArray(buffer.get().toInt() and 0xFF).also(buffer::get)
        val instance = ByteArray(buffer.get().toInt() and 0xFF).also(buffer::get)
        val quizId = ByteArray(16).also(buffer::get)
        val key = ByteArray(32).also(buffer::get)
        assertEquals(0, buffer.remaining())
        return DecodedLink(version, flags and 1 == 1, port, host.toString(Charsets.UTF_8), instance.toString(Charsets.UTF_8), quizId, key)
    }

    private fun decrypt(blob: ByteArray, key: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, blob.copyOfRange(0, 12)))
        return cipher.doFinal(blob, 12, blob.size - 12)
    }

    @Test
    fun `hkdf matches RFC 5869 test case 1`() {
        val okm = QuizCrypto.hkdfSha256(
            ikm = hex.parseHex("0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b"),
            salt = hex.parseHex("000102030405060708090a0b0c"),
            info = hex.parseHex("f0f1f2f3f4f5f6f7f8f9"),
            length = 42,
        )
        assertEquals(
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865",
            hex.formatHex(okm),
        )
    }

    @Test
    fun `hkdf with an empty salt matches RFC 5869 test case 3`() {
        val okm = QuizCrypto.hkdfSha256(
            ikm = hex.parseHex("0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b"),
            salt = ByteArray(0),
            info = ByteArray(0),
            length = 42,
        )
        assertEquals(
            "8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8",
            hex.formatHex(okm),
        )
    }

    @Test
    fun `the access token is the unpadded base64url HKDF of the key with the quiz info`() {
        val key = ByteArray(32) { it.toByte() }
        val expected = Base64.getUrlEncoder().withoutPadding().encodeToString(
            QuizCrypto.hkdfSha256(key, ByteArray(32), "synara-quiz-access".toByteArray(), 32)
        )
        val token = QuizCrypto.accessToken(key)

        assertEquals(expected, token)
        assertEquals(43, token.length)
        assertTrue(QuizCrypto.tokenMatches(key, token))
        assertFalse(QuizCrypto.tokenMatches(key, token.dropLast(1) + if (token.last() == 'A') 'B' else 'A'))
        assertFalse(QuizCrypto.tokenMatches(key, ""))
        assertFalse(QuizCrypto.tokenMatches(key, null))
        assertFalse(QuizCrypto.tokenMatches(ByteArray(32), token))
    }

    @Test
    fun `quiz ids are 32 lowercase hex digits and parse back`() {
        val id = QuizCrypto.newId()
        val text = QuizCrypto.idToHex(id)

        assertTrue(Regex("^[0-9a-f]{32}$").matches(text))
        assertEquals(id, QuizCrypto.idFromHex(text))
        assertEquals(text, hex.formatHex(QuizCrypto.idBytes(id)))
        assertNull(QuizCrypto.idFromHex(text.uppercase()))
        assertNull(QuizCrypto.idFromHex(id.toString()))
        assertNull(QuizCrypto.idFromHex(text.drop(1)))
        assertNull(QuizCrypto.idFromHex(null))
    }

    @Test
    fun `the link encodes layout v1 and its parts come from the same data`() {
        val id = UUID.fromString("00112233-4455-6677-8899-aabbccddeeff")
        val key = ByteArray(32) { (255 - it).toByte() }
        val target = QuizLinkTarget("proxy.example.org", 8443, true, "my-instance")

        val link = QuizLinks.link(target, id, key)
        val decoded = decodeLink(link.url)

        assertEquals(1, decoded.version)
        assertTrue(decoded.tls)
        assertEquals(8443, decoded.port)
        assertEquals("proxy.example.org", decoded.host)
        assertEquals("my-instance", decoded.instanceId)
        assertEquals("00112233445566778899aabbccddeeff", hex.formatHex(decoded.quizId))
        assertContentEquals(key, decoded.key)

        assertEquals(decoded.host, link.proxyHost)
        assertEquals(decoded.port, link.proxyPort)
        assertEquals(decoded.tls, link.tls)
        assertEquals(decoded.instanceId, link.instanceId)
        assertEquals(hex.formatHex(decoded.quizId), link.quizId)
        assertContentEquals(decoded.key, Base64.getUrlDecoder().decode(link.key))
        assertFalse('=' in link.key)

        val plain = decodeLink(QuizLinks.link(target.copy(tls = false, port = 80), id, key).url)
        assertFalse(plain.tls)
        assertEquals(80, plain.port)
    }

    @Test
    fun `the link refuses parts that do not fit the layout`() {
        val key = ByteArray(32)
        assertThrows<IllegalArgumentException> {
            QuizLinks.encode(QuizLinkTarget("h".repeat(256), 443, true, "i"), UUID.randomUUID(), key)
        }
        assertThrows<IllegalArgumentException> {
            QuizLinks.encode(QuizLinkTarget("h", 70000, true, "i"), UUID.randomUUID(), key)
        }
        assertThrows<IllegalArgumentException> {
            QuizLinks.encode(QuizLinkTarget("h", 443, true, "i"), UUID.randomUUID(), ByteArray(16))
        }
    }

    @Test
    fun `the bundle file decrypts to the SQZ1 container`() {
        val key = QuizCrypto.randomBytes(32)
        val clip = ByteArray(1000) { it.toByte() }
        val cover = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3)
        val questions = listOf(
            QuizManifestQuestion(
                type = QuizQuestionType.NAME_THAT_SONG,
                prompt = "Which song is this?",
                variants = listOf(
                    QuizManifestVariant(
                        clip = "clip0",
                        options = listOf(
                            QuizManifestOption("Song A", "Artist A", "cover0"),
                            QuizManifestOption("Song B", null, null),
                        ),
                        correct = 1,
                    )
                ),
            )
        )
        val plaintext = QuizBundle.plaintext(
            "Quiz", "Alex", 1_800_000_000_000, 12, questions,
            listOf(QuizAsset("clip0", QuizBundle.MIME_CLIP, clip), QuizAsset("cover0", QuizBundle.MIME_COVER, cover)),
        )
        val hexId = QuizCrypto.idToHex(QuizCrypto.newId())

        val size = QuizBundle.write(directory, hexId, plaintext, key)
        val file = QuizBundle.file(directory, hexId)

        assertEquals("$hexId.bin", file.name)
        assertEquals(listOf(file.name), directory.list()?.toList())
        val blob = file.readBytes()
        assertEquals(size, blob.size.toLong())
        assertEquals(12 + plaintext.size + 16, blob.size)
        val decrypted = decrypt(blob, key)
        assertContentEquals(plaintext, decrypted)
        assertThrows<AEADBadTagException> { decrypt(blob, ByteArray(32)) }

        assertEquals("SQZ1", decrypted.copyOfRange(0, 4).toString(Charsets.US_ASCII))
        val manifestLength = ByteBuffer.wrap(decrypted, 4, 4).int
        val manifestText = decrypted.copyOfRange(8, 8 + manifestLength).toString(Charsets.UTF_8)
        val assetsStart = 8 + manifestLength
        val manifest = Json.parseToJsonElement(manifestText).jsonObject

        assertEquals(
            listOf("formatVersion", "title", "displayName", "expiresAt", "clipSeconds", "scoring", "assets", "questions"),
            manifest.keys.toList(),
        )
        assertEquals(1, manifest.getValue("formatVersion").jsonPrimitive.int)
        assertEquals("Quiz", manifest.getValue("title").jsonPrimitive.content)
        assertEquals("Alex", manifest.getValue("displayName").jsonPrimitive.content)
        assertEquals(1_800_000_000_000, manifest.getValue("expiresAt").jsonPrimitive.long)
        assertEquals(12, manifest.getValue("clipSeconds").jsonPrimitive.int)
        val scoring = manifest.getValue("scoring").jsonObject
        assertEquals(50, scoring.getValue("base").jsonPrimitive.int)
        assertEquals(50, scoring.getValue("speed").jsonPrimitive.int)

        val assets = manifest.getValue("assets").jsonArray.map { it.jsonObject }
        assertEquals(listOf("clip0", "cover0"), assets.map { it.getValue("ref").jsonPrimitive.content })
        assertEquals(listOf("audio/mp4", "image/jpeg"), assets.map { it.getValue("mime").jsonPrimitive.content })
        val bytesByRef = assets.associate { asset ->
            val offset = asset.getValue("offset").jsonPrimitive.int
            val length = asset.getValue("length").jsonPrimitive.int
            asset.getValue("ref").jsonPrimitive.content to decrypted.copyOfRange(assetsStart + offset, assetsStart + offset + length)
        }
        assertContentEquals(clip, bytesByRef["clip0"])
        assertContentEquals(cover, bytesByRef["cover0"])
        assertEquals(assetsStart + clip.size + cover.size, decrypted.size)

        val question = manifest.getValue("questions").jsonArray.single().jsonObject
        assertEquals(listOf("type", "prompt", "variants"), question.keys.toList())
        assertEquals("NAME_THAT_SONG", question.getValue("type").jsonPrimitive.content)
        val variant = question.getValue("variants").jsonArray.single().jsonObject
        assertEquals(listOf("clip", "options", "correct"), variant.keys.toList())
        assertEquals("clip0", variant.getValue("clip").jsonPrimitive.content)
        assertEquals(1, variant.getValue("correct").jsonPrimitive.int)
        val options = variant.getValue("options").jsonArray.map { it.jsonObject }
        assertEquals(listOf("title", "artist", "cover"), options.first().keys.toList())
        assertEquals("cover0", options.first().getValue("cover").jsonPrimitive.content)
        assertEquals(JsonNull, options.last().getValue("artist"))
        assertEquals(JsonNull, options.last().getValue("cover"))
    }

    @Test
    fun `points follow the scoring constants`() {
        assertEquals(0, QuizBundle.points(false, 0, 12))
        assertEquals(100, QuizBundle.points(true, 0, 12))
        assertEquals(50, QuizBundle.points(true, 12_000, 12))
        assertEquals(75, QuizBundle.points(true, 6_000, 12))
        assertEquals(97, QuizBundle.points(true, 500, 8))
    }
}
