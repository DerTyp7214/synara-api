package dev.dertyp.services.quiz

import dev.dertyp.audio.FfmpegProbe
import dev.dertyp.audio.Transcoder
import dev.dertyp.data.SongAudioTimeline
import dev.dertyp.services.StorageService
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.bytedeco.ffmpeg.global.avcodec
import org.bytedeco.ffmpeg.global.avutil
import org.bytedeco.javacv.FFmpegFrameGrabber
import org.bytedeco.javacv.FFmpegFrameRecorder
import org.bytedeco.javacv.FrameGrabber
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.FloatBuffer
import java.nio.ShortBuffer
import java.util.UUID
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class QuizClipTest {
    @TempDir
    lateinit var directory: File

    private fun writeFlac(file: File, durationMs: Int, sampleRate: Int = 44100) {
        val recorder = FFmpegFrameRecorder(file.absolutePath, 2).apply {
            audioCodec = avcodec.AV_CODEC_ID_FLAC
            format = "flac"
            sampleFormat = avutil.AV_SAMPLE_FMT_S16
            this.sampleRate = sampleRate
            start()
        }
        val count = sampleRate * durationMs / 1000
        val buffer = ShortBuffer.allocate(count * 2)
        repeat(count) { i ->
            val value = (sin(2 * PI * 440 * i / sampleRate) * 0.5 * Short.MAX_VALUE).toInt().toShort()
            buffer.put(value)
            buffer.put(value)
        }
        recorder.recordSamples(sampleRate, 2, buffer.rewind())
        recorder.stop()
        recorder.release()
    }

    private fun peaks(file: File, windowMs: Int): Pair<Float, Float> {
        val grabber = FFmpegFrameGrabber(file.absolutePath)
        grabber.sampleMode = FrameGrabber.SampleMode.FLOAT
        grabber.start()
        val window = grabber.sampleRate * windowMs / 1000
        val samples = mutableListOf<Float>()
        while (true) {
            val frame = grabber.grabSamples() ?: break
            val buffer = frame.samples.first() as FloatBuffer
            val stride = if (frame.samples.size > 1) 1 else frame.audioChannels
            var i = buffer.position()
            while (i < buffer.limit()) {
                samples += abs(buffer.get(i))
                i += stride
            }
        }
        grabber.stop()
        grabber.release()
        val head = samples.drop(window / 4).take(window).maxOrNull() ?: 0f
        val middle = samples.drop(samples.size / 2).take(window).maxOrNull() ?: 0f
        return head to middle
    }

    @Test
    fun `a clip is cut to the requested length as AAC in MP4 with a fade in`(): Unit = runBlocking {
        val source = directory.resolve("tone.flac")
        writeFlac(source, durationMs = 6000)

        val bytes = Transcoder(mockk<StorageService>(relaxed = true)).transcodeClip(source, startMs = 1000, durationMs = 3000)
        val clip = directory.resolve("clip.m4a").apply { writeBytes(bytes) }

        assertEquals("ftyp", bytes.copyOfRange(4, 8).toString(Charsets.US_ASCII))
        val duration = FfmpegProbe.duration(clip).inWholeMilliseconds
        assertTrue(duration in 2800..3300, "clip lasts $duration ms")
        val (head, middle) = peaks(clip, windowMs = 40)
        assertTrue(middle > 0.3f, "middle peak $middle")
        assertTrue(head < middle / 2, "head peak $head against middle $middle")
    }

    @Test
    fun `the clip starts at the loudest window of the envelope`() {
        val envelope = List(300) { if (it in 120..199) -6f else -40f }
        val timeline = SongAudioTimeline(songId = UUID.randomUUID(), envelopeHz = 10, envelopeDb = envelope)

        assertEquals(12_000, QuizClipWindow.startMs(timeline, songDurationMs = 30_000, clipMs = 8_000))
        val late = SongAudioTimeline(songId = UUID.randomUUID(), envelopeHz = 10, envelopeDb = List(300) { if (it >= 250) -6f else -40f })
        assertEquals(22_000, QuizClipWindow.startMs(late, songDurationMs = 30_000, clipMs = 8_000))
        assertEquals(17_000, QuizClipWindow.startMs(late, songDurationMs = 25_000, clipMs = 8_000))
        assertNull(QuizClipWindow.loudestStartMs(envelope.take(50), 10, 8_000))
    }

    @Test
    fun `without an envelope the clip starts at 30 percent and still fits`() {
        assertEquals(60_000, QuizClipWindow.startMs(null, songDurationMs = 200_000, clipMs = 12_000))
        assertEquals(0, QuizClipWindow.startMs(null, songDurationMs = 5_000, clipMs = 12_000))
        assertEquals(6_000, QuizClipWindow.startMs(null, songDurationMs = 20_000, clipMs = 12_000))
        assertEquals(3_000, QuizClipWindow.startMs(null, songDurationMs = 15_000, clipMs = 12_000))
    }
}
