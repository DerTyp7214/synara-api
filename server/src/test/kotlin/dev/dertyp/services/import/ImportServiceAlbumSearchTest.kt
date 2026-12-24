package dev.dertyp.services.import

import dev.dertyp.core.getMetadataProvider
import dev.dertyp.services.jobs.JobService
import dev.dertyp.services.metadata.IMetadataService
import dev.dertyp.services.metadata.MetadataService
import io.ktor.server.application.ApplicationCall
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ImportServiceAlbumSearchTest {
    private val queueStore = mockk<ImportQueueStore>(relaxed = true) {
        coEvery { load() } returns emptyList()
    }
    private val service = ImportService(
        mockk(relaxed = true), mockk(), mockk(), mockk(), mockk(), JobService(), queueStore, mockk()
    )
    private val call = mockk<ApplicationCall>()
    private val metadata = mockk<MetadataService>()

    private fun album(id: String, trackCount: Int = 12) = IMetadataService.Album(
        id = id,
        title = "Album $id",
        artists = listOf("Artist A", "Artist B"),
        trackCount = trackCount,
        releaseDate = LocalDate.of(2024, 5, 17),
        images = listOf(
            IMetadataService.Image("https://img/$id/640", 640, 640),
            IMetadataService.Image("https://img/$id/1280", 1280, 1280),
        ),
        barcode = "0123456789012",
        explicit = true,
        albumType = "ep",
    )

    @BeforeEach
    fun setup() {
        mockkStatic("dev.dertyp.core.CallKt")
        every { call.getMetadataProvider(IMetadataService.MetadataType.tidal) } returns metadata
    }

    @AfterEach
    fun tearDown() {
        unmockkStatic("dev.dertyp.core.CallKt")
    }

    @Test
    fun `album hits are mapped to import albums`() = runBlocking {
        coEvery { metadata.searchAlbums("query", 50, any(), any()) } returns listOf(album("1"))

        val result = service.searchAlbums(call, "query", null, null, 50).single()

        assertEquals("1", result.id)
        assertEquals("Album 1", result.title)
        assertEquals(listOf("Artist A", "Artist B"), result.artists)
        assertEquals(mapOf(640 to "https://img/1/640", 1280 to "https://img/1/1280"), result.cover)
        assertEquals(LocalDate.of(2024, 5, 17), result.releaseDate)
        assertEquals(12, result.trackCount)
        assertEquals(true, result.explicit)
        assertEquals("ep", result.albumType)
        assertEquals("0123456789012", result.upc)
    }

    @Test
    fun `an unknown track count is reported as null`() = runBlocking {
        coEvery { metadata.searchAlbums("query", 50, any(), any()) } returns listOf(album("1", trackCount = 0))

        assertNull(service.searchAlbums(call, "query", null, null, 50).single().trackCount)
    }

    @Test
    fun `results are capped at count in search order`() = runBlocking {
        coEvery { metadata.searchAlbums("query", 2, any(), any()) } returns listOf(album("3"), album("1"), album("2"))

        assertEquals(listOf("3", "1"), service.searchAlbums(call, "query", null, null, 2).map { it.id })
    }

    @Test
    fun `title and artist build the query like the track search`() = runBlocking {
        coEvery { metadata.searchAlbums(any<String>(), any(), any(), any()) } returns emptyList<IMetadataService.Album>()

        service.searchAlbums(call, null, "Title", "Artist", 10)
        service.searchAlbums(call, null, "Title", null, 10)

        coVerify { metadata.searchAlbums("Title - Artist", 10, any(), any()) }
        coVerify { metadata.searchAlbums("Title", 10, any(), any()) }
    }

    @Test
    fun `no query searches nothing`() = runBlocking {
        assertTrue(service.searchAlbums(call, null, null, "Artist", 10).isEmpty())
        coVerify(exactly = 0) { metadata.searchAlbums(any<String>(), any(), any(), any()) }
    }

    @Test
    fun `a missing Tidal metadata provider fails like the track search`() {
        every { call.getMetadataProvider(IMetadataService.MetadataType.tidal) } returns null

        assertFailsWith<IllegalStateException> {
            runBlocking { service.searchAlbums(call, "query", null, null, 10) }
        }
    }
}
