package dev.dertyp.audio

import io.ktor.util.logging.KtorSimpleLogger
import kotlinx.coroutines.CancellationException
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.absolutePathString
import kotlin.io.path.deleteIfExists
import kotlin.io.path.name
import kotlin.io.path.nameWithoutExtension

/**
 * Converts lossy downloads (e.g. AAC when a provider offers no lossless stream) to the configured lossless
 * format so the indexer, which only takes lossless files, picks them up. The lossy original is removed once
 * the conversion succeeded; Dolby Atmos downloads are handled by [AtmosProcessor] instead.
 */
open class LossyDownloadConverter(private val audioConfig: AudioConfig) : KoinComponent {
    private val logger = KtorSimpleLogger("LossyDownloadConverter")
    private val transcoder by inject<Transcoder>()

    /**
     * Converts [source] next to itself and deletes it afterwards. Returns the lossless file, or null when the
     * conversion failed; the source is kept then and the failure is reported through [onLiveOutput].
     */
    open suspend fun convert(source: Path, onLiveOutput: suspend (String) -> Unit): Path? {
        val target = audioConfig.losslessFormat
        val lossless = source.resolveSibling(source.nameWithoutExtension + "." + target.extension)
        // Staged under a separate name: with ALAC as target an AAC .m4a source has the same path as its output.
        val staging = source.resolveSibling(".${source.nameWithoutExtension}.converting.${target.extension}")
        return try {
            transcoder.convertLossless(source.toFile(), staging.toFile(), target)
            Files.move(staging, lossless, StandardCopyOption.REPLACE_EXISTING)
            if (lossless != source) source.deleteIfExists()
            onLiveOutput("Transcoded ${source.name} -> ${lossless.name}")
            lossless
        } catch (e: CancellationException) {
            staging.deleteIfExists()
            throw e
        } catch (e: Exception) {
            staging.deleteIfExists()
            logger.error("Lossless conversion failed for ${source.absolutePathString()}", e)
            onLiveOutput("Transcoding ${source.name} to ${target.extension} failed, the file is not indexed: ${e.message}")
            null
        }
    }

    companion object {
        /** Lossy formats downloaders can produce (AAC in mp4/m4a/adts, MP3, Vorbis/Opus in Ogg). */
        val EXTENSIONS: Set<String> = setOf("m4a", "mp4", "aac", "mp3", "ogg", "oga", "opus")
    }
}
