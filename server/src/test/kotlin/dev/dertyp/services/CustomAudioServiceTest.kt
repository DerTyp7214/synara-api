package dev.dertyp.services

import dev.dertyp.Indexer
import dev.dertyp.audio.AudioConfig
import dev.dertyp.audio.LosslessFormat
import dev.dertyp.audio.Transcoder
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.unmockkAll
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.writeFully
import io.ktor.utils.io.writer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.runBlocking
import org.bytedeco.ffmpeg.global.avcodec
import dev.dertyp.configureTagOptions
import dev.dertyp.data.CustomMetadata
import dev.dertyp.plugins.album
import dev.dertyp.plugins.barcode
import dev.dertyp.plugins.coverImage
import dev.dertyp.plugins.getAlbumArtists
import dev.dertyp.plugins.getArtists
import dev.dertyp.plugins.isExplicit
import dev.dertyp.plugins.isrc
import dev.dertyp.plugins.musicBrainzReleaseId
import dev.dertyp.plugins.originalUrl
import dev.dertyp.plugins.songCount
import dev.dertyp.plugins.title
import dev.dertyp.plugins.year
import org.bytedeco.ffmpeg.global.avutil
import org.bytedeco.javacv.FFmpegFrameGrabber
import org.bytedeco.javacv.FFmpegFrameRecorder
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import org.jaudiotagger.tag.flac.FlacTag
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.ShortBuffer
import java.util.UUID
import javax.imageio.ImageIO
import kotlin.math.PI
import kotlin.math.sin
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.junit.jupiter.api.io.TempDir
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import java.io.File
import java.nio.file.Path

class CustomAudioServiceTest {

    @TempDir
    lateinit var tempDir: Path

    @AfterEach
    fun tearDown() {
        stopKoin()
        unmockkAll()
    }

    @Test
    fun `uploadCustomAudio should copy FLAC and index it`() = runBlocking {
        val indexer = mockk<Indexer>()
        val storageService = mockk<StorageService>()
        val customPath = File(tempDir.toFile(), "custom").apply { mkdirs() }
        every { storageService.customAudioPath } returns customPath.absolutePath
        justRun { storageService.invalidate(any()) }

        mockkConstructor(FFmpegFrameGrabber::class)
        every { anyConstructed<FFmpegFrameGrabber>().start() } just Runs
        every { anyConstructed<FFmpegFrameGrabber>().format } returns "flac"
        every { anyConstructed<FFmpegFrameGrabber>().stop() } just Runs
        every { anyConstructed<FFmpegFrameGrabber>().release() } just Runs

        val deferred = CompletableDeferred<Unit>()
        deferred.complete(Unit)

        coEvery { indexer.queue(any(), any(), any(), any(), any()) } returns deferred

        val service = CustomAudioService(indexer, storageService)
        val fileData = "fake flac data".toByteArray()
        val uuid = service.uploadCustomAudio(fileData, "test.flac", null)

        assertNotNull(uuid)
        val targetFile = File(customPath, "$uuid.flac")
        assertEquals(true, targetFile.exists())
        assertEquals("fake flac data", targetFile.readText())

        coVerify { indexer.queue(listOf(targetFile.toPath()), emptyList(), any(), any(), any()) }
    }

    @ParameterizedTest
    @EnumSource(LosslessFormat::class)
    fun `uploadCustomAudio should convert non-lossless input to the configured format`(format: LosslessFormat) =
        runBlocking {
            val indexer = mockk<Indexer>(relaxed = true)
            val storageService = mockk<StorageService>()
            val customPath = File(tempDir.toFile(), "custom").apply { mkdirs() }
            every { storageService.customAudioPath } returns customPath.absolutePath
            justRun { storageService.invalidate(any()) }

            mockkConstructor(FFmpegFrameGrabber::class)
            every { anyConstructed<FFmpegFrameGrabber>().start() } just Runs
            every { anyConstructed<FFmpegFrameGrabber>().format } returns "mp3"
            every { anyConstructed<FFmpegFrameGrabber>().stop() } just Runs
            every { anyConstructed<FFmpegFrameGrabber>().release() } just Runs

            val transcoder = mockk<Transcoder>()
            coEvery { transcoder.convertLossless(any(), any(), format) } answers {
                secondArg<File>().writeText("converted data")
            }
            startKoin { modules(module { single { transcoder } }) }

            val deferred = CompletableDeferred<Unit>()
            deferred.complete(Unit)
            coEvery { indexer.queue(any(), any(), any(), any(), any()) } returns deferred

            val service = CustomAudioService(indexer, storageService, AudioConfig(losslessFormat = format))
            val uuid = service.uploadCustomAudio("fake mp3 data".toByteArray(), "test.mp3", null)

            assertNotNull(uuid)
            val targetFile = File(customPath, "$uuid.${format.extension}")
            assertEquals("converted data", targetFile.readText())
            coVerify { transcoder.convertLossless(any(), targetFile, format) }
        }

    @Test
    fun `uploadCustomAudio should copy WAV when WAV is configured`() = runBlocking {
        val indexer = mockk<Indexer>(relaxed = true)
        val storageService = mockk<StorageService>()
        val customPath = File(tempDir.toFile(), "custom").apply { mkdirs() }
        every { storageService.customAudioPath } returns customPath.absolutePath
        justRun { storageService.invalidate(any()) }

        mockkConstructor(FFmpegFrameGrabber::class)
        every { anyConstructed<FFmpegFrameGrabber>().start() } just Runs
        every { anyConstructed<FFmpegFrameGrabber>().format } returns "wav"
        every { anyConstructed<FFmpegFrameGrabber>().stop() } just Runs
        every { anyConstructed<FFmpegFrameGrabber>().release() } just Runs

        val deferred = CompletableDeferred<Unit>()
        deferred.complete(Unit)
        coEvery { indexer.queue(any(), any(), any(), any(), any()) } returns deferred

        val service = CustomAudioService(indexer, storageService, AudioConfig(losslessFormat = LosslessFormat.WAV))
        val uuid = service.uploadCustomAudio("fake wav data".toByteArray(), "test.wav", null)

        assertNotNull(uuid)
        assertEquals("fake wav data", File(customPath, "$uuid.wav").readText())
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `uploadCustomAudio copies alac m4a and converts aac m4a when ALAC is configured`(
        copied: Boolean
    ): Unit = runBlocking {
        val audioCodec = if (copied) avcodec.AV_CODEC_ID_ALAC else avcodec.AV_CODEC_ID_AAC
        val indexer = mockk<Indexer>(relaxed = true)
        val storageService = mockk<StorageService>()
        val customPath = File(tempDir.toFile(), "custom").apply { mkdirs() }
        every { storageService.customAudioPath } returns customPath.absolutePath
        justRun { storageService.invalidate(any()) }

        mockkConstructor(FFmpegFrameGrabber::class)
        every { anyConstructed<FFmpegFrameGrabber>().start() } just Runs
        every { anyConstructed<FFmpegFrameGrabber>().format } returns "mov,mp4,m4a,3gp,3g2,mj2"
        every { anyConstructed<FFmpegFrameGrabber>().audioCodec } returns audioCodec
        every { anyConstructed<FFmpegFrameGrabber>().stop() } just Runs
        every { anyConstructed<FFmpegFrameGrabber>().release() } just Runs

        val transcoder = mockk<Transcoder>()
        coEvery { transcoder.convertLossless(any(), any(), LosslessFormat.ALAC) } answers {
            secondArg<File>().writeText("converted data")
        }
        startKoin { modules(module { single { transcoder } }) }

        val deferred = CompletableDeferred<Unit>()
        deferred.complete(Unit)
        coEvery { indexer.queue(any(), any(), any(), any(), any()) } returns deferred

        val service = CustomAudioService(indexer, storageService, AudioConfig(losslessFormat = LosslessFormat.ALAC))
        val uuid = service.uploadCustomAudio("m4a data".toByteArray(), "test.m4a", null)

        assertNotNull(uuid)
        val targetFile = File(customPath, "$uuid.m4a")
        assertEquals(if (copied) "m4a data" else "converted data", targetFile.readText())
        coVerify(exactly = if (copied) 0 else 1) { transcoder.convertLossless(any(), targetFile, LosslessFormat.ALAC) }
    }

    private fun stubFlacGrabber() {
        mockkConstructor(FFmpegFrameGrabber::class)
        every { anyConstructed<FFmpegFrameGrabber>().start() } just Runs
        every { anyConstructed<FFmpegFrameGrabber>().format } returns "flac"
        every { anyConstructed<FFmpegFrameGrabber>().stop() } just Runs
        every { anyConstructed<FFmpegFrameGrabber>().release() } just Runs
    }

    @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
    private fun chunkedChannel(data: ByteArray, chunk: Int): ByteReadChannel =
        GlobalScope.writer(Dispatchers.IO) {
            var offset = 0
            while (offset < data.size) {
                val end = minOf(offset + chunk, data.size)
                channel.writeFully(data, offset, end)
                channel.flush()
                offset = end
            }
        }.channel

    @Test
    fun `a streamed upload is written to disk chunk by chunk and imported like a JSON upload`() = runBlocking {
        val indexer = mockk<Indexer>()
        val storageService = mockk<StorageService>()
        val customPath = File(tempDir.toFile(), "custom").apply { mkdirs() }
        every { storageService.customAudioPath } returns customPath.absolutePath
        justRun { storageService.invalidate(any()) }
        stubFlacGrabber()
        coEvery { indexer.queue(any(), any(), any(), any(), any()) } returns CompletableDeferred(Unit)

        val data = ByteArray(24 * 1024 * 1024 + 17) { (it % 251).toByte() }
        val service = CustomAudioService(indexer, storageService)
        val received = service.receiveUpload(chunkedChannel(data, 64 * 1024), "dir/Some, Song.flac", data.size.toLong())
        assertArrayEquals(data, received.readBytes())
        assertTrue(received.name.endsWith(".flac"))

        val uuid = service.importCustomAudio(received, null)
        received.delete()

        assertNotNull(uuid)
        val targetFile = File(customPath, "$uuid.flac")
        assertArrayEquals(data, targetFile.readBytes())
        coVerify(exactly = 1) { indexer.queue(listOf(targetFile.toPath()), emptyList(), any(), any(), any()) }
    }

    @Test
    fun `a streamed upload above the limit is refused and leaves no temp file`() = runBlocking {
        val indexer = mockk<Indexer>()
        val storageService = mockk<StorageService>()
        val customPath = File(tempDir.toFile(), "custom").apply { mkdirs() }
        every { storageService.customAudioPath } returns customPath.absolutePath

        val tempRoot = File(System.getProperty("java.io.tmpdir"))
        val before = tempRoot.list().orEmpty().filter { it.startsWith("upload-") }.toSet()
        val service = CustomAudioService(indexer, storageService)
        val error = assertThrows<CustomAudioTooLargeException> {
            runBlocking { service.receiveUpload(chunkedChannel(ByteArray(1024 * 1024), 8 * 1024), "big.flac", 1000) }
        }

        assertEquals(1000, error.maxBytes)
        assertEquals(before, tempRoot.list().orEmpty().filter { it.startsWith("upload-") }.toSet())
        assertTrue(customPath.listFiles().orEmpty().isEmpty())
        coVerify(exactly = 0) { indexer.queue(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `importCustomAudio keeps the source file and indexes the stored copy`() = runBlocking {
        val indexer = mockk<Indexer>()
        val storageService = mockk<StorageService>()
        val customPath = File(tempDir.toFile(), "custom").apply { mkdirs() }
        every { storageService.customAudioPath } returns customPath.absolutePath
        justRun { storageService.invalidate(any()) }
        stubFlacGrabber()
        coEvery { indexer.queue(any(), any(), any(), any(), any()) } returns CompletableDeferred(Unit)

        val source = File(tempDir.toFile(), "source.flac").apply { writeText("flac bytes") }
        val uuid = CustomAudioService(indexer, storageService).importCustomAudio(source, null)

        assertNotNull(uuid)
        assertTrue(source.exists())
        val targetFile = File(customPath, "$uuid.flac")
        assertEquals("flac bytes", targetFile.readText())
        coVerify(exactly = 1) { indexer.queue(listOf(targetFile.toPath()), emptyList(), any(), any(), any()) }
    }

    private fun writeFlac(file: File, title: String, genre: String, artist: String) {
        val sampleRate = 44100
        val recorder = FFmpegFrameRecorder(file.absolutePath, 2).apply {
            audioCodec = avcodec.AV_CODEC_ID_FLAC
            format = "flac"
            sampleFormat = avutil.AV_SAMPLE_FMT_S16
            this.sampleRate = sampleRate
            setMetadata("title", title)
            setMetadata("genre", genre)
            setMetadata("artist", artist)
            start()
        }
        val count = sampleRate / 4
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

    private fun pngBytes(): ByteArray {
        val image = BufferedImage(4, 4, BufferedImage.TYPE_INT_RGB)
        return ByteArrayOutputStream().use { out ->
            ImageIO.write(image, "png", out)
            out.toByteArray()
        }
    }

    @Test
    fun `album metadata is written with the keys the indexer reads and untouched tags are kept`() = runBlocking {
        configureTagOptions()
        val indexer = mockk<Indexer>()
        val storageService = mockk<StorageService>()
        val customPath = File(tempDir.toFile(), "custom").apply { mkdirs() }
        every { storageService.customAudioPath } returns customPath.absolutePath
        justRun { storageService.invalidate(any()) }
        coEvery { indexer.queue(any(), any(), any(), any(), any()) } returns CompletableDeferred(Unit)

        val source = File(tempDir.toFile(), "source.flac")
        writeFlac(source, title = "Old Title", genre = "Rock", artist = "Old Artist")
        val cover = pngBytes()
        val releaseId = UUID.randomUUID().toString()
        val metadata = CustomMetadata(
            title = "New Title",
            artists = listOf("Artist A", "Artist B"),
            albumArtists = listOf("Album Artist"),
            album = "The Album",
            year = "1999",
            releaseDate = "2024-03-01",
            trackNumber = 3,
            trackTotal = 12,
            discNumber = 2,
            discTotal = 2,
            isrc = "USRC17607839",
            barcode = "0602445790364",
            musicBrainzRecordingId = "rec-id",
            musicBrainzReleaseId = releaseId,
            musicBrainzReleaseGroupId = "group-id",
            sourceUrl = "https://example.org/track/1",
            explicit = true,
            coverData = cover,
        )

        val uuid = CustomAudioService(indexer, storageService).importCustomAudio(source, metadata)

        assertNotNull(uuid)
        val audioFile = AudioFileIO.read(File(customPath, "$uuid.flac"))
        val tag = audioFile.tag as FlacTag
        assertEquals("New Title", audioFile.title)
        assertEquals("Rock", tag.getFirst(FieldKey.GENRE))
        assertEquals(listOf("Artist A", "Artist B"), audioFile.getArtists())
        assertEquals(listOf("Album Artist"), audioFile.getAlbumArtists())
        assertEquals("The Album", audioFile.album)
        assertEquals("2024-03-01", audioFile.year)
        assertEquals("3", tag.getFirst(FieldKey.TRACK))
        assertEquals(12, audioFile.songCount)
        assertEquals("2", tag.getFirst(FieldKey.DISC_NO))
        assertEquals("2", tag.getFirst(FieldKey.DISC_TOTAL))
        assertEquals("USRC17607839", audioFile.isrc)
        assertEquals("0602445790364", audioFile.barcode)
        assertEquals(releaseId, audioFile.musicBrainzReleaseId)
        assertEquals("rec-id", tag.vorbisCommentTag.getFirst("MUSICBRAINZ_TRACKID"))
        assertEquals(releaseId, tag.vorbisCommentTag.getFirst("MUSICBRAINZ_ALBUMID"))
        assertEquals("group-id", tag.vorbisCommentTag.getFirst("MUSICBRAINZ_RELEASEGROUPID"))
        assertEquals("https://example.org/track/1", audioFile.originalUrl)
        assertTrue(audioFile.isExplicit)
        assertArrayEquals(cover, audioFile.coverImage)
    }
}
