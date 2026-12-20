package dev.dertyp.audio

import dev.dertyp.plugins.ALAC_EXTENSION
import dev.dertyp.plugins.isAlac
import io.ktor.http.ContentType
import io.ktor.util.logging.KtorSimpleLogger
import org.bytedeco.ffmpeg.global.avcodec
import java.io.File
import java.nio.file.Path
import kotlin.io.path.extension

enum class LosslessFormat(
    val extension: String,
    val contentType: ContentType,
    val ffmpegFormat: String,
) {
    FLAC("flac", ContentType("audio", "flac"), "flac"),
    WAV("wav", ContentType("audio", "wav"), "wav"),
    AIFF("aiff", ContentType("audio", "aiff"), "aiff"),
    ALAC(ALAC_EXTENSION, ContentType.Audio.MP4, "ipod");

    val codec: String get() = if (this == ALAC) "alac" else extension

    companion object {
        private val logger = KtorSimpleLogger("LosslessFormat")

        private val mp4Demuxers = setOf("mov", "mp4", "m4a")

        val extensions: Set<String> = setOf("flac", "wav", "aiff", "aif")

        fun fromExtension(extension: String): LosslessFormat? = when (extension.lowercase()) {
            "flac" -> FLAC
            "wav" -> WAV
            "aiff", "aif" -> AIFF
            else -> null
        }

        fun fromFfmpegFormat(format: String?, audioCodec: Int): LosslessFormat? {
            val names = format?.lowercase()?.split(',')?.map { it.trim() }.orEmpty()
            return when {
                "flac" in names -> FLAC
                "wav" in names -> WAV
                "aiff" in names -> AIFF
                names.any { it in mp4Demuxers } && audioCodec == avcodec.AV_CODEC_ID_ALAC -> ALAC
                else -> null
            }
        }

        fun codecOf(format: String): String =
            if (format.equals(ALAC.extension, ignoreCase = true)) ALAC.codec else format

        fun of(path: Path): LosslessFormat? = fromExtension(path.extension) ?: ALAC.takeIf { path.isAlac }

        fun parse(value: String?): LosslessFormat {
            if (value.isNullOrBlank()) return FLAC
            return entries.firstOrNull { it.name.equals(value.trim(), ignoreCase = true) } ?: run {
                logger.warn("Unknown lossless format '$value', falling back to FLAC. Valid values: ${entries.joinToString()}")
                FLAC
            }
        }
    }
}

val File.losslessFormat: LosslessFormat? get() = LosslessFormat.of(toPath())
val File.isLossless: Boolean get() = losslessFormat != null
val Path.losslessFormat: LosslessFormat? get() = LosslessFormat.of(this)
val Path.isLossless: Boolean get() = losslessFormat != null
