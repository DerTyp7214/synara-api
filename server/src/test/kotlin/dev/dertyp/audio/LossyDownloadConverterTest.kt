package dev.dertyp.audio

import dev.dertyp.plugins.*
import dev.dertyp.services.StorageService
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.bytedeco.ffmpeg.global.avcodec
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.core.module.dsl.singleOf
import org.koin.dsl.module
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.writeBytes

class LossyDownloadConverterTest {
    @BeforeEach
    fun setup() {
        startKoin {
            modules(module {
                single { mockk<StorageService>(relaxed = true) }
                singleOf(::Transcoder)
            })
        }
    }

    @AfterEach
    fun tearDown() {
        stopKoin()
    }

    private fun taggedAac(dir: Path, cover: ByteArray): Path {
        val m4a = LosslessFixture.aacM4a(dir.resolve("13165955.m4a"))
        AudioFileIO.read(m4a.toFile()).apply {
            tagOrCreateAndSetDefault.apply {
                setField(FieldKey.TITLE, "Lossy Title")
                setField(FieldKey.ARTIST, "Lossy Artist")
                setField(FieldKey.ALBUM, "Lossy Album")
                setField(FieldKey.ISRC, "USRC17607839")
                setField(FieldKey.TRACK, "2")
            }
            setCoverImage(cover)
            setOriginalUrl("https://tidal.com/track/13165955")
            commit()
        }
        return m4a
    }

    @Test
    fun `aac download becomes flac with tags and cover, the original is removed`(@TempDir dir: Path): Unit = runBlocking {
        val cover = LosslessFixture.coverPng()
        val m4a = taggedAac(dir, cover)
        val log = mutableListOf<String>()

        val flac = LossyDownloadConverter(AudioConfig(LosslessFormat.FLAC)).convert(m4a) { log.add(it) }

        assertEquals(dir.resolve("13165955.flac"), flac)
        assertFalse(m4a.exists())
        assertEquals(listOf("Transcoded 13165955.m4a -> 13165955.flac"), log)
        assertEquals(listOf(flac), dir.listDirectoryEntries())
        assertEquals(avcodec.AV_CODEC_ID_FLAC, LosslessFixture.probe(flac!!).codec)
        val file = AudioFileIO.read(flac.toFile())
        assertEquals("Lossy Title", file.tag.getFirst(FieldKey.TITLE))
        assertEquals("Lossy Artist", file.tag.getFirst(FieldKey.ARTIST))
        assertEquals("Lossy Album", file.tag.getFirst(FieldKey.ALBUM))
        assertEquals("2", file.tag.getFirst(FieldKey.TRACK))
        assertEquals("USRC17607839", file.isrc)
        assertEquals("https://tidal.com/track/13165955", file.originalUrl)
        assertArrayEquals(cover, file.coverImage)
    }

    @Test
    fun `alac target replaces the same-named aac m4a`(@TempDir dir: Path): Unit = runBlocking {
        val cover = LosslessFixture.coverPng()
        val m4a = taggedAac(dir, cover)

        val alac = LossyDownloadConverter(AudioConfig(LosslessFormat.ALAC)).convert(m4a) {}

        assertEquals(m4a, alac)
        assertEquals(listOf(m4a), dir.listDirectoryEntries())
        assertEquals(avcodec.AV_CODEC_ID_ALAC, LosslessFixture.probe(m4a).codec)
        assertTrue(m4a.isAlac)
        assertEquals("Lossy Title", AudioFileIO.read(m4a.toFile()).tag.getFirst(FieldKey.TITLE))
        assertArrayEquals(cover, AudioFileIO.read(m4a.toFile()).coverImage)
    }

    @Test
    fun `a failed conversion keeps the source, leaves no partial output and is logged`(@TempDir dir: Path): Unit = runBlocking {
        val garbage = dir.resolve("broken.m4a").apply { writeBytes(ByteArray(64) { 1 }) }
        val log = mutableListOf<String>()

        assertNull(LossyDownloadConverter(AudioConfig(LosslessFormat.FLAC)).convert(garbage) { log.add(it) })

        assertTrue(garbage.exists())
        assertEquals(listOf(garbage), dir.listDirectoryEntries())
        assertTrue(log.single().startsWith("Transcoding broken.m4a to flac failed"))
    }
}
