package dev.dertyp.services

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.UUID

class CreditedArtistIdsTest {
    @Test
    fun `each artist is linked once, in credit order`() {
        val a = UUID.randomUUID()
        val b = UUID.randomUUID()
        val c = UUID.randomUUID()
        val ids = mapOf("A" to listOf(a), "B" to listOf(b, c), "Alias of A" to listOf(a))

        assertEquals(listOf(a, b, c), creditedArtistIds(listOf("A", "B", "A", "Alias of A", "Unknown", "B"), ids))
    }

    @Test
    fun `a credit repeating one artist yields that artist once`() {
        val a = UUID.randomUUID()
        assertEquals(listOf(a), creditedArtistIds(listOf("Silas Hawke", "Silas Hawke"), mapOf("Silas Hawke" to listOf(a))))
    }
}
