package dev.dertyp.audio

import dev.dertyp.configureTagOptions
import org.bytedeco.ffmpeg.global.avcodec
import org.bytedeco.ffmpeg.global.avutil
import org.bytedeco.javacv.FFmpegFrameGrabber
import org.bytedeco.javacv.FFmpegFrameRecorder
import org.bytedeco.javacv.FrameGrabber
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.io.File
import java.nio.ShortBuffer
import java.security.MessageDigest
import java.util.UUID
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SynaraIdTagTest {
    @TempDir
    lateinit var directory: File

    enum class Fixture(val extension: String, val format: String, val codec: Int, val sampleFormat: Int) {
        FLAC("flac", "flac", avcodec.AV_CODEC_ID_FLAC, avutil.AV_SAMPLE_FMT_S16),
        WAV("wav", "wav", avcodec.AV_CODEC_ID_PCM_S16LE, avutil.AV_SAMPLE_FMT_S16),
        AIFF("aiff", "aiff", avcodec.AV_CODEC_ID_PCM_S16BE, avutil.AV_SAMPLE_FMT_S16),
        M4A("m4a", "ipod", avcodec.AV_CODEC_ID_AAC, avutil.AV_SAMPLE_FMT_FLTP),
    }

    @BeforeEach
    fun setUp() {
        configureTagOptions()
    }

    private fun write(fixture: Fixture, title: String? = null): File {
        val file = File(directory, "song.${fixture.extension}")
        val sampleRate = 44100
        val recorder = FFmpegFrameRecorder(file.absolutePath, 2).apply {
            audioCodec = fixture.codec
            format = fixture.format
            sampleFormat = fixture.sampleFormat
            this.sampleRate = sampleRate
            if (fixture == Fixture.M4A) audioBitrate = 128_000
            if (title != null) setMetadata("title", title)
            start()
        }
        val count = sampleRate / 2
        val buffer = ShortBuffer.allocate(count * 2)
        repeat(count) { i ->
            val value = (sin(2 * PI * 440 * i / sampleRate) * 0.5 * Short.MAX_VALUE).toInt().toShort()
            buffer.put(value)
            buffer.put(value)
        }
        recorder.recordSamples(sampleRate, 2, buffer.rewind())
        recorder.stop()
        recorder.release()
        return file
    }

    private fun audioDigest(file: File): String {
        val digest = MessageDigest.getInstance("MD5")
        val grabber = FFmpegFrameGrabber(file.absolutePath)
        grabber.sampleMode = FrameGrabber.SampleMode.SHORT
        grabber.start()
        while (true) {
            val frame = grabber.grabSamples() ?: break
            frame.samples.forEach { channel ->
                val samples = channel as ShortBuffer
                for (i in samples.position() until samples.limit()) {
                    val value = samples.get(i).toInt()
                    digest.update(value.toByte())
                    digest.update((value shr 8).toByte())
                }
            }
        }
        grabber.stop()
        grabber.release()
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    @ParameterizedTest
    @EnumSource(Fixture::class)
    fun `a written id reads back and replaces an earlier one`(fixture: Fixture) {
        val file = write(fixture)
        assertNull(SynaraIdTag.read(file))

        val first = UUID.randomUUID()
        SynaraIdTag.write(file, first)
        assertEquals(first, SynaraIdTag.read(file))
        if (fixture == Fixture.WAV || fixture == Fixture.AIFF) {
            val content = file.readBytes().toString(Charsets.ISO_8859_1)
            assertTrue(content.contains("id3 ", ignoreCase = true), "ID3 chunk in ${fixture.extension}")
            assertTrue(content.contains("TXXX"), "TXXX frame in ${fixture.extension}")
        }

        val second = UUID.randomUUID()
        SynaraIdTag.write(file, second)
        assertEquals(second, SynaraIdTag.read(file))
    }

    @ParameterizedTest
    @EnumSource(Fixture::class)
    fun `writing the id keeps the audio and the other tags and updates the modification time`(fixture: Fixture) {
        val file = if (fixture == Fixture.WAV) write(fixture, "Kept Title") else write(fixture).also { file ->
            val audioFile = AudioFileIO.read(file)
            audioFile.tagOrCreateAndSetDefault.setField(FieldKey.TITLE, "Kept Title")
            audioFile.commit()
        }
        file.setLastModified(1_600_000_000_000)
        val titleBefore = AudioFileIO.read(file).tag.getFirst(FieldKey.TITLE)
        assertTrue(titleBefore.startsWith("Kept Title"), "fixture title $titleBefore")
        val audioBefore = audioDigest(file)

        val id = UUID.randomUUID()
        SynaraIdTag.write(file, id)

        assertEquals(audioBefore, audioDigest(file))
        assertTrue(file.lastModified() > 1_600_000_000_000, "modification time ${file.lastModified()}")
        assertEquals(titleBefore.trimEnd('\u0000'), AudioFileIO.read(file).tag.getFirst(FieldKey.TITLE).trimEnd('\u0000'))
        assertEquals(id, SynaraIdTag.read(file))
    }

    @ParameterizedTest
    @EnumSource(Fixture::class)
    fun `ensure leaves a file that already carries the id untouched`(fixture: Fixture) {
        val file = write(fixture)
        val id = UUID.randomUUID()
        SynaraIdTag.write(file, id)
        val bytes = file.readBytes()

        SynaraIdTag.ensure(file, id)

        assertEquals(bytes.toList(), file.readBytes().toList())
    }
}
