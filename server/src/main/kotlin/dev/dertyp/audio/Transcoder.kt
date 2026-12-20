package dev.dertyp.audio

import dev.dertyp.StreamInfo
import dev.dertyp.config.toTranscodeConfig
import dev.dertyp.core.KeyedMutex
import dev.dertyp.core.deleteOnExitRecursive
import dev.dertyp.data.AudioFormat
import dev.dertyp.services.StorageCategory
import dev.dertyp.services.StorageService
import io.ktor.http.ContentType
import io.ktor.server.application.ApplicationEnvironment
import io.ktor.util.logging.KtorSimpleLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.bytedeco.ffmpeg.global.avcodec
import org.bytedeco.ffmpeg.global.avutil
import org.bytedeco.ffmpeg.global.avutil.AV_SAMPLE_FMT_S16
import org.bytedeco.javacv.FFmpegFrameGrabber
import org.bytedeco.javacv.FFmpegFrameRecorder
import org.bytedeco.javacv.FFmpegLogCallback
import org.bytedeco.javacv.FrameGrabber
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.FloatBuffer
import java.nio.file.Files
import java.nio.file.Paths
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.math.abs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalAtomicApi::class)
class Transcoder(private val storageService: StorageService) {
    private val logger = KtorSimpleLogger("Transcoder")

    init {
        FFmpegLogCallback.set()
    }

    val isTranscoderActive = AtomicBoolean(false)

    private val transcodeLocks = KeyedMutex<TranscodeKey>()

    suspend fun transcodeAudio(
        environment: ApplicationEnvironment,
        flacFile: File,
        targetKbps: Int,
        force: Boolean = true,
        audioFormat: AudioFormat = AudioFormat.OPUS,
    ): StreamInfo = withContext(Dispatchers.IO) {
        transcodeLocks.withLock(TranscodeKey(flacFile.absolutePath, targetKbps, audioFormat.name)) {
            if (!flacFile.exists()) {
                throw FileNotFoundException("Input file not found: ${flacFile.absolutePath}")
            }

            if (flacFile.isDirectory) {
                throw IOException("Input file is a directory: ${flacFile.absolutePath}")
            }

            if (flacFile.length() == 0L) {
                throw IOException("Input file is empty: ${flacFile.absolutePath}")
            }

            if (!flacFile.canRead()) {
                throw IOException("Input file is not readable: ${flacFile.absolutePath}")
            }

            val paths = environment.config.toTranscodeConfig()
            val tracksPath = paths.tracksPath
            val transcoderPath = paths.outputPath ?: ""

            val parent = if (tracksPath != null)
                flacFile.absoluteFile.parentFile.absolutePath.removePrefix(tracksPath)
            else flacFile.absoluteFile.parentFile.name

            val extension = if (audioFormat == AudioFormat.AAC) "m4a" else "ogg"
            val contentType = if (audioFormat == AudioFormat.AAC) ContentType.Audio.MP4 else ContentType.Audio.OGG

            val folder = if (audioFormat == AudioFormat.AAC) "${targetKbps}kbps_aac" else "${targetKbps}kbps"
            val fileName =
                Paths.get(
                    transcoderPath,
                    folder,
                    parent,
                    "${flacFile.nameWithoutExtension}.$extension"
                ).toFile()

            val transcodingFile = Files.createTempDirectory("transcoder_").toFile().apply {
                deleteOnExitRecursive()
            }.resolve("transcoding_${flacFile.nameWithoutExtension}.$extension")

            val tempFolder =
                if (fileName.isRooted) Paths.get("/").toFile()
                else Files.createTempDirectory("transcoder_").toFile().apply {
                    deleteOnExitRecursive()
                }
            val tempFile = tempFolder.resolve(fileName)

            if (tempFile.exists() && tempFile.length() > 0) {
                if (!force) {
                    return@withLock StreamInfo(
                        tempFile,
                        contentType,
                        tempFile.length(),
                        tempFile.name,
                    )
                }

                val flacDuration = FfmpegProbe.duration(flacFile)
                val tempDuration = FfmpegProbe.duration(tempFile)

                if (flacDuration != Duration.ZERO && tempDuration != Duration.ZERO && (flacDuration - tempDuration).absoluteValue < 1.seconds) {
                    return@withLock StreamInfo(
                        tempFile,
                        contentType,
                        tempFile.length(),
                        tempFile.name,
                    )
                }

                logger.info("Duration mismatch for ${tempFile.name}: flac=$flacDuration, temp=$tempDuration. Re-transcoding.")
                tempFile.delete()
            }

            tempFile.parentFile.mkdirs()
            tempFile.createNewFile()

            transcodingFile.parentFile.mkdirs()
            transcodingFile.createNewFile()

            try {
                avutil.av_log_set_level(avutil.AV_LOG_ERROR)

                val grabber = FFmpegFrameGrabber(flacFile.absolutePath).apply { start() }

                if (grabber.audioChannels <= 0) {
                    val fileSize = flacFile.length()
                    throw IllegalStateException("Invalid audio channels: ${grabber.audioChannels} for file ${flacFile.absolutePath} (Size: $fileSize bytes)")
                }

                val inputMetadata: Map<String, String> = grabber.metadata.toMap()

                val recorder =
                    FFmpegFrameRecorder(transcodingFile.absolutePath, grabber.audioChannels).apply {
                        imageWidth = 0
                        imageHeight = 0
                        videoCodec = avcodec.AV_CODEC_ID_NONE

                        if (audioFormat == AudioFormat.AAC) {
                            audioCodec = avcodec.AV_CODEC_ID_AAC
                            format = "mp4"
                            sampleFormat = avutil.AV_SAMPLE_FMT_FLTP
                        } else {
                            audioCodec = avcodec.AV_CODEC_ID_OPUS
                            format = "ogg"
                            sampleFormat = AV_SAMPLE_FMT_S16
                        }

                        sampleRate = closestSampleRate(grabber.sampleRate)
                        audioBitrate = targetKbps * 1000 * bitrateChannelFactor(grabber.audioChannels)

                        frameRate = 1.0

                        inputMetadata.forEach { (key, value) ->
                            setMetadata(key.lowercase(), value)
                        }

                        setOption("id3v2_version", "0")
                        if (audioFormat == AudioFormat.OPUS) {
                            setMetadata("encoder", "Lavc-Ogg-Opus")
                        }

                        try {
                            start()
                        } catch (e: Exception) {
                            logger.error("FFmpeg recorder failed to start for ${transcodingFile.absolutePath}. grabber.audioChannels=${grabber.audioChannels}, grabber.sampleRate=${grabber.sampleRate}, targetKbps=$targetKbps, format=$audioFormat")
                            throw e
                        }
                    }

                var frame = grabber.grabFrame(true, false, true, false)
                while (frame != null) {
                    recorder.record(frame)
                    frame = grabber.grabFrame(true, false, true, false)
                }

                recorder.stop()
                recorder.release()
                grabber.stop()
                grabber.release()

                transcodingFile.copyTo(tempFile, true)

                storageService.invalidate(StorageCategory.TOTAL)

                StreamInfo(
                    tempFile,
                    contentType,
                    tempFile.length(),
                    tempFile.name
                )
            } catch (e: Throwable) {
                tempFile.delete()
                if (e is FileNotFoundException || e is IOException) {
                    logger.error(e.message)
                } else {
                    logger.error("Transcoding failed for ${flacFile.absolutePath}: ${e.message}", e)
                }
                throw e
            } finally {
                transcodingFile.delete()
            }
        }
    }

    suspend fun transcodeClip(
        source: File,
        startMs: Long,
        durationMs: Long,
        targetKbps: Int = CLIP_KBPS,
    ): ByteArray = withContext(Dispatchers.IO) {
        if (!source.isFile) throw FileNotFoundException("Input file not found: ${source.absolutePath}")
        if (!source.canRead()) throw IOException("Input file is not readable: ${source.absolutePath}")
        require(durationMs > 0) { "Clip duration must be positive" }

        avutil.av_log_set_level(avutil.AV_LOG_ERROR)

        val workDir = Files.createTempDirectory("quiz_clip_").toFile().apply { deleteOnExitRecursive() }
        val workFile = workDir.resolve("clip.m4a")
        val grabber = FFmpegFrameGrabber(source.absolutePath)
        grabber.sampleMode = FrameGrabber.SampleMode.FLOAT
        try {
            grabber.start()
            val channels = grabber.audioChannels
            if (channels <= 0) {
                throw IllegalStateException("Invalid audio channels: $channels for file ${source.absolutePath}")
            }
            val inputRate = grabber.sampleRate
            if (startMs > 0) grabber.setTimestamp(startMs * 1000)

            val recorder = FFmpegFrameRecorder(workFile.absolutePath, minOf(channels, 2))
            try {
                recorder.imageWidth = 0
                recorder.imageHeight = 0
                recorder.videoCodec = avcodec.AV_CODEC_ID_NONE
                recorder.audioCodec = avcodec.AV_CODEC_ID_AAC
                recorder.format = "mp4"
                recorder.sampleFormat = avutil.AV_SAMPLE_FMT_FLTP
                recorder.sampleRate = aacSampleRate(inputRate)
                recorder.audioBitrate = targetKbps * 1000
                recorder.frameRate = 1.0
                recorder.setOption("movflags", "+faststart")
                recorder.start()

                val total = durationMs * inputRate / 1000
                val fadeIn = CLIP_FADE_IN_MS * inputRate / 1000
                val fadeOut = CLIP_FADE_OUT_MS * inputRate / 1000
                var written = 0L
                while (written < total) {
                    val frame = grabber.grabSamples() ?: break
                    val buffers = frame.samples?.map {
                        it as? FloatBuffer ?: throw IllegalStateException("Unexpected sample buffer ${it::class.simpleName}")
                    } ?: continue
                    if (buffers.isEmpty()) continue
                    val stride = if (buffers.size > 1) 1 else maxOf(frame.audioChannels, 1)
                    val available = (buffers[0].limit() - buffers[0].position()) / stride
                    val take = minOf(available.toLong(), total - written).toInt()
                    if (take <= 0) continue
                    for (i in 0 until take) {
                        val gain = fadeGain(written + i, total, fadeIn, fadeOut)
                        if (gain >= 1f) continue
                        buffers.forEach { buffer ->
                            val base = buffer.position() + i * stride
                            for (c in 0 until stride) buffer.put(base + c, buffer.get(base + c) * gain)
                        }
                    }
                    buffers.forEach { it.limit(it.position() + take * stride) }
                    recorder.record(frame)
                    written += take
                }
                recorder.stop()
            } finally {
                recorder.release()
            }
            workFile.readBytes()
        } finally {
            try {
                grabber.stop()
            } catch (_: Throwable) {
            }
            grabber.release()
            workFile.delete()
            workDir.delete()
        }
    }

    suspend fun convertLossless(input: File, output: File, target: LosslessFormat): Unit = withContext(Dispatchers.IO) {
        if (!input.exists()) throw FileNotFoundException("Input file not found: ${input.absolutePath}")
        if (input.isDirectory) throw IOException("Input file is a directory: ${input.absolutePath}")
        if (input.length() == 0L) throw IOException("Input file is empty: ${input.absolutePath}")

        avutil.av_log_set_level(avutil.AV_LOG_ERROR)

        val workDir = Files.createTempDirectory("lossless_").toFile().apply { deleteOnExitRecursive() }
        val workFile = workDir.resolve("converting_${input.nameWithoutExtension}.${target.extension}")

        val bitDepth = FFmpegFrameGrabber(input.absolutePath).use { probe ->
            probe.sampleMode = FrameGrabber.SampleMode.RAW
            probe.start()
            FfmpegProbe.sourceBitDepth(probe)
        }

        val grabber = FFmpegFrameGrabber(input.absolutePath)
        grabber.sampleMode = if (bitDepth > 16) FrameGrabber.SampleMode.FLOAT else FrameGrabber.SampleMode.SHORT
        try {
            grabber.start()
            if (grabber.audioChannels <= 0) {
                throw IllegalStateException("Invalid audio channels: ${grabber.audioChannels} for file ${input.absolutePath}")
            }

            val inputMetadata: Map<String, String> = grabber.metadata.toMap()

            val recorder = FFmpegFrameRecorder(workFile.absolutePath, grabber.audioChannels)
            try {
                recorder.imageWidth = 0
                recorder.imageHeight = 0
                recorder.videoCodec = avcodec.AV_CODEC_ID_NONE
                recorder.format = target.ffmpegFormat
                recorder.audioCodec = losslessCodec(target, bitDepth)
                recorder.sampleFormat = losslessSampleFormat(target, bitDepth)
                recorder.sampleRate = grabber.sampleRate
                recorder.frameRate = 1.0
                if (target == LosslessFormat.ALAC) recorder.setOption("movflags", "+faststart")
                inputMetadata.forEach { (key, value) -> recorder.setMetadata(key.lowercase(), value) }
                recorder.start()

                var frame = grabber.grabFrame(true, false, true, false)
                while (frame != null) {
                    recorder.record(frame)
                    frame = grabber.grabFrame(true, false, true, false)
                }
                recorder.stop()
            } finally {
                recorder.release()
            }

            try {
                AudioTagCopier.copyTagsAndArtwork(input, workFile)
            } catch (e: Exception) {
                logger.warn("Copying tags from ${input.absolutePath} to the $target rendition failed: ${e.message}")
            }

            output.parentFile?.mkdirs()
            workFile.copyTo(output, overwrite = true)
        } catch (e: Throwable) {
            output.delete()
            logger.error("Lossless conversion to $target failed for ${input.absolutePath}: ${e.message}", e)
            throw e
        } finally {
            try {
                grabber.stop()
            } catch (_: Throwable) {
            }
            grabber.release()
            workFile.delete()
            workDir.delete()
        }
    }

    suspend fun losslessFlacFallback(environment: ApplicationEnvironment, source: File): StreamInfo =
        withContext(Dispatchers.IO) {
            transcodeLocks.withLock(TranscodeKey(source.absolutePath, 0, LOSSLESS_FLAC_FOLDER)) {
                if (!source.exists()) throw FileNotFoundException("Input file not found: ${source.absolutePath}")
                if (source.isDirectory) throw IOException("Input file is a directory: ${source.absolutePath}")
                if (source.length() == 0L) throw IOException("Input file is empty: ${source.absolutePath}")

                val target = LosslessFormat.FLAC
                val cacheFile = cacheFileFor(environment, source, LOSSLESS_FLAC_FOLDER, target.extension)
                val info = { StreamInfo(cacheFile, target.contentType, cacheFile.length(), cacheFile.name) }

                if (cacheFile.exists() && cacheFile.length() > 0) {
                    if (isCacheValid(source, cacheFile)) return@withLock info()
                    cacheFile.delete()
                }

                convertLossless(source, cacheFile, target)
                storageService.invalidate(StorageCategory.TOTAL)
                info()
            }
        }

    suspend fun remuxToAdts(input: File, output: File): Unit = withContext(Dispatchers.IO) {
        val grabber = FFmpegFrameGrabber(input.absolutePath)
        try {
            grabber.start()
            val recorder = FFmpegFrameRecorder(output.absolutePath, grabber.audioChannels)
            try {
                recorder.format = "adts"
                recorder.sampleRate = grabber.sampleRate
                recorder.start(grabber.formatContext)
                var packet = grabber.grabPacket()
                while (packet != null) {
                    recorder.recordPacket(packet)
                    packet = grabber.grabPacket()
                }
                recorder.stop()
            } finally {
                recorder.release()
            }
        } catch (e: Throwable) {
            output.delete()
            throw e
        } finally {
            grabber.stop()
            grabber.release()
        }
    }

    private fun cacheFileFor(
        environment: ApplicationEnvironment,
        source: File,
        folder: String,
        extension: String
    ): File {
        val paths = environment.config.toTranscodeConfig()
        val tracksPath = paths.tracksPath
        val transcoderPath = paths.outputPath ?: ""
        val parent = if (tracksPath != null)
            source.absoluteFile.parentFile.absolutePath.removePrefix(tracksPath)
        else source.absoluteFile.parentFile.name
        return Paths.get(transcoderPath, folder, parent, "${source.nameWithoutExtension}.$extension").toFile()
    }

    private fun isCacheValid(source: File, cached: File): Boolean {
        val sourceDuration = FfmpegProbe.duration(source)
        val cachedDuration = FfmpegProbe.duration(cached)
        if (sourceDuration != Duration.ZERO && cachedDuration != Duration.ZERO &&
            (sourceDuration - cachedDuration).absoluteValue < 1.seconds
        ) return true
        logger.info("Duration mismatch for ${cached.name}: source=$sourceDuration, cached=$cachedDuration. Re-transcoding.")
        return false
    }

    private data class TranscodeKey(val path: String, val kbps: Int, val variant: String)

    companion object {
        private const val LOSSLESS_FLAC_FOLDER = "lossless_flac"
        const val CLIP_KBPS = 192
        const val CLIP_CONTAINER_BYTES = 4096L
        const val CLIP_FADE_IN_MS = 300L
        const val CLIP_FADE_OUT_MS = 600L
        private val AAC_SAMPLE_RATES = setOf(16000, 22050, 24000, 32000, 44100, 48000)

        internal fun aacSampleRate(rate: Int): Int = when {
            rate in AAC_SAMPLE_RATES -> rate
            rate % 44100 == 0 -> 44100
            else -> 48000
        }

        internal fun fadeGain(index: Long, total: Long, fadeIn: Long, fadeOut: Long): Float {
            val gainIn = if (fadeIn > 0) index.toFloat() / fadeIn else 1f
            val gainOut = if (fadeOut > 0) (total - index).toFloat() / fadeOut else 1f
            return minOf(1f, gainIn, gainOut).coerceAtLeast(0f)
        }

        internal fun closestSampleRate(rate: Int): Int {
            val supported = listOf(8000, 12000, 16000, 24000, 48000)

            return supported.minByOrNull { abs(it - rate) } ?: supported.first()
        }

        internal fun bitrateChannelFactor(channels: Int): Int = maxOf(1, (channels + 1) / 2)

        internal fun losslessCodec(target: LosslessFormat, bitDepth: Int): Int {
            val highRes = bitDepth > 16
            return when (target) {
                LosslessFormat.FLAC -> avcodec.AV_CODEC_ID_FLAC
                LosslessFormat.WAV -> if (highRes) avcodec.AV_CODEC_ID_PCM_S24LE else avcodec.AV_CODEC_ID_PCM_S16LE
                LosslessFormat.AIFF -> if (highRes) avcodec.AV_CODEC_ID_PCM_S24BE else avcodec.AV_CODEC_ID_PCM_S16BE
                LosslessFormat.ALAC -> avcodec.AV_CODEC_ID_ALAC
            }
        }

        internal fun losslessSampleFormat(target: LosslessFormat, bitDepth: Int): Int {
            val highRes = bitDepth > 16
            return when (target) {
                LosslessFormat.ALAC -> if (highRes) avutil.AV_SAMPLE_FMT_S32P else avutil.AV_SAMPLE_FMT_S16P
                else -> if (highRes) avutil.AV_SAMPLE_FMT_S32 else AV_SAMPLE_FMT_S16
            }
        }
    }
}
