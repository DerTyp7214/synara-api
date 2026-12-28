package dev.dertyp

import dev.dertyp.data.IndexPathsRequest
import dev.dertyp.data.User
import dev.dertyp.plugins.IPluginIndexer
import dev.dertyp.plugins.IServerStorageService
import dev.dertyp.services.ImageService
import dev.dertyp.services.SongService
import dev.dertyp.services.StorageService
import dev.dertyp.services.UserPlaylistService
import dev.dertyp.services.import.ImportBackend
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

class IndexerPathsTest {
    @TempDir
    lateinit var dir: Path

    private lateinit var tracks: Path
    private lateinit var secondary: Path
    private lateinit var playlists: Path
    private lateinit var custom: Path
    private lateinit var pluginTracks: Path
    private lateinit var pluginPlaylists: Path
    private lateinit var outside: Path
    private lateinit var indexer: Indexer
    private val plugin = mockk<IPluginIndexer>()
    private val user = User(id = UUID.randomUUID(), username = "admin", isAdmin = true)

    @BeforeEach
    fun setUp() {
        startKoin { modules(module { single { mockk<UserPlaylistService>(relaxed = true) } }) }
        tracks = dir.resolve("music/tracks").createDirectories()
        secondary = dir.resolve("more/tracks").createDirectories()
        playlists = dir.resolve("music/playlists").createDirectories()
        custom = dir.resolve("music/custom").createDirectories()
        pluginTracks = dir.resolve("music/tidal/tracks").createDirectories()
        pluginPlaylists = dir.resolve("music/tidal/playlists").createDirectories()
        outside = dir.resolve("private").createDirectories()

        val storageService = mockk<StorageService>(relaxed = true)
        every { storageService.tracksPath } returns tracks.toString()
        every { storageService.playlistsPath } returns playlists.toString()
        every { storageService.customAudioPath } returns custom.toString()
        every { storageService.secondaryTracksPaths } returns listOf(secondary.toString())
        val pluginStorage = mockk<IServerStorageService>()
        every { pluginStorage.tracksPath } returns pluginTracks.toString()
        every { pluginStorage.playlistsPath } returns pluginPlaylists.toString()
        every { storageService.forImporter(ImportBackend("tidal")) } returns pluginStorage

        every { plugin.id } returns "tidal"
        every { plugin.enabled } returns true
        every { plugin.importBackends } returns listOf(ImportBackend("tidal"))
        every { plugin.canHandle(any()) } returns false
        coEvery { plugin.queue(any(), any(), any(), any(), any()) } returns CompletableDeferred(Unit)

        indexer = spyk(Indexer(mockk<SongService>(), mockk<ImageService>(relaxed = true), storageService, mockk(relaxed = true)))
        indexer.registerIndexer(plugin)
    }

    @AfterEach
    fun tearDown() {
        stopKoin()
    }

    private fun file(path: Path): Path = path.also {
        it.parent.createDirectories()
        it.writeText("audio")
    }

    @Test
    fun `files and directories inside a library root resolve to that root`() {
        val song = file(tracks.resolve("Artist/Album/01.flac"))
        val secondarySong = file(secondary.resolve("x.flac"))
        val customSong = file(custom.resolve("${UUID.randomUUID()}.flac"))
        val playlist = file(playlists.resolve("mix.m3u"))
        val pluginSong = file(pluginTracks.resolve("123/01.flac"))

        val targets = indexer.resolveIndexTargets(
            listOf(
                song.toString(),
                tracks.resolve("Artist").toString(),
                secondarySong.toString(),
                customSong.toString(),
                playlist.toString(),
                pluginSong.toString(),
                tracks.resolve("Artist/./Album/../Album/01.flac").toString(),
            ),
        )

        val byPath = targets.associate { it.path to it.root }
        assertEquals(6, targets.size)
        assertNull(byPath.getValue(song.toRealPath()).owner)
        assertNull(byPath.getValue(tracks.resolve("Artist").toRealPath()).owner)
        assertNull(byPath.getValue(secondarySong.toRealPath()).owner)
        assertNull(byPath.getValue(customSong.toRealPath()).owner)
        assertTrue(byPath.getValue(playlist.toRealPath()).playlists)
        assertEquals("tidal", byPath.getValue(pluginSong.toRealPath()).owner)
    }

    @Test
    fun `paths outside the roots, escaping with dot dot or through a symlink are rejected`() {
        val secret = file(outside.resolve("secret.flac"))
        val link = tracks.resolve("link.flac")
        Files.createSymbolicLink(link, secret)
        val linkedDir = tracks.resolve("linked")
        Files.createSymbolicLink(linkedDir, outside)
        val pluginParent = dir.resolve("music/tidal")

        fun rejected(path: String): String =
            assertThrows<IllegalArgumentException> { indexer.resolveIndexTargets(listOf(path)) }.message.orEmpty()

        assertTrue(rejected(secret.toString()).startsWith("Path is outside the library roots"))
        assertTrue(rejected(tracks.resolve("../../private/secret.flac").toString()).startsWith("Path is outside"))
        assertTrue(rejected(link.toString()).startsWith("Path is outside"))
        assertTrue(rejected(linkedDir.resolve("secret.flac").toString()).startsWith("Path is outside"))
        assertTrue(rejected(pluginParent.toString()).startsWith("Path is outside"))
        assertTrue(rejected(tracks.resolve("missing.flac").toString()).startsWith("Path does not exist"))
        assertTrue(rejected("tracks/a.flac").startsWith("Path must be absolute"))
        assertTrue(rejected(file(tracks.resolve("notes.txt")).toString()).startsWith("Not an audio or playlist file"))
        assertTrue(assertThrows<IllegalArgumentException> { indexer.resolveIndexTargets(emptyList()) }.message!!.isNotEmpty())
    }

    @Test
    fun `one rejected path rejects the whole request before anything is queued`() {
        val song = file(tracks.resolve("a.flac"))
        val secret = file(outside.resolve("b.flac"))

        assertThrows<IllegalArgumentException> {
            RpcIndexer(indexer, user).indexPaths(IndexPathsRequest(listOf(song.toString(), secret.toString())))
        }

        coVerify(exactly = 0) { indexer.queue(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { plugin.queue(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `given paths reach the indexer queue and plugin paths reach their plugin`() = runBlocking {
        val song = file(tracks.resolve("Artist/01.flac"))
        val folder = tracks.resolve("Artist").toRealPath()
        val playlist = file(playlists.resolve("mix.m3u"))
        val pluginSong = file(pluginTracks.resolve("123/01.flac"))
        val pluginPlaylist = file(pluginPlaylists.resolve("p.m3u"))
        coEvery { indexer.queue(any(), any(), null, any(), any()) } returns CompletableDeferred(Unit)

        val messages = RpcIndexer(indexer, user).indexPaths(
            IndexPathsRequest(
                listOf(
                    song.toString(),
                    folder.toString(),
                    playlist.toString(),
                    pluginSong.toString(),
                    pluginPlaylist.toString(),
                    song.toString(),
                ),
            ),
        ).toList()

        assertEquals("Indexing 5 path(s)...", messages.first())
        assertEquals("Finished indexing 5 path(s).", messages.last())
        coVerify(exactly = 1) {
            indexer.queue(listOf(song.toRealPath(), folder), listOf(playlist.toRealPath()), null, user.id, any())
        }
        coVerify(exactly = 1) {
            indexer.queue(listOf(pluginSong.toRealPath()), listOf(pluginPlaylist.toRealPath()), "tidal", user.id, any())
        }
        coVerify(exactly = 1) {
            plugin.queue(listOf(pluginSong.toRealPath()), listOf(pluginPlaylist.toRealPath()), "tidal", user.id, any())
        }
    }
}
