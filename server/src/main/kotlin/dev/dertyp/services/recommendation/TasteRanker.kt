package dev.dertyp.services.recommendation

import dev.dertyp.PlatformUUID
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.random.Random

class TasteIndexEntry(val id: PlatformUUID, val vector: FloatArray, val features: DoubleArray?)

class TasteIndex(
    val ids: List<PlatformUUID>,
    val vectors: List<FloatArray>,
    val physics: List<DoubleArray?>,
) {
    val pos: Map<PlatformUUID, Int> = HashMap<PlatformUUID, Int>(ids.size).also { map ->
        ids.forEachIndexed { i, id -> map[id] = i }
    }

    fun isEmpty(): Boolean = ids.isEmpty()
}

class TasteCluster(
    val centroid: FloatArray,
    val weight: Double,
    val physicsMean: DoubleArray,
    val physicsStd: DoubleArray,
)

class TasteRanker(
    private val peakBlend: Float = PEAK_BLEND,
    private val physicsWeight: Double = PHYSICS_WEIGHT,
) {
    fun represent(vector: FloatArray, peak: FloatArray?): FloatArray {
        val whole = unit(vector)
        if (peak == null || peak.size != vector.size) return whole
        val loud = unit(peak)
        return unit(FloatArray(whole.size) { i -> peakBlend * whole[i] + (1f - peakBlend) * loud[i] })
    }

    fun index(entries: List<TasteIndexEntry>): TasteIndex {
        if (entries.isEmpty()) return TasteIndex(emptyList(), emptyList(), emptyList())
        val dim = entries.groupingBy { it.vector.size }.eachCount().maxBy { it.value }.key
        val kept = entries.filter { it.vector.size == dim }
        val means = DoubleArray(FEATURE_COUNT)
        val stds = DoubleArray(FEATURE_COUNT)
        for (f in 0 until FEATURE_COUNT) {
            val values = kept.mapNotNull { entry -> entry.features?.getOrNull(f)?.takeUnless { it.isNaN() } }
            if (values.isEmpty()) continue
            val mean = values.average()
            means[f] = mean
            stds[f] = sqrt(values.sumOf { (it - mean) * (it - mean) } / values.size)
        }
        val physics = kept.map { entry ->
            entry.features?.let { raw ->
                DoubleArray(FEATURE_COUNT) { f ->
                    val value = raw.getOrNull(f) ?: Double.NaN
                    when {
                        value.isNaN() -> Double.NaN
                        stds[f] > 0.0 -> (value - means[f]) / stds[f]
                        else -> 0.0
                    }
                }
            }
        }
        return TasteIndex(kept.map { it.id }, kept.map { it.vector }, physics)
    }

    fun clusterSeeds(index: TasteIndex, seeds: Map<PlatformUUID, Float>): List<TasteCluster> {
        val members = seedMembers(index, seeds)
        if (members.isEmpty()) return emptyList()
        val k = sqrt(members.size / 2.0).roundToInt().coerceIn(1, MAX_CLUSTERS)
        val assignment = kMeans(members.map { index.vectors[it.first] }, members.map { it.second }, k)
        val groups = members.indices.groupBy { assignment[it] }.values.map { group -> group.map { members[it] } }
        val total = members.sumOf { it.second }
        val kept = groups.filter { group -> group.sumOf { it.second } / total >= MIN_CLUSTER_SHARE }
        return buildClusters(index, kept)
    }

    fun singleCluster(index: TasteIndex, seeds: Map<PlatformUUID, Float>): List<TasteCluster> {
        val members = seedMembers(index, seeds)
        if (members.isEmpty()) return emptyList()
        return buildClusters(index, listOf(members))
    }

    fun physicsDistance(features: DoubleArray?, cluster: TasteCluster): Double {
        if (features == null) return 0.0
        var sum = 0.0
        var count = 0
        for (f in 0 until FEATURE_COUNT) {
            val value = features.getOrNull(f) ?: continue
            val mean = cluster.physicsMean[f]
            if (value.isNaN() || mean.isNaN()) continue
            sum += abs(value - mean) / maxOf(cluster.physicsStd[f], STD_FLOOR)
            count++
        }
        return if (count == 0) 0.0 else sum / count
    }

    fun score(index: TasteIndex, position: Int, cluster: TasteCluster): Double =
        dot(index.vectors[position], cluster.centroid) - physicsWeight * physicsDistance(index.physics[position], cluster)

    fun rank(
        index: TasteIndex,
        clusters: List<TasteCluster>,
        exclude: Set<PlatformUUID>,
        limit: Int,
    ): List<PlatformUUID> {
        if (clusters.isEmpty() || limit <= 0) return emptyList()
        val byCluster = List(clusters.size) { ArrayList<Pair<Int, Double>>() }
        for (i in index.ids.indices) {
            if (index.ids[i] in exclude) continue
            var best = 0
            var bestScore = Double.NEGATIVE_INFINITY
            clusters.forEachIndexed { c, cluster ->
                val s = score(index, i, cluster)
                if (s > bestScore) {
                    bestScore = s
                    best = c
                }
            }
            byCluster[best].add(i to bestScore)
        }
        val ranked = byCluster.map { list -> list.sortedByDescending { it.second }.take(limit).map { index.ids[it.first] } }
        return interleave(ranked, clusters.map { it.weight }, limit)
    }

    fun interleave(lists: List<List<PlatformUUID>>, weights: List<Double>, limit: Int): List<PlatformUUID> {
        val total = weights.sum()
        if (total <= 0.0) return emptyList()
        val shares = weights.map { it / total }
        val taken = IntArray(lists.size)
        val out = ArrayList<PlatformUUID>(limit)
        while (out.size < limit) {
            val step = out.size + 1
            val next = lists.indices
                .filter { taken[it] < lists[it].size }
                .maxByOrNull { shares[it] * step - taken[it] }
                ?: break
            out.add(lists[next][taken[next]++])
        }
        return out
    }

    private fun seedMembers(index: TasteIndex, seeds: Map<PlatformUUID, Float>): List<Pair<Int, Double>> =
        seeds.entries.mapNotNull { (id, weight) ->
            val position = index.pos[id] ?: return@mapNotNull null
            if (weight > 0f) position to weight.toDouble() else null
        }

    private fun buildClusters(index: TasteIndex, groups: List<List<Pair<Int, Double>>>): List<TasteCluster> {
        val total = groups.sumOf { group -> group.sumOf { it.second } }
        return groups.map { group ->
            val weight = group.sumOf { it.second }
            val centroid = FloatArray(index.vectors[group[0].first].size)
            group.forEach { (position, w) ->
                val vector = index.vectors[position]
                for (d in centroid.indices) centroid[d] += (vector[d] * w).toFloat()
            }
            val mean = DoubleArray(FEATURE_COUNT) { Double.NaN }
            val std = DoubleArray(FEATURE_COUNT) { Double.NaN }
            for (f in 0 until FEATURE_COUNT) {
                val values = group.mapNotNull { (position, w) ->
                    index.physics[position]?.getOrNull(f)?.takeUnless { it.isNaN() }?.let { it to w }
                }
                val valueWeight = values.sumOf { it.second }
                if (valueWeight <= 0.0) continue
                val m = values.sumOf { it.first * it.second } / valueWeight
                mean[f] = m
                std[f] = sqrt(values.sumOf { (value, w) -> w * (value - m) * (value - m) } / valueWeight)
            }
            TasteCluster(unit(centroid), weight / total, mean, std)
        }.sortedByDescending { it.weight }
    }

    private fun kMeans(points: List<FloatArray>, weights: List<Double>, k: Int): IntArray {
        val random = Random(CLUSTER_SEED)
        val centroids = ArrayList<FloatArray>()
        centroids.add(points[pick(weights, random)])
        while (centroids.size < k) {
            val scores = points.mapIndexed { i, point ->
                val distance = (1.0 - centroids.maxOf { dot(it, point) }).coerceAtLeast(0.0)
                weights[i] * distance * distance
            }
            if (scores.sum() <= 0.0) break
            centroids.add(points[pick(scores, random)])
        }
        var assignment = IntArray(points.size) { -1 }
        for (iteration in 0 until MAX_ITERATIONS) {
            val next = IntArray(points.size) { i -> nearest(centroids, points[i]) }
            if (next.contentEquals(assignment)) break
            assignment = next
            for (c in centroids.indices) {
                val sum = FloatArray(points[0].size)
                var any = false
                points.forEachIndexed { i, point ->
                    if (assignment[i] != c) return@forEachIndexed
                    any = true
                    for (d in sum.indices) sum[d] += (point[d] * weights[i]).toFloat()
                }
                if (any) centroids[c] = unit(sum)
            }
        }
        return assignment
    }

    private fun nearest(centroids: List<FloatArray>, point: FloatArray): Int {
        var best = 0
        var bestSimilarity = Double.NEGATIVE_INFINITY
        centroids.forEachIndexed { c, centroid ->
            val similarity = dot(centroid, point)
            if (similarity > bestSimilarity) {
                bestSimilarity = similarity
                best = c
            }
        }
        return best
    }

    private fun pick(scores: List<Double>, random: Random): Int {
        val total = scores.sum()
        if (total <= 0.0) return 0
        var target = random.nextDouble() * total
        scores.forEachIndexed { i, score ->
            target -= score
            if (target < 0.0) return i
        }
        return scores.lastIndex
    }

    private fun dot(a: FloatArray, b: FloatArray): Double {
        var sum = 0.0
        for (i in 0 until minOf(a.size, b.size)) sum += a[i] * b[i]
        return sum
    }

    private fun unit(v: FloatArray): FloatArray {
        var norm = 0.0
        for (x in v) norm += x * x
        if (norm == 0.0) return v
        val scale = (1.0 / sqrt(norm)).toFloat()
        return FloatArray(v.size) { v[it] * scale }
    }

    companion object {
        const val PEAK_BLEND = 0.5f
        const val PHYSICS_WEIGHT = 0.15
        const val FEATURE_COUNT = 4
        const val MAX_CLUSTERS = 6
        const val MIN_CLUSTER_SHARE = 0.05
        const val STD_FLOOR = 0.5
        const val SINGLE_CENTROID_MAX_SEEDS = 3
        private const val CLUSTER_SEED = 42L
        private const val MAX_ITERATIONS = 50
    }
}
