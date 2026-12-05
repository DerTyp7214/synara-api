package dev.dertyp.services.recommendation

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.random.Random

class TasteRankerTest {
    private val dim = 8
    private val noise = Random(7)

    private fun near(axis: Int): FloatArray {
        val v = FloatArray(dim) { (noise.nextFloat() - 0.5f) * 0.1f }
        v[axis] += 1f
        val norm = sqrt(v.sumOf { (it * it).toDouble() }).toFloat()
        return FloatArray(dim) { v[it] / norm }
    }

    private fun axis(axis: Int): FloatArray = FloatArray(dim).also { it[axis] = 1f }

    private fun dominantAxis(v: FloatArray): Int = v.indices.maxBy { v[it] }

    private fun entries(vararg groups: Pair<Int, Int>): List<TasteIndexEntry> =
        groups.flatMap { (axis, count) -> List(count) { TasteIndexEntry(UUID.randomUUID(), near(axis), null) } }

    @Test
    fun `k-means finds the seed clusters with equal shares`() {
        val ranker = TasteRanker()
        val index = ranker.index(entries(0 to 6, 1 to 6, 2 to 6))

        val clusters = ranker.clusterSeeds(index, index.ids.associateWith { 1f })

        assertEquals(setOf(0, 1, 2), clusters.map { dominantAxis(it.centroid) }.toSet())
        clusters.forEach { assertEquals(1.0 / 3.0, it.weight, 1e-9) }
    }

    @Test
    fun `k-means gives the same clusters on every run`() {
        val index = TasteRanker().index(entries(0 to 5, 1 to 5, 2 to 4, 3 to 4))
        val seeds = index.ids.associateWith { 1f }

        val first = TasteRanker().clusterSeeds(index, seeds)
        val second = TasteRanker().clusterSeeds(index, seeds)

        assertEquals(first.size, second.size)
        first.zip(second).forEach { (a, b) ->
            assertArrayEquals(a.centroid, b.centroid)
            assertEquals(a.weight, b.weight)
        }
    }

    @Test
    fun `a cluster below five percent of the seed weight is dropped`() {
        val ranker = TasteRanker()
        val index = ranker.index(entries(0 to 8, 1 to 8, 2 to 2))
        val minor = index.ids.takeLast(2).toSet()

        val clusters = ranker.clusterSeeds(index, index.ids.associateWith { if (it in minor) 0.1f else 1f })

        assertEquals(setOf(0, 1), clusters.map { dominantAxis(it.centroid) }.toSet())
        clusters.forEach { assertEquals(0.5, it.weight, 1e-9) }
    }

    @Test
    fun `a single cluster averages all seeds`() {
        val ranker = TasteRanker()
        val index = ranker.index(entries(0 to 3, 1 to 3))

        val clusters = ranker.singleCluster(index, index.ids.associateWith { 1f })

        assertEquals(1, clusters.size)
        assertEquals(1.0, clusters[0].weight)
        assertTrue(abs(clusters[0].centroid[0] - clusters[0].centroid[1]) < 0.1f)
    }

    @Test
    fun `physics distance uses only features both sides have and floors the cluster spread`() {
        val ranker = TasteRanker()
        val cluster = TasteCluster(
            centroid = axis(0),
            weight = 1.0,
            physicsMean = doubleArrayOf(0.0, 1.0, Double.NaN, 2.0),
            physicsStd = doubleArrayOf(1.0, 0.0, 1.0, 0.1),
        )

        assertEquals(1.0, ranker.physicsDistance(doubleArrayOf(1.0, 1.5, 5.0, Double.NaN), cluster), 1e-9)
        assertEquals(0.0, ranker.physicsDistance(null, cluster))
        assertEquals(0.0, ranker.physicsDistance(DoubleArray(4) { Double.NaN }, cluster))
        assertEquals(4.0, ranker.physicsDistance(doubleArrayOf(Double.NaN, Double.NaN, 0.0, 4.0), cluster), 1e-9)
    }

    @Test
    fun `the index keeps the majority dimension and z-scores features with missing values left out`() {
        val ranker = TasteRanker()
        val low = UUID.randomUUID()
        val high = UUID.randomUUID()
        val none = UUID.randomUUID()
        val partial = UUID.randomUUID()
        val other = UUID.randomUUID()

        val index = ranker.index(
            listOf(
                TasteIndexEntry(low, axis(0), doubleArrayOf(1.0, 5.0, 0.0, 0.0)),
                TasteIndexEntry(high, axis(1), doubleArrayOf(3.0, 5.0, 0.0, 0.0)),
                TasteIndexEntry(none, axis(2), null),
                TasteIndexEntry(partial, axis(3), doubleArrayOf(Double.NaN, Double.NaN, Double.NaN, Double.NaN)),
                TasteIndexEntry(other, FloatArray(dim + 4) { 1f }, doubleArrayOf(100.0, 0.0, 0.0, 0.0)),
            )
        )

        assertEquals(listOf(low, high, none, partial), index.ids)
        assertArrayEquals(doubleArrayOf(-1.0, 0.0, 0.0, 0.0), index.physics[0], 1e-9)
        assertArrayEquals(doubleArrayOf(1.0, 0.0, 0.0, 0.0), index.physics[1], 1e-9)
        assertNull(index.physics[2])
        assertTrue(index.physics[3]!!.all { it.isNaN() })
    }

    @Test
    fun `the representation blends whole track and peak window and ignores a peak of another size`() {
        val ranker = TasteRanker()
        val half = (1.0 / sqrt(2.0)).toFloat()

        assertArrayEquals(
            floatArrayOf(half, half, 0f, 0f, 0f, 0f, 0f, 0f),
            ranker.represent(axis(0), axis(1)),
            1e-6f
        )
        assertArrayEquals(axis(0), ranker.represent(floatArrayOf(2f, 0f, 0f, 0f, 0f, 0f, 0f, 0f), FloatArray(3) { 1f }))
        assertArrayEquals(axis(0), ranker.represent(axis(0), null))
    }

    @Test
    fun `interleaving follows the cluster shares and fills up from the others when one runs out`() {
        val ranker = TasteRanker()
        val a = List(20) { UUID.randomUUID() }
        val b = List(20) { UUID.randomUUID() }

        val mixed = ranker.interleave(listOf(a, b), listOf(0.75, 0.25), 8)

        assertEquals(6, mixed.count { it in a })
        assertEquals(2, mixed.count { it in b })
        assertEquals(1, mixed.take(4).count { it in b })
        assertEquals(a.take(6), mixed.filter { it in a })

        val short = ranker.interleave(listOf(a, b.take(1)), listOf(0.5, 0.5), 8)
        assertEquals(7, short.count { it in a })
        assertEquals(b.take(1), short.filter { it in b })
    }

    @Test
    fun `ranking moves songs that do not sound like the cluster down and skips excluded songs`() {
        val ranker = TasteRanker()
        val seed = UUID.randomUUID()
        val match = UUID.randomUUID()
        val mismatch = UUID.randomUUID()
        val far = UUID.randomUUID()
        val shared = near(0)
        val index = ranker.index(
            listOf(
                TasteIndexEntry(seed, near(0), doubleArrayOf(1.0, 1.0, 1.0, 1.0)),
                TasteIndexEntry(mismatch, shared, doubleArrayOf(-3.0, -3.0, -3.0, -3.0)),
                TasteIndexEntry(match, shared, doubleArrayOf(1.0, 1.0, 1.0, 1.0)),
                TasteIndexEntry(far, axis(5), doubleArrayOf(1.0, 1.0, 1.0, 1.0)),
            )
        )
        val clusters = ranker.singleCluster(index, mapOf(seed to 1f))

        assertEquals(listOf(match, mismatch, far), ranker.rank(index, clusters, setOf(seed), 10))
        assertEquals(listOf(match), ranker.rank(index, clusters, setOf(seed), 1))
    }

    @Test
    fun `ranking covers every cluster in proportion to its seed weight`() {
        val ranker = TasteRanker()
        val seedEntries = entries(0 to 6, 1 to 2)
        val candidates = entries(0 to 10, 1 to 10)
        val index = ranker.index(seedEntries + candidates)
        val seeds = seedEntries.associate { it.id to 1f }
        val nearOne = candidates.filter { dominantAxis(it.vector) == 1 }.map { it.id }.toSet()

        val clusters = ranker.clusterSeeds(index, seeds)
        val ranked = ranker.rank(index, clusters, seeds.keys, 8)

        assertEquals(2, clusters.size)
        assertEquals(8, ranked.size)
        assertEquals(2, ranked.count { it in nearOne })
    }
}
