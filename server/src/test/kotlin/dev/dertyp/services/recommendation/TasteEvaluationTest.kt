package dev.dertyp.services.recommendation

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sqrt
import kotlin.random.Random

class TasteEvaluationTest {
    private val random = Random(11)

    private fun gaussian(): Double {
        val u = 1.0 - random.nextDouble()
        val v = random.nextDouble()
        return sqrt(-2.0 * ln(u)) * cos(2.0 * Math.PI * v)
    }

    private fun unit(v: FloatArray): FloatArray {
        val norm = sqrt(v.sumOf { (it * it).toDouble() }).toFloat()
        return FloatArray(v.size) { v[it] / norm }
    }

    private fun direction(): FloatArray = unit(FloatArray(DIM) { gaussian().toFloat() })

    private fun jitter(center: FloatArray, spread: Double): FloatArray =
        unit(FloatArray(center.size) { center[it] + (gaussian() * spread).toFloat() })

    private fun style(center: FloatArray, featureMean: DoubleArray, count: Int): List<TasteSong> = List(count) {
        val vector = jitter(center, SPREAD)
        TasteSong(
            UUID(random.nextLong(), random.nextLong()),
            vector,
            jitter(vector, SPREAD),
            DoubleArray(featureMean.size) { f -> featureMean[f] + gaussian() * 0.3 },
        )
    }

    private fun featureMean(): DoubleArray = DoubleArray(TasteRanker.FEATURE_COUNT) { random.nextDouble(-2.0, 2.0) }

    @Test
    fun `multi-centroid ranking finds held-out songs of two styles that a single centroid misses`() {
        val trap = direction()
        val metal = direction()
        val trapSongs = style(trap, featureMean(), 25)
        val metalSongs = style(metal, featureMean(), 25)
        val inBetween = style(unit(FloatArray(DIM) { trap[it] + metal[it] }), featureMean(), 200)
        val others = List(4) { style(direction(), featureMean(), 100) }.flatten()
        val superLiked = (trapSongs.take(20) + metalSongs.take(20)).map { it.id }

        val evaluation = TasteEvaluator(trapSongs + metalSongs + inBetween + others).evaluate(superLiked)
        evaluation.write("synthetic", "Taste ranking evaluation, synthetic library")

        assertEquals(TasteEvaluator.CONFIGS.size, evaluation.scores.size)
        assertEquals(8, evaluation.heldOutPerSplit)
        evaluation.scores.filter { it.config.multiCentroid }.forEach { score ->
            assertTrue(score.recallAt50 >= 0.9, "${score.config.label} recall@50 ${score.recallAt50}")
        }
        val single = evaluation.score(TasteEvaluator.WHOLE_SINGLE)
        val multi = evaluation.score(TasteEvaluator.BLEND_MULTI)
        assertTrue(single.recallAt50 < multi.recallAt50, "single ${single.recallAt50} multi ${multi.recallAt50}")
        assertTrue(single.meanRank > multi.meanRank, "single ${single.meanRank} multi ${multi.meanRank}")
    }

    companion object {
        private const val DIM = 64
        private const val SPREAD = 0.03
    }
}
