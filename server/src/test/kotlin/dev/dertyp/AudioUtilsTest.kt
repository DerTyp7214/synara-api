package dev.dertyp

import dev.dertyp.audio.LosslessFormat
import dev.dertyp.audio.TranscodedSongRepository
import dev.dertyp.audio.Transcoder
import dev.dertyp.data.AudioFormat
import dev.dertyp.data.TranscodedVersion
import dev.dertyp.db.*
import dev.dertyp.services.StorageService
import io.ktor.server.application.ApplicationEnvironment
import io.ktor.server.config.MapApplicationConfig
import io.mockk.*
import kotlinx.coroutines.runBlocking
import org.bytedeco.ffmpeg.global.avutil
import org.bytedeco.javacv.FFmpegFrameGrabber
import org.bytedeco.javacv.FFmpegFrameRecorder
import org.bytedeco.javacv.Frame
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.koin.core.context.stopKoin
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.Path
import java.util.UUID

class AudioUtilsTest {

    private lateinit var database: Database
    private val transcoder = Transcoder(mockk<StorageService>(relaxed = true))
    private val transcodedSongRepository = TranscodedSongRepository()

    fun setupDb(dialect: DbDialect) {
        database = TestDatabase.connect(
            dialect, "audioutils_test",
            ArtistTable, AlbumTable, SongTable, SongVariantTable, TranscodedSongTable, ImageTable
        )
    }

    @AfterEach
    fun tearDown() {
        if (::database.isInitialized) {
            TestDatabase.cleanUp()
        }
        stopKoin()
        unmockkAll()
    }

    @ParameterizedTest
    @CsvSource(
        "44100, 48000",
        "48000, 48000",
        "22050, 24000",
        "8000, 8000",
        "11025, 12000",
        "16000, 16000",
        "96000, 48000",
        "192000, 48000"
    )
    fun `closestSampleRate should return nearest supported rate`(input: Int, expected: Int) {
        val result = Transcoder.closestSampleRate(input)
        assertEquals(expected, result)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `getSongsWithTranscodingInfo should return songs with their transcoded bitrates`(dialect: DbDialect) =
        runBlocking {
            setupDb(dialect)

            val songId = UUID.randomUUID()
            transaction(database) {
                val albumId = AlbumTable.insert { it[name] = "Album" }[AlbumTable.id]
                SongTable.insert {
                    it[id] = songId
                    it[title] = "Song"
                    it[this.albumId] = albumId
                    it[filePath] = "path.flac"
                }
                TranscodedSongTable.insert {
                    it[this.songId] = songId
                    it[bitrate] = 128
                    it[path] = "path_128.ogg"
                }
                TranscodedSongTable.insert {
                    it[this.songId] = songId
                    it[bitrate] = 192
                    it[path] = "path_192.ogg"
                }
            }

            val songs = transcodedSongRepository.getSongsWithTranscodingInfo()
            assertEquals(1, songs.size)
            assertEquals(
                listOf(TranscodedVersion(128, AudioFormat.OPUS), TranscodedVersion(192, AudioFormat.OPUS)),
                songs[0].transcodedTo.sortedBy { it.bitrate }
            )
        }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `getSongsWithTranscodingInfo reports alac as codec for m4a songs and the format otherwise`(dialect: DbDialect): Unit =
        runBlocking {
            setupDb(dialect)

            val alacId = UUID.randomUUID()
            val flacId = UUID.randomUUID()
            transaction(database) {
                val albumId = AlbumTable.insert { it[name] = "Album" }[AlbumTable.id]
                SongTable.insert {
                    it[id] = alacId
                    it[title] = "Alac"
                    it[this.albumId] = albumId
                    it[filePath] = "alac.m4a"
                    it[format] = "m4a"
                }
                SongTable.insert {
                    it[id] = flacId
                    it[title] = "Flac"
                    it[this.albumId] = albumId
                    it[filePath] = "flac.flac"
                    it[format] = "flac"
                }
            }

            val codecs = transcodedSongRepository.getSongsWithTranscodingInfo().associate { it.id to it.audio?.codec }
            assertEquals(mapOf(alacId to "alac", flacId to "flac"), codecs)
        }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `insertTranscodedSong should add record to DB`(dialect: DbDialect) = runBlocking {
        setupDb(dialect)
        val songId = UUID.randomUUID()
        transaction(database) {
            val albumId = AlbumTable.insert { it[name] = "Album" }[AlbumTable.id]
            SongTable.insert {
                it[id] = songId
                it[title] = "Song"
                it[this.albumId] = albumId
                it[filePath] = "path.flac"
            }
        }

        transcodedSongRepository.insertTranscodedSong(songId, File("transcoded.ogg"), 320)

        val songs = transcodedSongRepository.getSongsWithTranscodingInfo()
        assertEquals(1, songs.size)
        assertEquals(listOf(TranscodedVersion(320, AudioFormat.OPUS)), songs[0].transcodedTo)
    }

    @Test
    fun `transcodeAudio should create ogg file`(@TempDir tempDir: Path) = runBlocking {
        val flacFile = tempDir.resolve("test.flac").toFile().apply { writeText("fake flac content") }
        val environment = mockk<ApplicationEnvironment>()
        val config = MapApplicationConfig(
            "audio.tracks" to tempDir.toString(),
            "audio.transcode" to tempDir.resolve("transcode").toString()
        )
        every { environment.config } returns config

        mockkConstructor(FFmpegFrameGrabber::class)
        every { anyConstructed<FFmpegFrameGrabber>().start() } just Runs
        every { anyConstructed<FFmpegFrameGrabber>().stop() } just Runs
        every { anyConstructed<FFmpegFrameGrabber>().release() } just Runs
        every { anyConstructed<FFmpegFrameGrabber>().audioChannels } returns 2
        every { anyConstructed<FFmpegFrameGrabber>().metadata } returns HashMap<String, String>()
        every { anyConstructed<FFmpegFrameGrabber>().sampleRate } returns 44100
        every { anyConstructed<FFmpegFrameGrabber>().lengthInTime } returns 1000000

        val mockFrame = mockk<Frame>(relaxed = true)
        every { anyConstructed<FFmpegFrameGrabber>().grabFrame(any(), any(), any(), any()) } returnsMany listOf(
            mockFrame,
            null
        )

        mockkConstructor(FFmpegFrameRecorder::class)
        every { anyConstructed<FFmpegFrameRecorder>().start() } just Runs
        every { anyConstructed<FFmpegFrameRecorder>().stop() } just Runs
        every { anyConstructed<FFmpegFrameRecorder>().release() } just Runs
        every { anyConstructed<FFmpegFrameRecorder>().record(any<Frame>()) } just Runs

        every { anyConstructed<FFmpegFrameRecorder>().setImageWidth(any()) } just Runs
        every { anyConstructed<FFmpegFrameRecorder>().setImageHeight(any()) } just Runs
        every { anyConstructed<FFmpegFrameRecorder>().setVideoCodec(any()) } just Runs
        every { anyConstructed<FFmpegFrameRecorder>().setAudioCodec(any()) } just Runs
        every { anyConstructed<FFmpegFrameRecorder>().setFormat(any()) } just Runs
        every { anyConstructed<FFmpegFrameRecorder>().setSampleRate(any()) } just Runs
        every { anyConstructed<FFmpegFrameRecorder>().setAudioBitrate(any()) } just Runs
        every { anyConstructed<FFmpegFrameRecorder>().setSampleFormat(any()) } just Runs
        every { anyConstructed<FFmpegFrameRecorder>().setFrameRate(any()) } just Runs
        every { anyConstructed<FFmpegFrameRecorder>().setMetadata(any(), any()) } just Runs
        every { anyConstructed<FFmpegFrameRecorder>().setOption(any(), any()) } just Runs

        val streamInfo = transcoder.transcodeAudio(environment, flacFile, 128)

        assertTrue(streamInfo.file.exists())
        assertEquals("test.ogg", streamInfo.file.name)

        verify { anyConstructed<FFmpegFrameRecorder>().record(any<Frame>()) }
    }

    @Test
    fun `transcodeAudio should create aac file`(@TempDir tempDir: Path) = runBlocking {
        val flacFile = tempDir.resolve("test.flac").toFile().apply { writeText("fake flac content") }
        val environment = mockk<ApplicationEnvironment>()
        val config = MapApplicationConfig(
            "audio.tracks" to tempDir.toString(),
            "audio.transcode" to tempDir.resolve("transcode").toString()
        )
        every { environment.config } returns config

        mockkConstructor(FFmpegFrameGrabber::class)
        every { anyConstructed<FFmpegFrameGrabber>().start() } just Runs
        every { anyConstructed<FFmpegFrameGrabber>().stop() } just Runs
        every { anyConstructed<FFmpegFrameGrabber>().release() } just Runs
        every { anyConstructed<FFmpegFrameGrabber>().audioChannels } returns 2
        every { anyConstructed<FFmpegFrameGrabber>().metadata } returns HashMap<String, String>()
        every { anyConstructed<FFmpegFrameGrabber>().sampleRate } returns 44100
        every { anyConstructed<FFmpegFrameGrabber>().lengthInTime } returns 1000000

        val mockFrame = mockk<Frame>(relaxed = true)
        every { anyConstructed<FFmpegFrameGrabber>().grabFrame(any(), any(), any(), any()) } returnsMany listOf(
            mockFrame,
            null
        )

        mockkConstructor(FFmpegFrameRecorder::class)
        every { anyConstructed<FFmpegFrameRecorder>().start() } just Runs
        every { anyConstructed<FFmpegFrameRecorder>().stop() } just Runs
        every { anyConstructed<FFmpegFrameRecorder>().release() } just Runs
        every { anyConstructed<FFmpegFrameRecorder>().record(any<Frame>()) } just Runs

        every { anyConstructed<FFmpegFrameRecorder>().setImageWidth(any()) } just Runs
        every { anyConstructed<FFmpegFrameRecorder>().setImageHeight(any()) } just Runs
        every { anyConstructed<FFmpegFrameRecorder>().setVideoCodec(any()) } just Runs
        every { anyConstructed<FFmpegFrameRecorder>().setAudioCodec(any()) } just Runs
        every { anyConstructed<FFmpegFrameRecorder>().setFormat(any()) } just Runs
        every { anyConstructed<FFmpegFrameRecorder>().setSampleRate(any()) } just Runs
        every { anyConstructed<FFmpegFrameRecorder>().setAudioBitrate(any()) } just Runs
        every { anyConstructed<FFmpegFrameRecorder>().setSampleFormat(any()) } just Runs
        every { anyConstructed<FFmpegFrameRecorder>().setFrameRate(any()) } just Runs
        every { anyConstructed<FFmpegFrameRecorder>().setMetadata(any(), any()) } just Runs
        every { anyConstructed<FFmpegFrameRecorder>().setOption(any(), any()) } just Runs

        val streamInfo = transcoder.transcodeAudio(environment, flacFile, 128, audioFormat = AudioFormat.AAC)

        assertTrue(streamInfo.file.exists())
        assertEquals("test.m4a", streamInfo.file.name)

        verify { anyConstructed<FFmpegFrameRecorder>().record(any<Frame>()) }
    }

    @Test
    fun `transcodeAudio should throw FileNotFoundException when file does not exist`() {
        runBlocking {
            val environment = mockk<ApplicationEnvironment>(relaxed = true)
            val nonExistentFile = File("non_existent_file.flac")

            assertThrows<FileNotFoundException> {
                transcoder.transcodeAudio(environment, nonExistentFile, 128)
            }
        }
    }

    @Test
    fun `transcodeAudio should throw IOException when file is empty`(@TempDir tempDir: Path) {
        runBlocking {
            val emptyFile = tempDir.resolve("empty.flac").toFile().apply { createNewFile() }
            val environment = mockk<ApplicationEnvironment>(relaxed = true)

            assertThrows<IOException> {
                transcoder.transcodeAudio(environment, emptyFile, 128)
            }
        }
    }

    @Test
    fun `transcodeAudio should throw IOException when file is a directory`(@TempDir tempDir: Path) {
        runBlocking {
            val directory = tempDir.resolve("dir").toFile().apply { mkdir() }
            val environment = mockk<ApplicationEnvironment>(relaxed = true)

            assertThrows<IOException> {
                transcoder.transcodeAudio(environment, directory, 128)
            }
        }
    }

    @Test
    fun `remuxToAdts produces adts framed aac from an m4a`(@TempDir tempDir: Path) {
        runBlocking {
            val m4a = tempDir.resolve("test.m4a").toFile()
            val recorder = FFmpegFrameRecorder(m4a.absolutePath, 1).apply {
                audioCodec = org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_AAC
                format = "mp4"
                sampleFormat = org.bytedeco.ffmpeg.global.avutil.AV_SAMPLE_FMT_FLTP
                sampleRate = 48000
                audioBitrate = 128_000
                start()
            }
            val silence = java.nio.ShortBuffer.allocate(4800)
            repeat(10) { recorder.recordSamples(48000, 1, silence.rewind()) }
            recorder.stop()
            recorder.release()
            assertTrue(m4a.length() > 0)

            val adts = tempDir.resolve("test.aac").toFile()
            transcoder.remuxToAdts(m4a, adts)

            val bytes = adts.readBytes()
            assertTrue(bytes.size > 100)
            assertEquals(0xFF, bytes[0].toInt() and 0xFF)
            assertEquals(0xF0, bytes[1].toInt() and 0xF0)

            val grabber = FFmpegFrameGrabber(adts.absolutePath).apply { start() }
            assertEquals(1, grabber.audioChannels)
            assertEquals(48000, grabber.sampleRate)
            grabber.stop()
            grabber.release()
        }
    }

    private fun writeSilentWav(file: File, sampleRate: Int = 44100, channels: Int = 2, seconds: Int = 1) {
        val recorder = FFmpegFrameRecorder(file.absolutePath, channels).apply {
            audioCodec = org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_PCM_S16LE
            format = "wav"
            sampleFormat = org.bytedeco.ffmpeg.global.avutil.AV_SAMPLE_FMT_S16
            this.sampleRate = sampleRate
            start()
        }
        val silence = java.nio.ShortBuffer.allocate(sampleRate / 10 * channels)
        repeat(10 * seconds) { recorder.recordSamples(sampleRate, channels, silence.rewind()) }
        recorder.stop()
        recorder.release()
        assertTrue(file.length() > 0)
    }

    @ParameterizedTest
    @EnumSource(LosslessFormat::class)
    fun `convertLossless keeps sample rate and writes the requested container`(
        target: LosslessFormat,
        @TempDir tempDir: Path
    ) {
        runBlocking {
            val source = tempDir.resolve("source.wav").toFile()
            writeSilentWav(source, sampleRate = 44100)

            val output = tempDir.resolve("out.${target.extension}").toFile()
            transcoder.convertLossless(source, output, target)

            assertTrue(output.length() > 0)
            val grabber = FFmpegFrameGrabber(output.absolutePath).apply { start() }
            assertEquals(target, LosslessFormat.fromFfmpegFormat(grabber.format, grabber.audioCodec))
            assertEquals(44100, grabber.sampleRate)
            assertEquals(2, grabber.audioChannels)
            val expectedCodec = when (target) {
                LosslessFormat.FLAC -> org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_FLAC
                LosslessFormat.WAV -> org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_PCM_S16LE
                LosslessFormat.AIFF -> org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_PCM_S16BE
                LosslessFormat.ALAC -> org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_ALAC
            }
            assertEquals(expectedCodec, grabber.audioCodec)
            grabber.stop()
            grabber.release()
        }
    }

    @Test
    fun `convertLossless deletes the output on failure`(@TempDir tempDir: Path) {
        runBlocking {
            val bogus = tempDir.resolve("bogus.wav").toFile().apply { writeText("not audio") }
            val output = tempDir.resolve("out.flac").toFile()
            assertThrows<Exception> { transcoder.convertLossless(bogus, output, LosslessFormat.FLAC) }
            assertTrue(!output.exists())
        }
    }

    @Test
    fun `losslessFlacFallback caches a flac rendition under lossless_flac`(@TempDir tempDir: Path) {
        runBlocking {
            val tracks = tempDir.resolve("tracks/Album").toFile().apply { mkdirs() }
            val source = tracks.resolve("song.wav")
            writeSilentWav(source)

            val environment = mockk<ApplicationEnvironment>()
            every { environment.config } returns MapApplicationConfig(
                "audio.tracks" to tempDir.resolve("tracks").toString(),
                "audio.transcode" to tempDir.resolve("transcode").toString()
            )

            val first = transcoder.losslessFlacFallback(environment, source)
            assertEquals("song.flac", first.fileName)
            assertEquals(LosslessFormat.FLAC.contentType, first.contentType)
            assertTrue(first.file.absolutePath.contains("${File.separator}lossless_flac${File.separator}"))
            assertTrue(first.file.length() > 0)
            assertEquals(first.file.length(), first.contentLength)

            val modified = first.file.lastModified()
            Thread.sleep(20)
            val second = transcoder.losslessFlacFallback(environment, source)
            assertEquals(first.file, second.file)
            assertEquals(modified, second.file.lastModified())
        }
    }

    @Test
    fun `losslessCodec picks bit depth specific pcm codecs`() {
        assertEquals(
            org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_PCM_S16LE,
            Transcoder.losslessCodec(LosslessFormat.WAV, 16)
        )
        assertEquals(
            org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_PCM_S24LE,
            Transcoder.losslessCodec(LosslessFormat.WAV, 24)
        )
        assertEquals(
            org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_PCM_S16BE,
            Transcoder.losslessCodec(LosslessFormat.AIFF, 16)
        )
        assertEquals(
            org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_PCM_S24BE,
            Transcoder.losslessCodec(LosslessFormat.AIFF, 24)
        )
        assertEquals(
            org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_FLAC,
            Transcoder.losslessCodec(LosslessFormat.FLAC, 24)
        )
        assertEquals(
            org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_ALAC,
            Transcoder.losslessCodec(LosslessFormat.ALAC, 16)
        )
        assertEquals(
            org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_ALAC,
            Transcoder.losslessCodec(LosslessFormat.ALAC, 24)
        )
    }

    @Test
    fun `losslessSampleFormat uses planar formats for alac`() {
        assertEquals(avutil.AV_SAMPLE_FMT_S16P, Transcoder.losslessSampleFormat(LosslessFormat.ALAC, 16))
        assertEquals(avutil.AV_SAMPLE_FMT_S32P, Transcoder.losslessSampleFormat(LosslessFormat.ALAC, 24))
        assertEquals(avutil.AV_SAMPLE_FMT_S16, Transcoder.losslessSampleFormat(LosslessFormat.FLAC, 16))
        assertEquals(avutil.AV_SAMPLE_FMT_S32, Transcoder.losslessSampleFormat(LosslessFormat.WAV, 24))
    }

    @Test
    fun `remuxToAdts deletes the output on failure`(@TempDir tempDir: Path) {
        runBlocking {
            val bogus = tempDir.resolve("bogus.m4a").toFile().apply { writeText("not audio") }
            val output = tempDir.resolve("out.aac").toFile()
            assertThrows<Exception> {
                transcoder.remuxToAdts(bogus, output)
            }
            assertTrue(!output.exists())
        }
    }
}
