package dev.dertyp.services

import dev.dertyp.Indexer
import dev.dertyp.audio.AudioConfig
import dev.dertyp.audio.LosslessFormat
import dev.dertyp.audio.Transcoder
import dev.dertyp.data.CustomMetadata
import dev.dertyp.plugins.setCoverImage
import dev.dertyp.plugins.setExplicit
import dev.dertyp.plugins.setOriginalUrl
import dev.dertyp.utils.LogParam
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.bytedeco.javacv.FFmpegFrameGrabber
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import org.jaudiotagger.tag.Tag
import org.koin.core.component.inject
import java.io.File
import java.util.*

class CustomAudioRpcService(
    private val customAudioService: CustomAudioService
) : ICustomAudioService {
    override suspend fun uploadCustomAudio(
        @LogParam("size") fileData: ByteArray,
        fileName: String,
        metadata: CustomMetadata?
    ): UUID? {
        return customAudioService.uploadCustomAudio(fileData, fileName, metadata)
    }
}

class CustomAudioService(
    private val indexer: Indexer,
    private val storageService: StorageService,
    private val audioConfig: AudioConfig = AudioConfig(),
) : Service() {
    private val transcoder by inject<Transcoder>()

    init {
        File(storageService.customAudioPath).mkdirs()
    }

    suspend fun uploadCustomAudio(
        fileData: ByteArray,
        fileName: String,
        metadata: CustomMetadata?
    ): UUID? = withContext(Dispatchers.IO) {
        logger.info("Starting custom audio upload for file: $fileName (${fileData.size} bytes)")
        val tempFile = createUploadTempFile(fileName)
        try {
            tempFile.writeBytes(fileData)
            importCustomAudio(tempFile, metadata)
        } finally {
            tempFile.delete()
        }
    }

    suspend fun receiveUpload(source: ByteReadChannel, fileName: String, maxBytes: Long): File =
        withContext(Dispatchers.IO) {
            logger.info("Receiving streamed custom audio upload for file: $fileName")
            val tempFile = createUploadTempFile(fileName)
            try {
                val buffer = ByteArray(UPLOAD_BUFFER_BYTES)
                var total = 0L
                tempFile.outputStream().buffered().use { out ->
                    while (true) {
                        val read = source.readAvailable(buffer, 0, buffer.size)
                        if (read == -1) break
                        total += read
                        if (total > maxBytes) throw CustomAudioTooLargeException(maxBytes)
                        out.write(buffer, 0, read)
                    }
                }
                logger.info("Received $total bytes for $fileName")
                tempFile
            } catch (e: Throwable) {
                tempFile.delete()
                throw e
            }
        }

    private fun createUploadTempFile(fileName: String): File {
        val extension = fileName.substringAfterLast('/').substringAfterLast('.', "")
            .filter { it.isLetterOrDigit() }
            .take(MAX_TEMP_EXTENSION_LENGTH)
        return File.createTempFile("upload-", if (extension.isEmpty()) null else ".$extension")
    }

    suspend fun importCustomAudio(
        sourceFile: File,
        metadata: CustomMetadata?
    ): UUID? = withContext(Dispatchers.IO) {
        val uuid = UUID.randomUUID()

        File(storageService.customAudioPath).mkdirs()

        val targetFormat = audioConfig.losslessFormat
        val targetFile = File(storageService.customAudioPath, "$uuid.${targetFormat.extension}")
        logger.info("Target file path: ${targetFile.absolutePath}")

        try {
            val sourceFormat = detectLosslessFormat(sourceFile)
            if (sourceFormat != targetFormat) {
                logger.info("File is ${sourceFormat ?: "not lossless"}, converting to $targetFormat...")
                transcoder.convertLossless(sourceFile, targetFile, targetFormat)
                logger.info("Conversion successful.")
            } else {
                logger.info("File is already $targetFormat, copying...")
                sourceFile.copyTo(targetFile, overwrite = true)
                logger.info("Copy successful.")
            }

            if (metadata != null) {
                writeMetadata(targetFile, metadata)
            }

            storageService.invalidate(StorageCategory.TOTAL)

            logger.info("Queueing file for indexing...")
            indexer.queue(
                songPaths = listOf(targetFile.toPath()),
                playlistPaths = emptyList(),
                stdout = { logger.info(it) }
            ).await()

            return@withContext uuid
        } catch (e: CancellationException) {
            targetFile.delete()
            throw e
        } catch (e: Exception) {
            logger.error("Failed to process custom audio upload", e)
            targetFile.delete()
            return@withContext null
        }
    }

    private fun writeMetadata(targetFile: File, metadata: CustomMetadata) {
        logger.info("Writing metadata...")
        try {
            val audioFile = AudioFileIO.read(targetFile)
            val tag = audioFile.tagOrCreateAndSetDefault

            metadata.title?.let { tag.setField(FieldKey.TITLE, it) }
            metadata.artists?.let { tag.replaceAll(FieldKey.ARTIST, FieldKey.ARTISTS, it) }
            metadata.albumArtists?.let { tag.replaceAll(FieldKey.ALBUM_ARTIST, FieldKey.ALBUM_ARTISTS, it) }
            metadata.album?.let { tag.setField(FieldKey.ALBUM, it) }
            (metadata.releaseDate ?: metadata.year)?.let { tag.setField(FieldKey.YEAR, it) }
            metadata.genre?.let { tag.setField(FieldKey.GENRE, it) }
            metadata.trackNumber?.let { tag.setField(FieldKey.TRACK, it.toString()) }
            metadata.trackTotal?.let { tag.setField(FieldKey.TRACK_TOTAL, it.toString()) }
            metadata.discNumber?.let { tag.setField(FieldKey.DISC_NO, it.toString()) }
            metadata.discTotal?.let { tag.setField(FieldKey.DISC_TOTAL, it.toString()) }
            metadata.isrc?.let { tag.setField(FieldKey.ISRC, it) }
            metadata.barcode?.let { tag.setField(FieldKey.BARCODE, it) }
            metadata.musicBrainzRecordingId?.let { tag.setField(FieldKey.MUSICBRAINZ_TRACK_ID, it) }
            metadata.musicBrainzReleaseId?.let { tag.setField(FieldKey.MUSICBRAINZ_RELEASEID, it) }
            metadata.musicBrainzReleaseGroupId?.let { tag.setField(FieldKey.MUSICBRAINZ_RELEASE_GROUP_ID, it) }
            metadata.sourceUrl?.let { audioFile.setOriginalUrl(it) }
            metadata.explicit?.let { audioFile.setExplicit(it) }
            metadata.coverData?.let {
                logger.info("Writing cover art (${it.size} bytes)...")
                audioFile.setCoverImage(it)
            }

            audioFile.commit()
            logger.info("Metadata written successfully.")
        } catch (e: Exception) {
            logger.error("Failed to write metadata: ${e.message}", e)
        }
    }

    private fun Tag.replaceAll(single: FieldKey, multiple: FieldKey, values: List<String>) {
        deleteField(single)
        try {
            deleteField(multiple)
        } catch (e: Exception) {
            logger.warn("Could not clear $multiple: ${e.message}")
        }
        values.forEach { addField(single, it) }
    }

    private fun detectLosslessFormat(file: File): LosslessFormat? {
        return try {
            val grabber = FFmpegFrameGrabber(file)
            grabber.start()
            val format = LosslessFormat.fromFfmpegFormat(grabber.format, grabber.audioCodec)
            grabber.stop()
            grabber.release()
            format
        } catch (e: Exception) {
            logger.warn("Failed to detect audio format: ${e.message}")
            null
        }
    }

    companion object {
        private const val UPLOAD_BUFFER_BYTES = 256 * 1024
        private const val MAX_TEMP_EXTENSION_LENGTH = 16
    }
}

class CustomAudioTooLargeException(val maxBytes: Long) : IllegalArgumentException("The upload is larger than $maxBytes bytes")
