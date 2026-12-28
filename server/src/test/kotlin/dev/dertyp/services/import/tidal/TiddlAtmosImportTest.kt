package dev.dertyp.services.import.tidal

import dev.dertyp.audio.AtmosProcessor
import dev.dertyp.audio.LossyDownloadConverter
import dev.dertyp.core.process.executeCommand
import dev.dertyp.core.process.findInPath
import dev.dertyp.plugins.IPluginIndexer
import dev.dertyp.plugins.IServerStorageService
import dev.dertyp.plugins.atmosSibling
import dev.dertyp.services.credentials.CredentialProvider
import dev.dertyp.services.credentials.ImporterCredentialMaterializer
import dev.dertyp.services.import.ProcessExecutionResult
import dev.dertyp.services.import.TiddlService
import dev.dertyp.testing.FakeCredentialProvider
import io.mockk.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlin.io.path.exists
import kotlin.io.path.extension
import kotlin.io.path.name
import kotlin.io.path.nameWithoutExtension

class TiddlAtmosImportTest {
    private val indexer = mockk<IPluginIndexer>(relaxed = true)
    private val storageService = mockk<IServerStorageService>(relaxed = true)
    private val pluginStorage = mockk<IServerStorageService>(relaxed = true)
    private val atmosProcessor = mockk<AtmosProcessor>()
    private val lossyDownloadConverter = mockk<LossyDownloadConverter>()
    private lateinit var tempDir: Path
    private lateinit var service: TiddlService

    @BeforeEach
    fun setup() {
        tempDir = Files.createTempDirectory("tiddl-atmos-test")
        val credentialProvider = FakeCredentialProvider()
        startKoin {
            modules(module {
                single<CredentialProvider> { credentialProvider }
                single { ImporterCredentialMaterializer(credentialProvider) }
            })
        }
        mockkStatic("dev.dertyp.core.process.CommandKt")
        every { findInPath("tiddl") } returns "/usr/local/bin/tiddl"
        every { storageService.forImporter(any()) } returns pluginStorage
        every { pluginStorage.tracksPath } returns tempDir.toString()
        every { pluginStorage.playlistsPath } returns null
        every { pluginStorage.albumsPath } returns null
        every { indexer.isAudio(any()) } answers { firstArg<Path>().extension == "flac" }
        coEvery { indexer.queue(any(), any(), any(), any(), any()) } returns CompletableDeferred(Unit)

        every { atmosProcessor.isAtmos(any()) } answers { firstArg<Path>().extension == "m4a" }
        coEvery { atmosProcessor.process(any(), any()) } coAnswers {
            val m4a = firstArg<Path>()
            val flac = Files.createFile(m4a.resolveSibling("1.flac"))
            Files.move(m4a, m4a.atmosSibling)
            flac
        }

        coEvery { lossyDownloadConverter.convert(any(), any()) } coAnswers {
            val source = firstArg<Path>()
            val flac = Files.createFile(source.resolveSibling(source.nameWithoutExtension + ".flac"))
            Files.delete(source)
            secondArg<suspend (String) -> Unit>()("Transcoded ${source.name} -> ${flac.name}")
            flac
        }

        service = AtmosTiddlService(indexer, storageService, atmosProcessor, lossyDownloadConverter)
    }

    private class AtmosTiddlService(
        indexer: IPluginIndexer,
        storageService: IServerStorageService,
        override val atmosProcessor: AtmosProcessor,
        override val lossyDownloadConverter: LossyDownloadConverter,
    ) : TiddlService(indexer, storageService)

    private fun download(vararg files: Path) {
        coEvery { executeCommand(any(), any(), any(), any(), any(), any()) } coAnswers {
            files.forEach {
                Files.createFile(it)
                Files.setLastModifiedTime(it, FileTime.fromMillis(System.currentTimeMillis() + 5_000))
            }
            ProcessExecutionResult(0, "", "")
        }
    }

    @AfterEach
    fun tearDown() {
        stopKoin()
        unmockkAll()
        tempDir.toFile().deleteRecursively()
    }

    @Test
    fun `atmos m4a downloads are converted and the lossless file is queued for indexing`() = runBlocking {
        val m4a = tempDir.resolve("1.m4a")
        coEvery { executeCommand(any(), any(), any(), any(), any(), any()) } coAnswers {
            Files.createFile(m4a)
            Files.setLastModifiedTime(m4a, FileTime.fromMillis(System.currentTimeMillis() + 5_000))
            ProcessExecutionResult(0, "", "")
        }

        val (_, paths) = service.collectImportedFiles(listOf("tiddl", "download", "url", "x"), 0, 0, { true }, null, {})

        val flac = tempDir.resolve("1.flac")
        assertEquals(listOf(flac), paths)
        assertTrue(flac.exists())
        assertTrue(tempDir.resolve("1.atmos.m4a").exists())
        assertTrue(!m4a.exists())
        coVerify { atmosProcessor.process(m4a, any()) }
        coVerify { indexer.queue(listOf(flac), emptyList(), any(), any(), any()) }
    }

    @Test
    fun `non-atmos m4a downloads are transcoded, the original removed and the lossless file queued`() = runBlocking {
        every { atmosProcessor.isAtmos(any()) } returns false
        val m4a = tempDir.resolve("2.m4a")
        download(m4a)
        val log = mutableListOf<String>()

        val (_, paths) = service.collectImportedFiles(listOf("tiddl", "download", "url", "x"), 0, 0, { true }, null, { log.add(it) })

        val flac = tempDir.resolve("2.flac")
        assertEquals(listOf(flac), paths)
        assertTrue(flac.exists())
        assertFalse(m4a.exists())
        assertTrue("Transcoded 2.m4a -> 2.flac" in log)
        coVerify(exactly = 0) { atmosProcessor.process(any(), any()) }
        coVerify { lossyDownloadConverter.convert(m4a, any()) }
        coVerify { indexer.queue(listOf(flac), emptyList(), any(), any(), any()) }
    }

    @Test
    fun `lossless downloads are not transcoded`() = runBlocking {
        val flac = tempDir.resolve("3.flac")
        download(flac)

        val (_, paths) = service.collectImportedFiles(listOf("tiddl", "download", "url", "x"), 0, 0, { true }, null, {})

        assertEquals(listOf(flac), paths)
        coVerify(exactly = 0) { lossyDownloadConverter.convert(any(), any()) }
        coVerify(exactly = 0) { atmosProcessor.process(any(), any()) }
        coVerify { indexer.queue(listOf(flac), emptyList(), any(), any(), any()) }
    }

    @Test
    fun `atmos downloads are not passed to the lossy converter, also when their conversion failed`() = runBlocking {
        coEvery { atmosProcessor.process(any(), any()) } returns null
        val m4a = tempDir.resolve("4.m4a")
        download(m4a)

        val (_, paths) = service.collectImportedFiles(listOf("tiddl", "download", "url", "x"), 0, 0, { true }, null, {})

        assertEquals(listOf(m4a), paths)
        assertTrue(m4a.exists())
        coVerify { atmosProcessor.process(m4a, any()) }
        coVerify(exactly = 0) { lossyDownloadConverter.convert(any(), any()) }
    }

    @Test
    fun `a failed transcode keeps the other files of the import`() = runBlocking {
        every { atmosProcessor.isAtmos(any()) } returns false
        val broken = tempDir.resolve("5.m4a")
        val good = tempDir.resolve("6.m4a")
        coEvery { lossyDownloadConverter.convert(broken, any()) } coAnswers {
            secondArg<suspend (String) -> Unit>()("Transcoding 5.m4a to flac failed, the file is not indexed: boom")
            null
        }
        download(broken, good)
        val log = mutableListOf<String>()

        val (result, paths) = service.collectImportedFiles(listOf("tiddl", "download", "url", "x"), 0, 0, { true }, null, { log.add(it) })

        val flac = tempDir.resolve("6.flac")
        assertEquals(0, result.exitCode)
        assertEquals(setOf(broken, flac), paths.toSet())
        assertTrue(broken.exists())
        assertTrue(log.any { it.startsWith("Transcoding 5.m4a to flac failed") })
        coVerify { indexer.queue(listOf(flac), emptyList(), any(), any(), any()) }
    }
}
