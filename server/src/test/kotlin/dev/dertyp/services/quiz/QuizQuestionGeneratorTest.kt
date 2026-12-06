package dev.dertyp.services.quiz

import dev.dertyp.data.*
import org.junit.jupiter.api.Test
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class QuizQuestionGeneratorTest {
    private val songIds = List(30) { UUID.randomUUID() }
    private val artistIds = List(10) { UUID.randomUUID() }

    private fun stats(
        songs: List<TopSongEntry>,
        artists: List<TopArtistEntry>,
        discoveredArtists: List<TopArtistEntry> = emptyList(),
    ) = ListeningStats(
        range = null,
        timezone = "UTC",
        rangeStart = 0,
        rangeEnd = 1,
        listenCount = 0,
        listenedMs = 0,
        comparison = null,
        uniqueSongs = songs.size,
        uniqueArtists = artists.size,
        uniqueAlbums = 0,
        topSongs = songs,
        topArtists = artists,
        topAlbums = emptyList(),
        listenClock = ListenClock(List(24) { 0L }, List(7) { 0L }),
        streaks = ListeningStreaks(0, 0),
        discoveries = Discoveries(emptyList(), discoveredArtists),
    )

    private fun input(stats: ListeningStats, types: Set<QuizQuestionType>, playable: Set<UUID>) = QuizQuestionInput(
        stats = stats,
        types = types,
        period = StatsPeriod.Calendar(2025, 3),
        zone = ZoneOffset.UTC,
        playableSongs = playable,
        songArtists = songIds.withIndex().associate { (index, id) -> id to setOf(artistIds[index % artistIds.size]) },
    )

    @Test
    fun `name that song uses playable songs only and the top artist gets a clip of their song`() {
        val songs = songIds.mapIndexed { index, id ->
            TopSongEntry(id.takeIf { index % 2 == 0 }, "Song $index", "Artist ${index % 10}", null, null, 100L - index)
        }
        val artists = artistIds.mapIndexed { index, id -> TopArtistEntry(id, "Artist $index", null, 50L - index) }
        val playable = songIds.filterIndexed { index, _ -> index % 2 == 0 }.toSet()

        val questions = QuizQuestionGenerator.generate(
            input(stats(songs, artists), setOf(QuizQuestionType.TOP_ARTIST, QuizQuestionType.NAME_THAT_SONG), playable)
        )

        assertEquals(listOf(QuizQuestionType.TOP_ARTIST) + List(4) { QuizQuestionType.NAME_THAT_SONG }, questions.map { it.type })
        val top = questions.first()
        assertEquals("Who was my most played artist of March 2025?", top.prompt)
        assertEquals("Artist 0", top.options[top.correct].title)
        assertEquals(songIds[0], top.clipSongId)
        val named = questions.drop(1)
        assertTrue(named.all { it.clipRequired && it.clipSongId in playable && it.clipSongId != songIds[0] })
        assertEquals(4, named.mapNotNull { it.clipSongId }.distinct().size)
        named.forEach { question ->
            val index = songIds.indexOf(question.clipSongId)
            assertEquals("Song $index", question.options[question.correct].title)
            assertEquals(4, question.options.map { it.title }.distinct().size)
        }
        assertTrue(questions.all { it.correct in it.options.indices && it.options.size == 4 })
    }

    @Test
    fun `types without data are skipped`() {
        val songs = (0 until 3).map { TopSongEntry(null, "Song $it", null, null, null, 10L - it) }
        val artists = artistIds.mapIndexed { index, id -> TopArtistEntry(id, "Artist $index", null, 50L - index) }

        val questions = QuizQuestionGenerator.generate(
            input(stats(songs, artists, discoveredArtists = artists.take(1)), QuizQuestionType.entries.toSet(), emptySet())
        )

        assertEquals(listOf(QuizQuestionType.TOP_ARTIST, QuizQuestionType.PLAYED_MORE), questions.map { it.type })
    }
}
