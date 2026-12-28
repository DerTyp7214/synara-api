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

open class LossyDownloadConverter(private val audioConfig: AudioConfig) : KoinComponent {
    private val logger = KtorSimpleLogger("LossyDownloadConverter")
    private val transcoder by inject<Transcoder>()

    open suspend fun convert(source: Path, onLiveOutput: suspend (String) -> Unit): Path? {
        val target = audioConfig.losslessFormat
        val lossless = source.resolveSibling(source.nameWithoutExtension + "." + target.extension)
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
        val EXTENSIONS: Set<String> = setOf("m4a", "mp4", "aac", "mp3", "ogg", "oga", "opus")
    }
}
