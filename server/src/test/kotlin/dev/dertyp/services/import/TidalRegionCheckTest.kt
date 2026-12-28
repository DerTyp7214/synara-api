package dev.dertyp.services.import

import dev.dertyp.services.import.FakeTidalCatalog.Companion.track
import dev.dertyp.services.metadata.IMetadataService
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class TidalRegionCheckTest {
    private val log = mutableListOf<String>()

    private fun source(id: String, title: String, isrc: String?, albumId: String = "100", albumTitle: String = "Ferdinand") =
        IMetadataService.Track(
            id = id,
            title = title,
            artists = listOf("Artist"),
            duration = 170.seconds,
            images = emptyList(),
            albumId = albumId,
            albumTitle = albumTitle,
            isrc = isrc
        )

    @Test
    fun `streamable tracks need no further lookups`() = runBlocking {
        val catalog = FakeTidalCatalog(availability = mapOf("1" to true, "2" to true))

        val report = TidalRegionCheck(catalog).check(listOf(source("1", "One", "ISRC1"), source("2", "Two", "ISRC2"))) { log += it }

        assertEquals(TidalRegionCheck.Outcome.Streamable, report.outcome("1"))
        assertEquals(TidalRegionCheck.Outcome.Streamable, report.outcome("2"))
        assertEquals(0, report.blocked)
        assertEquals(listOf(listOf("1", "2")), catalog.streamabilityCalls)
        assertTrue(catalog.isrcCalls.isEmpty())
        assertTrue(catalog.searchCalls.isEmpty())
    }

    @Test
    fun `only the tracks that are not licensed are looked up and replaced by a licensed same ISRC copy`() = runBlocking {
        val catalog = FakeTidalCatalog(
            availability = mapOf("1" to false, "2" to true),
            albums = mapOf("100" to listOf(track(1, "One", false, 100, "Ferdinand", "ISRC1", trackNumber = 4, volumeNumber = 2))),
            byIsrc = mapOf(
                "ISRC1" to listOf(
                    track(1, "One", false, 100, "Ferdinand", "ISRC1"),
                    track(50, "One", true, 500, "One (Single)", "ISRC1"),
                    track(60, "One", true, 600, "Ferdinand", "ISRC1"),
                    track(70, "One", false, 700, "Ferdinand (Deluxe)", "ISRC1"),
                )
            )
        )

        val report = TidalRegionCheck(catalog).check(listOf(source("1", "One", "ISRC1"), source("2", "Two", "ISRC2"))) { log += it }

        val outcome = assertIs<TidalRegionCheck.Outcome.Substituted>(report.outcome("1"))
        assertEquals(60L, outcome.substitute.id)
        assertEquals(4, outcome.position?.trackNumber)
        assertEquals(2, outcome.position?.volumeNumber)
        assertEquals(TidalRegionCheck.Outcome.Streamable, report.outcome("2"))
        assertEquals(listOf("ISRC1"), catalog.isrcCalls)
        assertTrue(log.any { it == "Track 'One' (1): not licensed in DE, using Tidal track 60 from album 'Ferdinand' (600)" })
    }

    @Test
    fun `a track without a licensed copy is reported missing`() = runBlocking {
        val catalog = FakeTidalCatalog(
            availability = mapOf("1" to false),
            byIsrc = mapOf("ISRC1" to listOf(track(70, "One", false, 700, "Other", "ISRC1"))),
            search = listOf(track(80, "Something Else", true, 800, "Other"))
        )

        val report = TidalRegionCheck(catalog).check(listOf(source("1", "One", "ISRC1"))) { log += it }

        assertEquals(TidalRegionCheck.Outcome.Missing, report.outcome("1"))
        assertEquals(1, report.missing)
        assertEquals(0, report.streamable)
        assertTrue(log.any { it == "Track 'One' (1): not licensed in DE and no licensed copy found, skipping it" })
        assertTrue(log.any { it.startsWith("Streamable in DE: 0 of 1 tracks") })
    }

    @Test
    fun `without an ISRC hit the search needs the same title, artist and a duration within two seconds`() = runBlocking {
        val catalog = FakeTidalCatalog(
            availability = mapOf("1" to false),
            search = listOf(
                track(90, "One", true, 900, "Far Off", duration = 176),
                track(91, "One", true, 901, "Other Artist", artist = "Someone"),
                track(92, "One", true, 902, "Close", duration = 172),
            )
        )

        val report = TidalRegionCheck(catalog).check(listOf(source("1", "One", null))) { log += it }

        val outcome = assertIs<TidalRegionCheck.Outcome.Substituted>(report.outcome("1"))
        assertEquals(92L, outcome.substitute.id)
        assertTrue(catalog.isrcCalls.isEmpty())
    }

    @Test
    fun `tracks Tidal gives no availability for are left as they are`() = runBlocking {
        val catalog = FakeTidalCatalog(availability = mapOf("1" to true))

        val report = TidalRegionCheck(catalog).check(listOf(source("1", "One", "ISRC1"), source("2", "Two", "ISRC2"))) { log += it }

        assertEquals(null, report.outcome("2"))
        assertEquals(0, report.blocked)
    }
}
