package dev.dertyp.audio

import dev.dertyp.plugins.*
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.bytedeco.ffmpeg.global.avcodec
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path

class AlacTest {
    private val transcoder = Transcoder(mockk(relaxed = true))
    private val indexer = object : BaseIndexer(mockk(relaxed = true)) {
        override val id = "test"
        override val name = "test"
    }

    private fun flacSource(dir: Path, bitDepth: Int): Path = runBlocking {
        val wav = LosslessFixture.pcmWav(dir.resolve("source-$bitDepth.wav"), bitDepth)
        val flac = dir.resolve("source-$bitDepth.flac")
        transcoder.convertLossless(wav.toFile(), flac.toFile(), LosslessFormat.FLAC)
        flac
    }

    private fun alac(dir: Path, bitDepth: Int, name: String = "song.m4a"): Path = runBlocking {
        val alac = dir.resolve(name)
        transcoder.convertLossless(flacSource(dir, bitDepth).toFile(), alac.toFile(), LosslessFormat.ALAC)
        alac
    }

    @ParameterizedTest
    @ValueSource(ints = [16, 24])
    fun `flac converts to alac keeping the bit depth`(bitDepth: Int, @TempDir dir: Path) {
        val flac = flacSource(dir, bitDepth)
        assertEquals(bitDepth, LosslessFixture.probe(flac).bitDepth)

        val alac = alac(dir, bitDepth)

        val probe = LosslessFixture.probe(alac)
        assertEquals(avcodec.AV_CODEC_ID_ALAC, probe.codec)
        assertEquals(LosslessFormat.ALAC, probe.format)
        assertEquals(bitDepth, probe.bitDepth)
        assertEquals(LosslessFixture.SAMPLE_RATE, probe.sampleRate)
        assertEquals(LosslessFixture.CHANNELS, probe.channels)
        assertEquals(bitDepth, AudioFileIO.read(alac.toFile()).audioHeader.bitsPerSample)
    }

    @ParameterizedTest
    @EnumSource(value = LosslessFormat::class, names = ["FLAC", "WAV", "AIFF"])
    fun `24 bit alac converts to other lossless formats keeping 24 bit`(target: LosslessFormat, @TempDir dir: Path) {
        val alac = alac(dir, 24)
        val output = dir.resolve("out.${target.extension}")

        runBlocking { transcoder.convertLossless(alac.toFile(), output.toFile(), target) }

        val probe = LosslessFixture.probe(output)
        assertEquals(target, probe.format)
        assertEquals(Transcoder.losslessCodec(target, 24), probe.codec)
        assertEquals(24, probe.bitDepth)
        assertEquals(LosslessFixture.SAMPLE_RATE, probe.sampleRate)
        assertEquals(24, AudioFileIO.read(output.toFile()).audioHeader.bitsPerSample)
    }

    @Test
    fun `audio info fills for alac`(@TempDir dir: Path) {
        val alac = alac(dir, 24)

        val info = AudioProbe.probe(alac.toFile())!!

        assertEquals("alac", info.codec)
        assertEquals(LosslessFixture.SAMPLE_RATE, info.sampleRate)
        assertEquals(24, info.bitsPerSample)
        assertEquals(LosslessFixture.CHANNELS, info.channels)
    }

    @Test
    fun `tags and cover survive conversion to alac and back`(@TempDir dir: Path): Unit = runBlocking {
        val flac = flacSource(dir, 24)
        val cover = LosslessFixture.coverPng()
        AudioFileIO.read(flac.toFile()).apply {
            tagOrCreateAndSetDefault.apply {
                setField(FieldKey.TITLE, "Fixture Title")
                setField(FieldKey.ARTIST, "Fixture Artist")
                setField(FieldKey.ALBUM, "Fixture Album")
                setField(FieldKey.ISRC, "USRC17607839")
                setField(FieldKey.BARCODE, "0602547924032")
                setField(FieldKey.MUSICBRAINZ_TRACK_ID, "8f3471b5-7e6a-48da-86a9-c1c07a0f47ae")
                setField(FieldKey.TRACK, "3")
                setField(FieldKey.TRACK_TOTAL, "12")
            }
            setCoverImage(cover)
            setOriginalUrl("https://example.com/track/1")
            setExplicit(true)
            commit()
        }

        val alac = dir.resolve("song.m4a")
        transcoder.convertLossless(flac.toFile(), alac.toFile(), LosslessFormat.ALAC)
        val back = dir.resolve("back.flac")
        transcoder.convertLossless(alac.toFile(), back.toFile(), LosslessFormat.FLAC)

        listOf(alac, back).forEach { path ->
            val file = AudioFileIO.read(path.toFile())
            val tag = file.tag
            assertEquals("Fixture Title", tag.getFirst(FieldKey.TITLE), path.toString())
            assertEquals("Fixture Artist", tag.getFirst(FieldKey.ARTIST), path.toString())
            assertEquals("Fixture Album", tag.getFirst(FieldKey.ALBUM), path.toString())
            assertEquals("USRC17607839", file.isrc, path.toString())
            assertEquals("0602547924032", file.barcode, path.toString())
            assertEquals("8f3471b5-7e6a-48da-86a9-c1c07a0f47ae", file.musicBrainzTrackId, path.toString())
            assertEquals("3", tag.getFirst(FieldKey.TRACK), path.toString())
            assertEquals("12", tag.getFirst(FieldKey.TRACK_TOTAL), path.toString())
            assertArrayEquals(cover, file.coverImage, path.toString())
            assertEquals("https://example.com/track/1", file.originalUrl, path.toString())
            assertTrue(file.isExplicit, path.toString())
        }
    }

    @Test
    fun `m4a counts as lossless only for alac main files`(@TempDir dir: Path) {
        val alac = alac(dir, 16)
        val aac = LosslessFixture.aacM4a(dir.resolve("aac.m4a"))
        val atmosNamed = dir.resolve("song.atmos.m4a").also { Files.copy(alac, it) }

        assertTrue(alac.isAlac)
        assertEquals(LosslessFormat.ALAC, alac.losslessFormat)
        assertEquals(LosslessFormat.ALAC, alac.toFile().losslessFormat)
        assertTrue(indexer.isAudio(alac))
        assertTrue(indexer.canHandle(alac))

        assertFalse(aac.isAlac)
        assertNull(aac.losslessFormat)
        assertFalse(aac.toFile().isLossless)
        assertFalse(indexer.isAudio(aac))
        assertNull(LosslessFixture.probe(aac).format)

        assertFalse(atmosNamed.isAlac)
        assertNull(atmosNamed.losslessFormat)
        assertFalse(indexer.isAudio(atmosNamed))

        assertFalse(dir.resolve("missing.m4a").isLossless)
    }
}
