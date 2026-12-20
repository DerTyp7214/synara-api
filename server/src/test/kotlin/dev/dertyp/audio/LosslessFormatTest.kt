package dev.dertyp.audio

import io.ktor.server.config.MapApplicationConfig
import org.bytedeco.ffmpeg.global.avcodec
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

class LosslessFormatTest {

    @Test
    fun `fromExtension maps known extensions case-insensitively`() {
        assertEquals(LosslessFormat.FLAC, LosslessFormat.fromExtension("flac"))
        assertEquals(LosslessFormat.WAV, LosslessFormat.fromExtension("WAV"))
        assertEquals(LosslessFormat.AIFF, LosslessFormat.fromExtension("aiff"))
        assertEquals(LosslessFormat.AIFF, LosslessFormat.fromExtension("aif"))
        assertNull(LosslessFormat.fromExtension("mp3"))
        assertNull(LosslessFormat.fromExtension("m4a"))
        assertNull(LosslessFormat.fromExtension(""))
    }

    @Test
    fun `file helpers use the extension`() {
        assertTrue(File("/music/a.wav").isLossless)
        assertEquals(LosslessFormat.AIFF, File("/music/a.AIF").losslessFormat)
        assertFalse(File("/music/a.ogg").isLossless)
        assertFalse(File("/music/missing.m4a").isLossless)
        assertNull(File("/music/missing.atmos.m4a").losslessFormat)
    }

    @Test
    fun `parse falls back to FLAC`() {
        assertEquals(LosslessFormat.FLAC, LosslessFormat.parse(null))
        assertEquals(LosslessFormat.FLAC, LosslessFormat.parse(""))
        assertEquals(LosslessFormat.FLAC, LosslessFormat.parse("mp3"))
        assertEquals(LosslessFormat.WAV, LosslessFormat.parse("wav"))
        assertEquals(LosslessFormat.AIFF, LosslessFormat.parse(" Aiff "))
        assertEquals(LosslessFormat.ALAC, LosslessFormat.parse("alac"))
        assertEquals(LosslessFormat.ALAC, LosslessFormat.parse("ALAC"))
    }

    @Test
    fun `fromFfmpegFormat yields alac only for alac audio in the mp4 family`() {
        val mp4Family = "mov,mp4,m4a,3gp,3g2,mj2"
        assertEquals(LosslessFormat.ALAC, LosslessFormat.fromFfmpegFormat(mp4Family, avcodec.AV_CODEC_ID_ALAC))
        assertNull(LosslessFormat.fromFfmpegFormat(mp4Family, avcodec.AV_CODEC_ID_AAC))
        assertNull(LosslessFormat.fromFfmpegFormat(mp4Family, avcodec.AV_CODEC_ID_EAC3))
        assertNull(LosslessFormat.fromFfmpegFormat("mp3", avcodec.AV_CODEC_ID_MP3))
        assertNull(LosslessFormat.fromFfmpegFormat(null, avcodec.AV_CODEC_ID_ALAC))
        assertEquals(LosslessFormat.FLAC, LosslessFormat.fromFfmpegFormat("flac", avcodec.AV_CODEC_ID_FLAC))
        assertEquals(LosslessFormat.WAV, LosslessFormat.fromFfmpegFormat("wav", avcodec.AV_CODEC_ID_PCM_S16LE))
        assertEquals(LosslessFormat.AIFF, LosslessFormat.fromFfmpegFormat("aiff", avcodec.AV_CODEC_ID_PCM_S16BE))
    }

    @Test
    fun `toAudioConfig reads the lossless format`() {
        assertEquals(
            LosslessFormat.WAV,
            MapApplicationConfig("audio.losslessFormat" to "WAV").toAudioConfig().losslessFormat
        )
        assertEquals(LosslessFormat.FLAC, MapApplicationConfig().toAudioConfig().losslessFormat)
    }
}
