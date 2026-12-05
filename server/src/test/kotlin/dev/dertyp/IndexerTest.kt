package dev.dertyp

import dev.dertyp.services.ImageService
import dev.dertyp.services.SongService
import dev.dertyp.services.StorageService
import dev.dertyp.services.UserPlaylistService
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createDirectories
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class IndexerTest {
    @AfterEach
    fun tearDown() {
        stopKoin()
    }

    @Test
    fun `a full index and a queued index never write a batch at the same time`(@TempDir dir: Path): Unit =
        runBlocking {
            startKoin { modules(module { single { mockk<UserPlaylistService>(relaxed = true) } }) }
            val tracks = dir.resolve("tracks").createDirectories()
            val playlists = dir.resolve("playlists").createDirectories()
            val storageService = mockk<StorageService>(relaxed = true)
            every { storageService.tracksPath } returns tracks.toString()
            every { storageService.playlistsPath } returns playlists.toString()
            every { storageService.secondaryTracksPaths } returns emptyList()

            val songService = mockk<SongService>()
            val running = AtomicInteger()
            val maxRunning = AtomicInteger()
            val calls = AtomicInteger()
            val firstEntered = CompletableDeferred<Unit>()
            val secondEntered = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            coEvery { songService.createBatch(any()) } coAnswers {
                maxRunning.accumulateAndGet(running.incrementAndGet(), ::maxOf)
                if (calls.incrementAndGet() == 1) {
                    firstEntered.complete(Unit)
                    releaseFirst.await()
                } else {
                    secondEntered.complete(Unit)
                }
                running.decrementAndGet()
                emptyMap()
            }

            val indexer = Indexer(songService, mockk<ImageService>(relaxed = true), storageService, mockk(relaxed = true))
            val fullIndex = async(Dispatchers.IO) { indexer.start(UUID.randomUUID()) {} }
            withTimeout(10.seconds) { firstEntered.await() }

            val queued = indexer.queue(listOf(tracks), emptyList(), "core", null) {}
            assertNull(withTimeoutOrNull(500.milliseconds) { secondEntered.await() })

            releaseFirst.complete(Unit)
            withTimeout(10.seconds) {
                fullIndex.await()
                queued.await()
            }

            assertEquals(2, calls.get())
            assertEquals(1, maxRunning.get())
        }
}
