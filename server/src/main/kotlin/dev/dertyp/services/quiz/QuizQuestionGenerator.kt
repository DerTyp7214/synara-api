package dev.dertyp.services.quiz

import dev.dertyp.data.ListeningStats
import dev.dertyp.data.QuizQuestionType
import dev.dertyp.data.StatsPeriod
import dev.dertyp.data.TopArtistEntry
import dev.dertyp.data.TopSongEntry
import java.time.Instant
import java.time.Month
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToLong

data class QuizDraftOption(val title: String, val artist: String?, val coverId: UUID?)

data class QuizDraftQuestion(
    val type: QuizQuestionType,
    val prompt: String,
    val clipSongId: UUID?,
    val clipRequired: Boolean,
    val options: List<QuizDraftOption>,
    val correct: Int,
)

class QuizTypeShape(val maxQuestions: Int, val options: Int, val clip: Boolean, val covers: Boolean)

class QuizQuestionInput(
    val stats: ListeningStats,
    val types: Set<QuizQuestionType>,
    val period: StatsPeriod,
    val zone: ZoneId,
    val playableSongs: Set<UUID>,
    val songArtists: Map<UUID, Set<UUID>>,
)

object QuizQuestionGenerator {
    const val MIN_QUESTIONS = 5
    const val OPTION_COUNT = 4
    const val NAME_THAT_SONG_COUNT = 4
    const val NAME_THAT_SONG_POOL = 20
    const val PLAYED_MORE_COUNT = 2
    const val PLAYED_MORE_POOL = 30
    const val PLAYED_MORE_OPTION_COUNT = 2
    const val DISTRACTOR_SKIP = 3
    const val DISTRACTOR_POOL = 30
    const val MIN_MINUTES = 20L

    val ORDER = listOf(
        QuizQuestionType.TOP_ARTIST,
        QuizQuestionType.SONG_OF_PERIOD,
        QuizQuestionType.NAME_THAT_SONG,
        QuizQuestionType.PLAYED_MORE,
        QuizQuestionType.LISTEN_TIME_OF_DAY,
        QuizQuestionType.BIGGEST_DISCOVERY,
        QuizQuestionType.MINUTES_LISTENED,
    )

    enum class DayPart(val title: String, val hours: Set<Int>) {
        MORNING("Morning", (5..11).toSet()),
        AFTERNOON("Afternoon", (12..16).toSet()),
        EVENING("Evening", (17..21).toSet()),
        NIGHT("Night", (22..23).toSet() + (0..4).toSet()),
    }

    private val minuteMultipliers = listOf(0.5, 0.75, 1.25, 1.5)

    fun shape(type: QuizQuestionType): QuizTypeShape = when (type) {
        QuizQuestionType.TOP_ARTIST -> QuizTypeShape(1, OPTION_COUNT, clip = true, covers = true)
        QuizQuestionType.SONG_OF_PERIOD -> QuizTypeShape(1, OPTION_COUNT, clip = false, covers = true)
        QuizQuestionType.NAME_THAT_SONG -> QuizTypeShape(NAME_THAT_SONG_COUNT, OPTION_COUNT, clip = true, covers = true)
        QuizQuestionType.PLAYED_MORE -> QuizTypeShape(PLAYED_MORE_COUNT, PLAYED_MORE_OPTION_COUNT, clip = false, covers = true)
        QuizQuestionType.LISTEN_TIME_OF_DAY -> QuizTypeShape(1, DayPart.entries.size, clip = false, covers = false)
        QuizQuestionType.BIGGEST_DISCOVERY -> QuizTypeShape(1, OPTION_COUNT, clip = true, covers = true)
        QuizQuestionType.MINUTES_LISTENED -> QuizTypeShape(1, OPTION_COUNT, clip = false, covers = false)
    }

    fun generate(input: QuizQuestionInput): List<QuizDraftQuestion> {
        val usedClips = mutableSetOf<UUID>()
        val label = periodLabel(input.period, input.zone)
        var topArtist: TopArtistEntry? = null
        return ORDER.filter { it in input.types }.flatMap { type ->
            when (type) {
                QuizQuestionType.TOP_ARTIST -> listOfNotNull(
                    topArtistQuestion(input, label, usedClips)?.also { topArtist = input.stats.topArtists.first() }
                )
                QuizQuestionType.SONG_OF_PERIOD -> listOfNotNull(songOfPeriodQuestion(input, label))
                QuizQuestionType.NAME_THAT_SONG -> nameThatSongQuestions(input, usedClips)
                QuizQuestionType.PLAYED_MORE -> playedMoreQuestions(input)
                QuizQuestionType.LISTEN_TIME_OF_DAY -> listOfNotNull(timeOfDayQuestion(input))
                QuizQuestionType.BIGGEST_DISCOVERY -> listOfNotNull(discoveryQuestion(input, label, topArtist, usedClips))
                QuizQuestionType.MINUTES_LISTENED -> listOfNotNull(minutesQuestion(input))
            }
        }
    }

    fun periodLabel(period: StatsPeriod, zone: ZoneId): String = when (period) {
        is StatsPeriod.Calendar -> period.month
            ?.let { "${Month.of(it).getDisplayName(TextStyle.FULL, Locale.ENGLISH)} ${period.year}" }
            ?: period.year.toString()
        is StatsPeriod.Custom -> {
            val format = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH).withZone(zone)
            "${format.format(Instant.ofEpochMilli(period.start))} – ${format.format(Instant.ofEpochMilli(period.end - 1))}"
        }
        StatsPeriod.AllTime -> "all time"
    }

    private fun minutesPhrase(period: StatsPeriod, label: String): String = when (period) {
        is StatsPeriod.Calendar -> "in $label"
        is StatsPeriod.Custom -> "from $label"
        StatsPeriod.AllTime -> "in total"
    }

    private fun topArtistQuestion(input: QuizQuestionInput, label: String, usedClips: MutableSet<UUID>): QuizDraftQuestion? {
        val artists = input.stats.topArtists
        val correct = artists.firstOrNull() ?: return null
        val distractors = distractors(artists.drop(1), correct, ::artistOption) ?: return null
        val clip = artistClip(input, correct)?.also(usedClips::add)
        return question(QuizQuestionType.TOP_ARTIST, "Who was my most played artist of $label?", clip, false, artistOption(correct), distractors)
    }

    private fun songOfPeriodQuestion(input: QuizQuestionInput, label: String): QuizDraftQuestion? {
        val songs = input.stats.topSongs
        val correct = songs.firstOrNull() ?: return null
        val distractors = distractors(songs.drop(1), correct, ::songOption) ?: return null
        return question(QuizQuestionType.SONG_OF_PERIOD, "What was my song of $label?", null, false, songOption(correct), distractors)
    }

    private fun nameThatSongQuestions(input: QuizQuestionInput, usedClips: MutableSet<UUID>): List<QuizDraftQuestion> {
        val songs = input.stats.topSongs
        val candidates = songs.take(NAME_THAT_SONG_POOL)
            .filter { it.songId != null && it.songId in input.playableSongs && it.songId !in usedClips }
            .shuffled()
        return candidates.asSequence().mapNotNull { correct ->
            val others = songs.filter { it !== correct }.shuffled()
            val distractors = distinctOptions(others.map(::songOption), songOption(correct)).take(OPTION_COUNT - 1)
            if (distractors.size < OPTION_COUNT - 1) return@mapNotNull null
            val songId = correct.songId ?: return@mapNotNull null
            usedClips.add(songId)
            question(QuizQuestionType.NAME_THAT_SONG, "Which song is this?", songId, true, songOption(correct), distractors)
        }.take(NAME_THAT_SONG_COUNT).toList()
    }

    private fun playedMoreQuestions(input: QuizQuestionInput): List<QuizDraftQuestion> {
        val pool = input.stats.topSongs.take(PLAYED_MORE_POOL).shuffled()
        val used = mutableSetOf<Int>()
        val questions = mutableListOf<QuizDraftQuestion>()
        for (i in pool.indices) {
            if (questions.size >= PLAYED_MORE_COUNT) break
            if (i in used) continue
            val first = pool[i]
            val partner = pool.indices.firstOrNull { j ->
                j > i && j !in used && pool[j].listenCount != first.listenCount &&
                    optionKey(songOption(pool[j])) != optionKey(songOption(first))
            } ?: continue
            used += i
            used += partner
            val second = pool[partner]
            val winner = if (first.listenCount > second.listenCount) first else second
            val loser = if (winner === first) second else first
            questions += question(QuizQuestionType.PLAYED_MORE, "Which did I play more?", null, false, songOption(winner), listOf(songOption(loser)))
        }
        return questions
    }

    private fun timeOfDayQuestion(input: QuizQuestionInput): QuizDraftQuestion? {
        val hours = input.stats.listenClock.hourOfDay
        val totals = DayPart.entries.map { part -> part.hours.sumOf { hours.getOrNull(it) ?: 0L } }
        if (totals.sum() <= 0L) return null
        val best = totals.indices.maxBy { totals[it] }
        return QuizDraftQuestion(
            type = QuizQuestionType.LISTEN_TIME_OF_DAY,
            prompt = "When do I listen to music the most?",
            clipSongId = null,
            clipRequired = false,
            options = DayPart.entries.map { QuizDraftOption(it.title, null, null) },
            correct = best,
        )
    }

    private fun discoveryQuestion(
        input: QuizQuestionInput,
        label: String,
        topArtist: TopArtistEntry?,
        usedClips: MutableSet<UUID>,
    ): QuizDraftQuestion? {
        val discovered = input.stats.discoveries.artists
        val correct = discovered.firstOrNull() ?: return null
        if (topArtist != null && sameArtist(topArtist, correct)) return null
        val pool = discovered.drop(1) + input.stats.topArtists.filterNot { artist -> discovered.any { sameArtist(it, artist) } }
        val distractors = distractors(pool, correct, ::artistOption) ?: return null
        val clip = artistClip(input, correct)?.takeIf { it !in usedClips }?.also(usedClips::add)
        return question(QuizQuestionType.BIGGEST_DISCOVERY, "Who was my biggest new find of $label?", clip, false, artistOption(correct), distractors)
    }

    private fun minutesQuestion(input: QuizQuestionInput): QuizDraftQuestion? {
        val minutes = (input.stats.listenedMs / 60_000.0).roundToLong()
        if (minutes < MIN_MINUTES) return null
        val label = periodLabel(input.period, input.zone)
        val wrong = minuteMultipliers.shuffled().take(OPTION_COUNT - 1).map { (minutes * it).roundToLong() }
        if ((wrong + minutes).toSet().size < OPTION_COUNT) return null
        return question(
            QuizQuestionType.MINUTES_LISTENED,
            "How many minutes of music did I listen to ${minutesPhrase(input.period, label)}?",
            null,
            false,
            minutesOption(minutes),
            wrong.map(::minutesOption),
        )
    }

    private fun minutesOption(minutes: Long) = QuizDraftOption(String.format(Locale.ENGLISH, "%,d minutes", minutes), null, null)

    private fun artistClip(input: QuizQuestionInput, artist: TopArtistEntry): UUID? {
        val artistId = artist.artistId ?: return null
        return (input.stats.topSongs + input.stats.discoveries.songs)
            .mapNotNull { it.songId }
            .firstOrNull { it in input.playableSongs && artistId in input.songArtists[it].orEmpty() }
    }

    private fun sameArtist(a: TopArtistEntry, b: TopArtistEntry): Boolean =
        if (a.artistId != null || b.artistId != null) a.artistId == b.artistId else optionKey(artistOption(a)) == optionKey(artistOption(b))

    private fun <T> distractors(pool: List<T>, correct: T, toOption: (T) -> QuizDraftOption): List<QuizDraftOption>? {
        val further = pool.drop(DISTRACTOR_SKIP - 1).take(DISTRACTOR_POOL).shuffled()
        val near = pool.take(DISTRACTOR_SKIP - 1).shuffled()
        val picked = distinctOptions((further + near).map(toOption), toOption(correct)).take(OPTION_COUNT - 1)
        return picked.takeIf { it.size == OPTION_COUNT - 1 }
    }

    private fun distinctOptions(options: List<QuizDraftOption>, correct: QuizDraftOption): List<QuizDraftOption> {
        val seen = mutableSetOf(optionKey(correct))
        return options.filter { seen.add(optionKey(it)) }
    }

    private fun optionKey(option: QuizDraftOption): String =
        option.title.trim().lowercase(Locale.ROOT) + "\u0000" + option.artist.orEmpty().trim().lowercase(Locale.ROOT)

    private fun songOption(song: TopSongEntry) = QuizDraftOption(song.title, song.artistName, song.coverId)

    private fun artistOption(artist: TopArtistEntry) = QuizDraftOption(artist.name, null, artist.imageId)

    private fun question(
        type: QuizQuestionType,
        prompt: String,
        clip: UUID?,
        clipRequired: Boolean,
        correct: QuizDraftOption,
        distractors: List<QuizDraftOption>,
    ): QuizDraftQuestion {
        val options = (distractors + correct).shuffled()
        return QuizDraftQuestion(type, prompt, clip, clipRequired, options, options.indexOf(correct))
    }
}
