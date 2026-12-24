package dev.dertyp.services.import.youtube

import dev.dertyp.core.process.executeCommand
import dev.dertyp.core.process.findInPath
import dev.dertyp.plugins.IPluginIndexer
import dev.dertyp.plugins.IServerStorageService
import dev.dertyp.services.LrcLibService
import dev.dertyp.services.credentials.CredentialProvider
import dev.dertyp.services.credentials.ImporterCredentialMaterializer
import dev.dertyp.services.import.ProcessExecutionResult
import dev.dertyp.services.metadata.MusicBrainzService
import dev.dertyp.services.youtube.YoutubeApiService
import dev.dertyp.services.youtube.YoutubeService
import dev.dertyp.testing.FakeCredentialProvider
import io.mockk.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlin.io.path.extension

class YoutubeLeftoverFilesTest {
    private val indexer = mockk<IPluginIndexer>(relaxed = true)
    private val storageService = mockk<IServerStorageService>(relaxed = true)
    private val pluginStorage = mockk<IServerStorageService>(relaxed = true)

    @TempDir
    lateinit var tempDir: Path

    private lateinit var service: YoutubeService

    @BeforeEach
    fun setup() {
        val credentialProvider = FakeCredentialProvider()
        startKoin {
            modules(module {
                single<CredentialProvider> { credentialProvider }
                single { ImporterCredentialMaterializer(credentialProvider) }
            })
        }
        mockkStatic("dev.dertyp.core.process.CommandKt")
        every { findInPath("yt-dlp") } returns "/usr/bin/yt-dlp"
        every { storageService.forImporter(any()) } returns pluginStorage
        every { pluginStorage.tracksPath } returns tempDir.toString()
        every { pluginStorage.playlistsPath } returns null
        every { pluginStorage.albumsPath } returns null
        every { indexer.isAudio(any()) } answers { firstArg<Path>().extension == "flac" }
        coEvery { indexer.queue(any(), any(), any(), any(), any()) } returns CompletableDeferred(Unit)

        service = YoutubeService(
            indexer,
            storageService,
            mockk<YoutubeApiService>(relaxed = true),
            mockk<LrcLibService>(relaxed = true),
            mockk<MusicBrainzService>(relaxed = true)
        )
    }

    @AfterEach
    fun tearDown() {
        stopKoin()
        unmockkAll()
    }

    private fun oldFile(relative: String): Path {
        val path = tempDir.resolve(relative)
        Files.createDirectories(path.parent)
        Files.createFile(path)
        Files.setLastModifiedTime(path, FileTime.fromMillis(System.currentTimeMillis() - 86_400_000))
        return path
    }

    @Test
    fun `an output file left over from an earlier run is indexed, other old files are not`() = runBlocking {
        val leftover = oldFile("vid123/vid123.flac")
        oldFile("vid123/vid123.lrc")
        oldFile("vid123/vid1234.flac")
        oldFile("other/other.flac")
        coEvery { executeCommand(any(), any(), any(), any(), any(), any()) } returns
            ProcessExecutionResult(0, "[ExtractAudio] Not converting audio; file is already in target format flac", "")

        val command = listOf("yt-dlp", "-x", "-o", "vid123/vid123.%(ext)s", "https://www.youtube.com/watch?v=vid123")
        val (_, paths) = service.collectImportedFiles(command, 0, 0, { true }, null, {})

        assertEquals(listOf(leftover.toAbsolutePath().normalize()), paths)
        coVerify { indexer.queue(listOf(leftover.toAbsolutePath().normalize()), emptyList(), any(), any(), any()) }
    }

    @Test
    fun `a freshly written output file is queued once`() = runBlocking {
        val fresh = tempDir.resolve("vid123/vid123.flac")
        coEvery { executeCommand(any(), any(), any(), any(), any(), any()) } coAnswers {
            Files.createDirectories(fresh.parent)
            Files.createFile(fresh)
            Files.setLastModifiedTime(fresh, FileTime.fromMillis(System.currentTimeMillis() + 5_000))
            ProcessExecutionResult(0, "", "")
        }

        val command = listOf("yt-dlp", "-o", "vid123/vid123.%(ext)s", "https://www.youtube.com/watch?v=vid123")
        service.collectImportedFiles(command, 0, 0, { true }, null, {})

        coVerify { indexer.queue(listOf(fresh), emptyList(), any(), any(), any()) }
    }

    @Test
    fun `a file of another import touched during the run is not collected`() = runBlocking {
        val previous = oldFile("prevVid/prevVid.flac")
        val own = tempDir.resolve("vid123/vid123.flac")
        coEvery { executeCommand(any(), any(), any(), any(), any(), any()) } coAnswers {
            Files.createDirectories(own.parent)
            Files.createFile(own)
            Files.setLastModifiedTime(own, FileTime.fromMillis(System.currentTimeMillis() + 5_000))
            // e.g. the previous import's file being re-tagged while this one runs
            Files.setLastModifiedTime(previous, FileTime.fromMillis(System.currentTimeMillis() + 10_000))
            ProcessExecutionResult(0, "", "")
        }

        val filesFound = mutableListOf<Path>()
        val command = listOf("yt-dlp", "-o", "vid123/vid123.%(ext)s", "https://www.youtube.com/watch?v=vid123")
        val (_, paths) = service.collectImportedFiles(command, 0, 0, { true }, null, {}) { filesFound.addAll(it) }

        val expected = listOf(own.toAbsolutePath().normalize())
        assertEquals(expected, paths)
        assertEquals(expected, filesFound)
        coVerify { indexer.queue(expected, emptyList(), any(), any(), any()) }
    }

    @Test
    fun `a failed download with a fixed template collects nothing, even with other fresh files around`() =
        runBlocking {
            coEvery { executeCommand(any(), any(), any(), any(), any(), any()) } coAnswers {
                val other = tempDir.resolve("otherVid/otherVid.flac")
                Files.createDirectories(other.parent)
                Files.createFile(other)
                Files.setLastModifiedTime(other, FileTime.fromMillis(System.currentTimeMillis() + 5_000))
                ProcessExecutionResult(1, "", "ERROR: unavailable")
            }

            val command = listOf("yt-dlp", "-o", "vid123/vid123.%(ext)s", "https://www.youtube.com/watch?v=vid123")
            val (_, paths) = service.collectImportedFiles(command, 0, 0, { true }, null, {})

            assertEquals(emptyList<Path>(), paths)
        }

    @Test
    fun `without a fixed template the modified-since scan still collects new files`() = runBlocking {
        oldFile("old/old.flac")
        val fresh = tempDir.resolve("pl/a.flac")
        coEvery { executeCommand(any(), any(), any(), any(), any(), any()) } coAnswers {
            Files.createDirectories(fresh.parent)
            Files.createFile(fresh)
            Files.setLastModifiedTime(fresh, FileTime.fromMillis(System.currentTimeMillis() + 5_000))
            ProcessExecutionResult(0, "", "")
        }

        val command = listOf("yt-dlp", "-o", "%(playlist_id)s/%(id)s.%(ext)s", "https://www.youtube.com/playlist?list=x")
        val (_, paths) = service.collectImportedFiles(command, 0, 0, { true }, null, {})

        assertEquals(listOf(fresh.toAbsolutePath().normalize()), paths.map { it.toAbsolutePath().normalize() })
    }

    @Test
    fun `templates with other fields than the extension are not resolved`() = runBlocking {
        oldFile("vid123/vid123.flac")
        coEvery { executeCommand(any(), any(), any(), any(), any(), any()) } returns ProcessExecutionResult(0, "", "")

        val command = listOf("yt-dlp", "-o", "%(id)s/%(id)s.%(ext)s", "https://www.youtube.com/watch?v=vid123")
        val (_, paths) = service.collectImportedFiles(command, 0, 0, { true }, null, {})

        assertEquals(emptyList<Path>(), paths)
    }
}
