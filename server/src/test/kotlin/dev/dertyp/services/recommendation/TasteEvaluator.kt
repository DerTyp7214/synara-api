package dev.dertyp.services.recommendation

import java.io.File
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt
import kotlin.random.Random

class TasteSong(val id: UUID, val vector: FloatArray, val peak: FloatArray?, val features: DoubleArray?)

class TasteConfig(val label: String, val peakBlend: Float, val physicsWeight: Double, val multiCentroid: Boolean)

class TasteScore(
    val config: TasteConfig,
    val recallAt50: Double,
    val recallAt200: Double,
    val meanRank: Double,
)

class TasteEvaluation(
    val songs: Int,
    val superLikes: Int,
    val heldOutPerSplit: Int,
    val splits: Int,
    val scores: List<TasteScore>,
) {
    fun score(label: String): TasteScore = scores.single { it.config.label == label }

    fun table(title: String): String = buildString {
        appendLine(title)
        appendLine("songs=$songs super-likes=$superLikes held-out per split=$heldOutPerSplit splits=$splits")
        val header = listOf("configuration", "a", "lambda", "centroids", "recall@50", "recall@200", "mean rank")
        val rows = scores.map { score ->
            listOf(
                score.config.label,
                format(score.config.peakBlend.toDouble(), 2),
                format(score.config.physicsWeight, 2),
                if (score.config.multiCentroid) "multi" else "single",
                format(score.recallAt50, 3),
                format(score.recallAt200, 3),
                format(score.meanRank, 1),
            )
        }
        val widths = header.indices.map { c -> (rows.map { it[c] } + header[c]).maxOf { it.length } }
        fun line(cells: List<String>) = cells.mapIndexed { c, cell ->
            if (c == 0) cell.padEnd(widths[c]) else cell.padStart(widths[c])
        }.joinToString(" | ")
        appendLine(line(header))
        appendLine(widths.joinToString("-+-") { "-".repeat(it) })
        rows.forEach { appendLine(line(it)) }
    }

    fun write(name: String, title: String): File {
        val text = table(title)
        println(text)
        val file = File("build/reports/taste-evaluation/$name.txt")
        file.parentFile.mkdirs()
        file.writeText(text)
        return file
    }

    private fun format(value: Double, decimals: Int): String = String.format(Locale.ROOT, "%.${decimals}f", value)
}

class TasteEvaluator(private val songs: List<TasteSong>) {
    fun evaluate(
        superLiked: Collection<UUID>,
        configs: List<TasteConfig> = CONFIGS,
        splits: Int = SPLITS,
        holdOutShare: Double = HOLD_OUT_SHARE,
    ): TasteEvaluation {
        val known = songs.mapTo(HashSet()) { it.id }
        val pool = superLiked.filter { it in known }.distinct().sorted()
        require(pool.size >= 2) { "Need at least two super-liked songs in the index, found ${pool.size}" }
        val holdCount = (pool.size * holdOutShare).roundToInt().coerceIn(1, pool.size - 1)
        val partitions = List(splits) { split ->
            val shuffled = pool.shuffled(Random(SPLIT_SEED + split))
            shuffled.take(holdCount) to shuffled.drop(holdCount).associateWith { 1f }
        }
        val scores = HashMap<TasteConfig, TasteScore>()
        configs.groupBy { it.peakBlend }.forEach { (peakBlend, group) ->
            val representer = TasteRanker(peakBlend = peakBlend)
            val index = representer.index(songs.map { TasteIndexEntry(it.id, representer.represent(it.vector, it.peak), it.features) })
            group.forEach { config -> scores[config] = score(index, config, partitions) }
        }
        return TasteEvaluation(songs.size, pool.size, holdCount, splits, configs.map { scores.getValue(it) })
    }

    private fun score(
        index: TasteIndex,
        config: TasteConfig,
        partitions: List<Pair<List<UUID>, Map<UUID, Float>>>,
    ): TasteScore {
        val ranker = TasteRanker(config.peakBlend, config.physicsWeight)
        val recall50 = ArrayList<Double>()
        val recall200 = ArrayList<Double>()
        val ranks = ArrayList<Int>()
        partitions.forEach { (heldOut, seeds) ->
            val clusters = if (config.multiCentroid) ranker.clusterSeeds(index, seeds) else ranker.singleCluster(index, seeds)
            val ranking = ranker.rank(index, clusters, seeds.keys, index.ids.size)
            val positions = HashMap<UUID, Int>(ranking.size).also { map ->
                ranking.forEachIndexed { i, id -> map[id] = i + 1 }
            }
            val heldRanks = heldOut.map { positions[it] ?: (ranking.size + 1) }
            recall50.add(heldRanks.count { it <= 50 }.toDouble() / heldRanks.size)
            recall200.add(heldRanks.count { it <= 200 }.toDouble() / heldRanks.size)
            ranks.addAll(heldRanks)
        }
        return TasteScore(config, recall50.average(), recall200.average(), ranks.average())
    }

    companion object {
        const val SPLITS = 5
        const val HOLD_OUT_SHARE = 0.2
        private const val SPLIT_SEED = 7_919

        const val WHOLE_SINGLE = "whole vector, single centroid"
        const val BLEND_SINGLE = "blend, single centroid"
        const val BLEND_MULTI = "blend, multi-centroid"

        val CONFIGS = listOf(
            TasteConfig(WHOLE_SINGLE, 1f, 0.0, false),
            TasteConfig(BLEND_SINGLE, 0.5f, 0.0, false),
            TasteConfig(BLEND_MULTI, 0.5f, 0.0, true),
            TasteConfig("blend, multi-centroid, physics 0.05", 0.5f, 0.05, true),
            TasteConfig("blend, multi-centroid, physics 0.15", 0.5f, 0.15, true),
            TasteConfig("blend, multi-centroid, physics 0.3", 0.5f, 0.3, true),
            TasteConfig("a 0.25, multi-centroid, physics 0.15", 0.25f, 0.15, true),
            TasteConfig("a 0.75, multi-centroid, physics 0.15", 0.75f, 0.15, true),
        )
    }
}
