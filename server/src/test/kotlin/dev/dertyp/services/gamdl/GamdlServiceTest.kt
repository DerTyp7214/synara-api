package dev.dertyp.services.gamdl

import dev.dertyp.audio.AtmosFixture
import dev.dertyp.audio.AtmosProcessor
import dev.dertyp.audio.AudioConfig
import dev.dertyp.audio.LosslessFixture
import dev.dertyp.audio.LosslessFormat
import dev.dertyp.audio.Transcoder
import dev.dertyp.config.ServerConfig
import dev.dertyp.credentials.CredentialFile
import dev.dertyp.credentials.CredentialFileRoles
import dev.dertyp.credentials.CredentialNames
import dev.dertyp.credentials.ResolvedCredential
import dev.dertyp.data.User
import dev.dertyp.core.process.executeCommand
import dev.dertyp.core.process.findInPath
import dev.dertyp.plugins.IPluginIndexer
import dev.dertyp.plugins.IServerStorageService
import dev.dertyp.plugins.atmosSibling
import dev.dertyp.services.StorageService
import dev.dertyp.services.SongService
import dev.dertyp.services.credentials.CredentialProvider
import dev.dertyp.services.credentials.ImporterCredentialMaterializer
import dev.dertyp.services.import.*
import dev.dertyp.services.metadata.IMetadataService
import dev.dertyp.services.metadata.MetadataService
import dev.dertyp.testing.FakeCredentialProvider
import io.ktor.server.application.*
import io.ktor.server.config.*
import io.mockk.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.bytedeco.ffmpeg.global.avcodec
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.koin.test.KoinTest
import java.io.File
import java.nio.file.Path
import java.util.*
import kotlin.io.path.*
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

class GamdlServiceTest : KoinTest {
    private companion object {
        val commands = Class.forName("dev.dertyp.core.process.CommandKt").kotlin

        @BeforeAll
        @JvmStatic
        fun mockGlobals() {
            mockkStatic(commands)
            mockkObject(MetadataService.Companion)
        }

        @AfterAll
        @JvmStatic
        fun unmockGlobals() {
            unmockkStatic(commands)
            unmockkObject(MetadataService.Companion)
        }
    }

    private val indexer = mockk<IPluginIndexer>(relaxed = true)
    private val storageService = mockk<IServerStorageService>(relaxed = true)
    private val songService = mockk<SongService>(relaxed = true)
    private val importService = mockk<ImportService>(relaxed = true)

    private lateinit var environment: ApplicationEnvironment
    private lateinit var config: ApplicationConfig
    private lateinit var service: GamdlService
    private lateinit var credentialProvider: FakeCredentialProvider

    @TempDir
    lateinit var tempDir: Path
    private lateinit var tracksDir: Path
    private lateinit var accountFile: File
    private var format = LosslessFormat.FLAC
    private var transcoderFactory: () -> Transcoder = { Transcoder(mockk<StorageService>(relaxed = true)) }

    private fun stubConfig(account: String?, wvd: String? = null) {
        every { config.propertyOrNull("gamdl.appleAuthPath") } returns account?.let { v -> mockk { every { getString() } returns v } }
        every { config.propertyOrNull("gamdl.wvdPath") } returns wvd?.let { v -> mockk { every { getString() } returns v } }
    }

    @BeforeEach
    fun setup() {
        environment = mockk()
        config = mockk()
        every { environment.config } returns config
        tracksDir = tempDir.resolve("tracks").createDirectories()
        accountFile = tempDir.resolve("account/apple-auth.json").toFile()
        stubConfig(accountFile.absolutePath)

        credentialProvider = FakeCredentialProvider()
        startKoin {
            modules(module {
                single<CredentialProvider> { credentialProvider }
                single { ImporterCredentialMaterializer(credentialProvider) }
                single { environment }
                single { ServerConfig(environment.config) }
                single { AudioConfig(format) }
                single { transcoderFactory() }
                single { AtmosProcessor(get()) }
                single { songService }
                single { importService }
            })
        }

        every { findInPath("gamdl") } returns "/usr/bin/gamdl"

        every { storageService.forImporter(any()) } returns storageService
        every { storageService.tracksPath } returns tracksDir.toString()
        coEvery { indexer.queue(any(), any(), any(), any(), any()) } returns CompletableDeferred(Unit)

        service = GamdlService(indexer, storageService)
    }

    @AfterEach
    fun tearDown() {
        stopKoin()
        clearStaticMockk(commands)
        clearMocks(MetadataService.Companion)
    }

    private fun track(id: String) =
        IMetadataService.Track(id = id, title = "Track $id", duration = 3.minutes, images = emptyList())

    private fun user(): User = mockk<User>(relaxed = true).also { every { it.id } returns UUID.randomUUID() }

    @Test
    fun `capabilities cover song, album, artist, playlist and credentials`() {
        assertEquals(
            setOf(
                ImporterCapability.IMPORT_SONG,
                ImporterCapability.IMPORT_ALBUM,
                ImporterCapability.IMPORT_ARTIST,
                ImporterCapability.IMPORT_PLAYLIST,
                ImporterCapability.CREDENTIALS,
            ),
            service.capabilities
        )
    }

    @Test
    fun `canHandle recognises Apple Music urls and rejects others`() {
        assertTrue(service.canHandle("https://music.apple.com/us/album/name/123"))
        assertTrue(service.canHandle("https://music.apple.com/us/song/456"))
        assertFalse(service.canHandle("https://tidal.com/track/1"))
        assertFalse(service.canHandle("https://www.youtube.com/watch?v=1"))
    }

    @Test
    fun `parseUrl extracts apple id and type`() = runBlocking {
        assertEquals("123" to Type.ALBUM, service.parseUrl("https://music.apple.com/us/album/name/123"))
    }

    @Test
    fun `enabled and tokenFileExists require gamdl on PATH and a signed-in account file`() {
        assertFalse(service.enabled)
        assertFalse(service.tokenFileExists())
        accountFile.parentFile.mkdirs()
        accountFile.writeText("{}")
        assertTrue(service.enabled)
        assertTrue(service.tokenFileExists())
        service.signedOutMarker.writeText("")
        assertFalse(service.enabled)
        assertFalse(service.tokenFileExists())
    }

    @Test
    fun `appleAuthPath defaults to the gamdl account file in the home directory`() {
        stubConfig(null)
        assertEquals(
            File(System.getProperty("user.home"), ".gamdl/apple-auth.json").absolutePath,
            service.appleAuthFile.absolutePath
        )
    }

    @Test
    fun `importCommand runs gamdl rip with the account file, id templates and quiet flags, without wvd by default`() {
        val cmd = service.importCommand
        assertEquals(listOf("gamdl", "--no-config", "rip"), cmd.take(3))
        assertContainsPair(cmd, "--apple-auth-path", accountFile.absolutePath)
        assertContainsPair(cmd, "--album-folder-template", "{album_id}")
        assertContainsPair(cmd, "--compilation-folder-template", "{album_id}")
        assertContainsPair(cmd, "--single-disc-file-template", "{title_id}")
        assertContainsPair(cmd, "--multi-disc-file-template", "{title_id}")
        assertTrue(cmd.containsAll(listOf("--no-database", "--no-progress", "--no-lyrics-file", "--no-tracebacks")))
        assertFalse(cmd.contains("--widevine-device-path"))
        assertFalse(cmd.contains("--song-codec"))
        assertFalse(cmd.contains("--output-dir"))
        assertFalse(cmd.any { it.contains("cookie") })
    }

    @Test
    fun `importCommand includes the widevine device when configured`() {
        stubConfig(accountFile.absolutePath, wvd = "/data/device.wvd")
        assertContainsPair(service.importCommand, "--widevine-device-path", "/data/device.wvd")
    }

    @Test
    fun `credentialTargets map the account role to the account file`() {
        stubConfig(accountFile.absolutePath, wvd = "/data/device.wvd")
        assertEquals(
            mapOf(
                CredentialFileRoles.GAMDL_ACCOUNT to accountFile,
                CredentialFileRoles.GAMDL_WVD to File("/data/device.wvd"),
            ),
            service.credentialTargets()
        )
    }

    @Test
    fun `executeImporter rewrites the gamdl token to the resolved binary path`() = runBlocking {
        coEvery { executeCommand(any(), any(), any(), any(), any(), any()) } returns ProcessExecutionResult(0, "", "")
        service.executeImporter(listOf("gamdl", "--no-config", "rip", "url"), { true }, null) {}
        coVerify {
            executeCommand(
                match { it.first() == "/usr/bin/gamdl" && it.contains("--no-config") },
                any(), any(), any(), any(), any()
            )
        }
    }

    @Test
    fun `executeImporter refuses a command that is not gamdl`() = runBlocking {
        val result = service.executeImporter(listOf("rm", "-rf", "/"), { true }, null) {}
        assertEquals(-1, result.exitCode)
        coVerify(exactly = 0) { executeCommand(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `provideCredentials rejects cookie credentials`() = runBlocking {
        val error = assertThrows(IllegalArgumentException::class.java) {
            runBlocking { service.provideCredentials(GamdlCredentials(cookiesTxt = "# Netscape HTTP Cookie File")) }
        }
        assertTrue(error.message!!.contains("Apple Account"))
        assertFalse(accountFile.exists())
    }

    @Test
    fun `enabled follows the remote credential when the credential server manages gamdl`() {
        credentialProvider.put(remoteFiles(), managedRemotely = true)
        assertTrue(service.enabled)
        assertTrue(service.tokenFileExists())

        credentialProvider.remove(CredentialNames.IMPORTER_GAMDL)
        accountFile.parentFile.mkdirs()
        accountFile.writeText("{}")
        assertFalse(service.enabled)
        assertFalse(service.tokenFileExists())
    }

    @Test
    fun `importContent materializes the remote account and device before gamdl runs`(): Unit = runBlocking {
        val wvdFile = tempDir.resolve("device.wvd").toFile()
        stubConfig(accountFile.absolutePath, wvd = wvdFile.absolutePath)
        credentialProvider.put(remoteFiles(), managedRemotely = true)
        val seenAccounts = mutableListOf<String>()
        val seenWvds = mutableListOf<String>()
        coEvery {
            executeCommand(match { it.first() == "/usr/bin/gamdl" }, any(), any(), any(), any(), any())
        } answers {
            seenAccounts += accountFile.readText()
            seenWvds += wvdFile.readText()
            ProcessExecutionResult(0, "", "")
        }

        service.importContent(listOf("https://music.apple.com/us/album/x/123"), 1, { true }, null) {}

        assertEquals(listOf("remote-account", "remote-account"), seenAccounts)
        assertEquals(listOf("remote-wvd", "remote-wvd"), seenWvds)
        assertTrue(credentialProvider.writeBacks.isEmpty())
    }

    private fun remoteFiles() = ResolvedCredential.Files(
        name = CredentialNames.IMPORTER_GAMDL,
        files = listOf(
            CredentialFile(
                CredentialFileRoles.GAMDL_ACCOUNT,
                Base64.getEncoder().encodeToString("remote-account".toByteArray())
            ),
            CredentialFile(
                CredentialFileRoles.GAMDL_WVD,
                Base64.getEncoder().encodeToString("remote-wvd".toByteArray())
            ),
        ),
        fingerprint = "fp-1",
    )

    @Test
    fun `importFavoriteCollection is unsupported`() = runBlocking {
        val result = service.importFavoriteCollection(ImportFavType.tracks, 1, { true }, null) {}
        assertEquals(-1, result.exitCode)
    }

    @Test
    fun `importIds for songs enqueues Apple Music track urls`() = runBlocking {
        coEvery { songService.byOriginalIds(any(), any()) } returns emptyList()
        service.importIds(listOf("111", "222"), Type.SONG, user()) {}
        coVerify {
            importService.addToQueue(match {
                it is UrlImportQueueEntry &&
                    it.urls.contains("https://music.apple.com/us/song/111") &&
                    it.urls.contains("https://music.apple.com/us/song/222")
            })
        }
    }

    @Test
    fun `importIds for an album expands its tracks (metadata flow) into per-track urls`() = runBlocking {
        val meta = mockk<MetadataService>(relaxed = true)
        every { MetadataService.getMetadataService(any(), any()) } returns meta
        every { meta.getAlbumTracks(any(), any()) } returns flowOf(track("1"), track("2"))
        coEvery { songService.byOriginalIds(any(), any()) } returns emptyList()

        service.importIds(listOf("999"), Type.ALBUM, user()) {}

        coVerify {
            importService.addToQueue(match {
                it is UrlImportQueueEntry &&
                    it.urls.contains("https://music.apple.com/us/song/1") &&
                    it.urls.contains("https://music.apple.com/us/song/2")
            })
        }
    }

    private val alacTemplate: Path by lazy {
        val dir = tempDir.resolve("templates").createDirectories()
        val wav = LosslessFixture.pcmWav(dir.resolve("source.wav"), 24)
        val alac = dir.resolve("template.m4a")
        runBlocking { Transcoder(mockk(relaxed = true)).convertLossless(wav.toFile(), alac.toFile(), LosslessFormat.ALAC) }
        AudioFileIO.read(alac.toFile()).apply {
            tagOrCreateAndSetDefault.setField(FieldKey.TITLE, "Fixture Title")
            commit()
        }
        alac
    }

    private val commandsRun = mutableListOf<List<String>>()

    private fun fakeGamdl(alac: Map<String, String>, atmos: Map<String, String>) {
        coEvery {
            executeCommand(match { it.first() == "/usr/bin/gamdl" }, any(), any(), any(), any(), any())
        } answers {
            val cmd = firstArg<List<String>>()
            commandsRun += cmd
            val codec = cmd[cmd.indexOf("--song-codec") + 1]
            val output = Path(cmd[cmd.indexOf("--output-dir") + 1])
            val files = if (codec == "alac") alac else atmos
            files.forEach { (id, album) ->
                val dir = output.resolve(album).createDirectories()
                val file = if (codec == "alac") alacTemplate.copyTo(dir.resolve("$id.m4a"))
                else AtmosFixture.create(dir, "$id.m4a")
                file.toFile().setLastModified(System.currentTimeMillis() + 10_000)
            }
            val requested = cmd.count { it.startsWith("https://") }
            ProcessExecutionResult(if (files.size == requested) 0 else 1, "", "")
        }
    }

    private suspend fun import(vararg songIds: String): Pair<ProcessExecutionResult, List<String>> {
        val lines = mutableListOf<String>()
        val result = service.importContent(songIds.map { "https://music.apple.com/us/song/$it" }, 1, { true }, null) {
            lines += it
        }
        return result to lines
    }

    private fun queued(): List<Path> {
        val slot = slot<List<Path>>()
        coVerify { indexer.queue(capture(slot), any(), any(), any(), any()) }
        return slot.captured
    }

    private fun assertNoStagingLeft() {
        assertTrue(tracksDir.listDirectoryEntries().none { it.name.startsWith(".") }, "staging dir removed")
    }

    @Test
    fun `importContent runs an alac pass into the tracks folder and an atmos pass into a staging folder`(): Unit = runBlocking {
        fakeGamdl(emptyMap(), emptyMap())
        import("1")

        assertEquals(2, commandsRun.size)
        val (alacPass, atmosPass) = commandsRun
        val base = service.importCommand.drop(1)
        assertEquals(base, alacPass.drop(1).take(base.size))
        assertEquals(base, atmosPass.drop(1).take(base.size))
        assertContainsPair(alacPass, "--song-codec", "alac")
        assertContainsPair(alacPass, "--output-dir", tracksDir.absolutePathString())
        assertContainsPair(atmosPass, "--song-codec", "atmos")
        val staging = Path(atmosPass[atmosPass.indexOf("--output-dir") + 1])
        assertEquals(tracksDir, staging.parent)
        assertEquals("https://music.apple.com/us/song/1", alacPass.last())
        assertEquals("https://music.apple.com/us/song/1", atmosPass.last())
        assertNoStagingLeft()
    }

    @ParameterizedTest
    @EnumSource(value = LosslessFormat::class, names = ["ALAC", "FLAC"])
    fun `alac and atmos downloads give the configured main file with the atmos variant next to it`(
        target: LosslessFormat
    ): Unit = runBlocking {
        format = target
        fakeGamdl(alac = mapOf("1" to "100"), atmos = mapOf("1" to "100"))

        val (result, _) = import("1")

        val main = tracksDir.resolve("100/1.${target.extension}")
        assertEquals(0, result.exitCode)
        assertEquals(listOf(main), queued())
        assertEquals(target, LosslessFixture.probe(main).format)
        assertEquals("Fixture Title", AudioFileIO.read(main.toFile()).tag.getFirst(FieldKey.TITLE))
        assertEquals(avcodec.AV_CODEC_ID_EAC3, LosslessFixture.probe(main.atmosSibling).codec)
        assertEquals(
            setOf(main.name, main.atmosSibling.name),
            tracksDir.resolve("100").listDirectoryEntries().map { it.name }.toSet()
        )
        assertNoStagingLeft()
    }

    @ParameterizedTest
    @EnumSource(value = LosslessFormat::class, names = ["ALAC", "FLAC"])
    fun `alac only downloads give the configured main file without an atmos variant`(
        target: LosslessFormat
    ): Unit = runBlocking {
        format = target
        fakeGamdl(alac = mapOf("1" to "100"), atmos = emptyMap())

        val (result, _) = import("1")

        val main = tracksDir.resolve("100/1.${target.extension}")
        assertEquals(0, result.exitCode)
        assertEquals(listOf(main), queued())
        assertEquals(target, LosslessFixture.probe(main).format)
        assertEquals("Fixture Title", AudioFileIO.read(main.toFile()).tag.getFirst(FieldKey.TITLE))
        assertEquals(listOf(main.name), tracksDir.resolve("100").listDirectoryEntries().map { it.name })
        assertNoStagingLeft()
    }

    @Test
    fun `a failed conversion drops the alac download instead of importing it in another format`(): Unit = runBlocking {
        format = LosslessFormat.FLAC
        transcoderFactory = {
            mockk { coEvery { convertLossless(any(), any(), any()) } throws IllegalStateException("broken encoder") }
        }
        fakeGamdl(alac = mapOf("1" to "100"), atmos = mapOf("1" to "100"))

        val (result, lines) = import("1")

        assertNotEquals(0, result.exitCode)
        assertTrue(lines.any { it.startsWith("Converting 1.m4a to flac failed") })
        assertTrue(lines.contains("No ALAC or Dolby Atmos stream was downloaded for 1"))
        assertEquals(emptyList<Path>(), queued())
        assertTrue(tracksDir.resolve("100").listDirectoryEntries().isEmpty())
        assertNoStagingLeft()
    }

    @ParameterizedTest
    @EnumSource(value = LosslessFormat::class, names = ["ALAC", "FLAC"])
    fun `atmos only downloads are moved into their album folder and converted to the configured main file`(
        target: LosslessFormat
    ): Unit = runBlocking {
        format = target
        fakeGamdl(alac = emptyMap(), atmos = mapOf("1" to "100"))

        val (result, _) = import("1")

        val main = tracksDir.resolve("100/1.${target.extension}")
        assertEquals(0, result.exitCode)
        assertEquals(listOf(main), queued())
        assertEquals(target, LosslessFixture.probe(main).format)
        assertEquals(avcodec.AV_CODEC_ID_EAC3, LosslessFixture.probe(main.atmosSibling).codec)
        assertEquals(
            setOf(main.name, main.atmosSibling.name),
            tracksDir.resolve("100").listDirectoryEntries().map { it.name }.toSet()
        )
        assertNoStagingLeft()
    }

    @ParameterizedTest
    @EnumSource(value = LosslessFormat::class, names = ["ALAC", "FLAC"])
    fun `songs without alac or atmos stream are reported and fail the import`(
        target: LosslessFormat
    ): Unit = runBlocking {
        format = target
        fakeGamdl(alac = mapOf("1" to "100"), atmos = emptyMap())

        val (result, lines) = import("1", "2")

        assertNotEquals(0, result.exitCode)
        assertTrue(result.error.contains("2"))
        assertTrue(lines.contains("No ALAC or Dolby Atmos stream was downloaded for 2"))
        assertFalse(lines.contains("No ALAC or Dolby Atmos stream was downloaded for 1"))
        assertEquals(listOf(tracksDir.resolve("100/1.${target.extension}")), queued())
        assertNoStagingLeft()
    }

    @ParameterizedTest
    @EnumSource(value = LosslessFormat::class, names = ["ALAC", "FLAC"])
    fun `nothing is queued when neither pass downloads a song`(target: LosslessFormat): Unit = runBlocking {
        format = target
        fakeGamdl(alac = emptyMap(), atmos = emptyMap())

        val (result, lines) = import("1")

        assertNotEquals(0, result.exitCode)
        assertTrue(lines.contains("No ALAC or Dolby Atmos stream was downloaded for 1"))
        assertEquals(emptyList<Path>(), queued())
        assertTrue(tracksDir.listDirectoryEntries().isEmpty())
    }

    @Test
    fun `importContent waits for the gamdl lock held by a sign-in`(): Unit = runBlocking {
        fakeGamdl(emptyMap(), emptyMap())
        service.processLock.lock()
        val running = async { import("1") }
        delay(300.milliseconds)
        assertTrue(commandsRun.isEmpty())
        service.processLock.unlock()
        running.await()
        assertEquals(2, commandsRun.size)
    }
}

private fun assertContainsPair(cmd: List<String>, flag: String, value: String) {
    val i = cmd.indexOf(flag)
    assertTrue(i >= 0 && i + 1 < cmd.size, "expected flag $flag in command")
    assertEquals(value, cmd[i + 1], "value after $flag")
}
