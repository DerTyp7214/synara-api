package dev.dertyp.audio

import org.bytedeco.ffmpeg.global.avcodec
import org.bytedeco.ffmpeg.global.avutil
import org.bytedeco.javacv.FFmpegFrameGrabber
import org.bytedeco.javacv.FFmpegFrameRecorder
import org.bytedeco.javacv.FrameGrabber
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.IntBuffer
import java.nio.ShortBuffer
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.math.PI
import kotlin.math.sin

object LosslessFixture {
    const val CHANNELS = 2
    const val SAMPLE_RATE = 44100
    private const val CHUNK = 4410

    fun pcmWav(path: Path, bitDepth: Int, seconds: Int = 1): Path {
        val highRes = bitDepth > 16
        val recorder = FFmpegFrameRecorder(path.toString(), CHANNELS).apply {
            imageWidth = 0
            imageHeight = 0
            videoCodec = avcodec.AV_CODEC_ID_NONE
            format = "wav"
            audioCodec = if (highRes) avcodec.AV_CODEC_ID_PCM_S24LE else avcodec.AV_CODEC_ID_PCM_S16LE
            sampleFormat = if (highRes) avutil.AV_SAMPLE_FMT_S32 else avutil.AV_SAMPLE_FMT_S16
            sampleRate = SAMPLE_RATE
            start()
        }
        var t = 0
        repeat(seconds * SAMPLE_RATE / CHUNK) {
            if (highRes) {
                val buffer = IntBuffer.allocate(CHUNK * CHANNELS)
                repeat(CHUNK) {
                    val value = (sin(2 * PI * 440 * t / SAMPLE_RATE) * 0.5 * (1 shl 23)).toInt() shl 8
                    repeat(CHANNELS) { buffer.put(value) }
                    t++
                }
                buffer.flip()
                recorder.recordSamples(SAMPLE_RATE, CHANNELS, buffer)
            } else {
                val buffer = ShortBuffer.allocate(CHUNK * CHANNELS)
                repeat(CHUNK) {
                    val value = (sin(2 * PI * 440 * t / SAMPLE_RATE) * 0.5 * Short.MAX_VALUE).toInt().toShort()
                    repeat(CHANNELS) { buffer.put(value) }
                    t++
                }
                buffer.flip()
                recorder.recordSamples(SAMPLE_RATE, CHANNELS, buffer)
            }
        }
        recorder.stop()
        recorder.release()
        return path
    }

    fun aacM4a(path: Path): Path {
        val recorder = FFmpegFrameRecorder(path.toString(), CHANNELS).apply {
            imageWidth = 0
            imageHeight = 0
            videoCodec = avcodec.AV_CODEC_ID_NONE
            format = "ipod"
            audioCodec = avcodec.AV_CODEC_ID_AAC
            sampleFormat = avutil.AV_SAMPLE_FMT_FLTP
            sampleRate = SAMPLE_RATE
            audioBitrate = 128_000
            start()
        }
        val buffer = ShortBuffer.allocate(CHUNK * CHANNELS)
        repeat(10) { recorder.recordSamples(SAMPLE_RATE, CHANNELS, buffer.rewind()) }
        recorder.stop()
        recorder.release()
        return path
    }

    fun coverPng(): ByteArray {
        val image = BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB)
        val graphics = image.createGraphics()
        graphics.color = Color.ORANGE
        graphics.fillRect(0, 0, 8, 8)
        graphics.dispose()
        return ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
    }

    data class Probe(val codec: Int, val bitDepth: Int, val sampleRate: Int, val channels: Int, val format: LosslessFormat?)

    fun probe(path: Path): Probe = FFmpegFrameGrabber(path.toString()).use { grabber ->
        grabber.sampleMode = FrameGrabber.SampleMode.RAW
        grabber.start()
        Probe(
            codec = grabber.audioCodec,
            bitDepth = FfmpegProbe.sourceBitDepth(grabber),
            sampleRate = grabber.sampleRate,
            channels = grabber.audioChannels,
            format = LosslessFormat.fromFfmpegFormat(grabber.format, grabber.audioCodec),
        )
    }
}
