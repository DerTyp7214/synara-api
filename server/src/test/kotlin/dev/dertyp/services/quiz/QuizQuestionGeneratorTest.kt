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
        listenedMs: Long = 0,
        hourOfDay: List<Long> = List(24) { 0L },
    ) = ListeningStats(
        range = null,
        timezone = "UTC",
        rangeStart = 0,
        rangeEnd = 1,
        listenCount = 0,
        listenedMs = listenedMs,
        comparison = null,
        uniqueSongs = songs.size,
        uniqueArtists = artists.size,
        uniqueAlbums = 0,
        topSongs = songs,
        topArtists = artists,
        topAlbums = emptyList(),
        listenClock = ListenClock(hourOfDay, List(7) { 0L }),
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
            input(stats(songs, artists), setOf(QuizQuestionType.TOP_ARTIST, QuizQuestionType.NAME_THAT_SONG), playable),
            1,
        )

        assertEquals(listOf(QuizQuestionType.TOP_ARTIST) + List(4) { QuizQuestionType.NAME_THAT_SONG }, questions.map { it.type })
        assertTrue(questions.all { it.variants.size == 1 })
        val top = questions.first()
        val topVariant = top.variants.single()
        assertEquals("Who was my most played artist of March 2025?", top.prompt)
        assertEquals("Artist 0", topVariant.options[topVariant.correct].title)
        assertEquals(songIds[0], topVariant.clipSongId)
        val named = questions.drop(1).map { it.variants.single() }
        assertTrue(named.all { it.clipRequired && it.clipSongId in playable && it.clipSongId != songIds[0] })
        assertEquals(4, named.mapNotNull { it.clipSongId }.distinct().size)
        named.forEach { variant ->
            val index = songIds.indexOf(variant.clipSongId)
            assertEquals("Song $index", variant.options[variant.correct].title)
            assertEquals(4, variant.options.map { it.title }.distinct().size)
        }
        assertTrue(questions.flatMap { it.variants }.all { it.correct in it.options.indices && it.options.size == 4 })
    }

    @Test
    fun `ample pools give every question type its variants without reusing a song`() {
        val songs = songIds.mapIndexed { index, id -> TopSongEntry(id, "Song $index", "Artist ${index % 10}", null, null, 100L - index) }
        val artists = artistIds.mapIndexed { index, id -> TopArtistEntry(id, "Artist $index", null, 50L - index) }
        val discovered = artists[5]

        val questions = QuizQuestionGenerator.generate(
            input(
                stats(songs, artists, listOf(discovered), listenedMs = 120 * 60_000L, hourOfDay = List(24) { it.toLong() }),
                QuizQuestionType.entries.toSet(),
                songIds.toSet(),
            ),
            3,
        )

        val byType = questions.groupBy { it.type }
        assertEquals(QuizQuestionType.entries.toSet(), byType.keys)
        assertEquals(3, byType.getValue(QuizQuestionType.TOP_ARTIST).single().variants.size)
        assertEquals(listOf(3, 3, 3, 3), byType.getValue(QuizQuestionType.NAME_THAT_SONG).map { it.variants.size })
        assertEquals(listOf(3, 3), byType.getValue(QuizQuestionType.PLAYED_MORE).map { it.variants.size })
        assertTrue(byType.getValue(QuizQuestionType.BIGGEST_DISCOVERY).single().variants.size in 1..3)
        listOf(QuizQuestionType.SONG_OF_PERIOD, QuizQuestionType.LISTEN_TIME_OF_DAY, QuizQuestionType.MINUTES_LISTENED).forEach { type ->
            assertEquals(1, byType.getValue(type).single().variants.size)
        }

        val clips = questions.flatMap { it.variants }.mapNotNull { it.clipSongId }
        assertEquals(clips.size, clips.distinct().size)
        val top = byType.getValue(QuizQuestionType.TOP_ARTIST).single().variants
        assertTrue(top.all { variant -> variant.options[variant.correct].title == "Artist 0" && songIds.indexOf(variant.clipSongId) % 10 == 0 })
        val discovery = byType.getValue(QuizQuestionType.BIGGEST_DISCOVERY).single().variants
        assertTrue(discovery.all { variant -> variant.options[variant.correct].title == "Artist 5" && songIds.indexOf(variant.clipSongId) % 10 == 5 })
        byType.getValue(QuizQuestionType.NAME_THAT_SONG).flatMap { it.variants }.forEach { variant ->
            val index = songIds.indexOf(variant.clipSongId)
            assertTrue(variant.clipRequired && index in 0 until QuizQuestionGenerator.NAME_THAT_SONG_POOL)
            assertEquals("Song $index", variant.options[variant.correct].title)
        }
        val pairs = byType.getValue(QuizQuestionType.PLAYED_MORE).flatMap { it.variants }
        val pairSongs = pairs.flatMap { variant -> variant.options.map { it.title } }
        assertEquals(pairSongs.size, pairSongs.distinct().size)
        pairs.forEach { variant ->
            val counts = variant.options.map { option -> songs.single { it.title == option.title }.listenCount }
            assertEquals(counts.max(), counts[variant.correct])
        }
        assertTrue(questions.flatMap { it.variants }.all { it.correct in it.options.indices })
    }

    @Test
    fun `small pools give fewer variants but keep the questions`() {
        val songs = songIds.take(6).mapIndexed { index, id -> TopSongEntry(id, "Song $index", "Artist $index", null, null, 100L - index) }
        val artists = artistIds.mapIndexed { index, id -> TopArtistEntry(id.takeIf { index > 0 }, "Artist $index", null, 50L - index) }

        val questions = QuizQuestionGenerator.generate(
            input(
                stats(songs, artists),
                setOf(QuizQuestionType.TOP_ARTIST, QuizQuestionType.NAME_THAT_SONG, QuizQuestionType.PLAYED_MORE),
                songIds.take(6).toSet(),
            ),
            3,
        )

        val byType = questions.groupBy { it.type }
        val top = byType.getValue(QuizQuestionType.TOP_ARTIST).single().variants.single()
        assertEquals(null, top.clipSongId)
        assertEquals("Artist 0", top.options[top.correct].title)
        val named = byType.getValue(QuizQuestionType.NAME_THAT_SONG)
        assertEquals(listOf(2, 2, 1, 1), named.map { it.variants.size })
        val namedClips = named.flatMap { it.variants }.mapNotNull { it.clipSongId }
        assertEquals(6, namedClips.distinct().size)
        assertEquals(listOf(2, 1), byType.getValue(QuizQuestionType.PLAYED_MORE).map { it.variants.size })
    }

    @Test
    fun `types without data are skipped`() {
        val songs = (0 until 3).map { TopSongEntry(null, "Song $it", null, null, null, 10L - it) }
        val artists = artistIds.mapIndexed { index, id -> TopArtistEntry(id, "Artist $index", null, 50L - index) }

        val questions = QuizQuestionGenerator.generate(
            input(stats(songs, artists, discoveredArtists = artists.take(1)), QuizQuestionType.entries.toSet(), emptySet()),
            3,
        )

        assertEquals(listOf(QuizQuestionType.TOP_ARTIST, QuizQuestionType.PLAYED_MORE), questions.map { it.type })
    }
}
