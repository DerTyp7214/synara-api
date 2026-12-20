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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.bytedeco.ffmpeg.global.avcodec
import org.bytedeco.javacv.FFmpegFrameGrabber
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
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
}
