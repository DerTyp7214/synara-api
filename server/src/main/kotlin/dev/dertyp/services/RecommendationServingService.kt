package dev.dertyp.services

import dev.dertyp.PlatformUUID
import dev.dertyp.data.MoodSummary
import dev.dertyp.data.RecommendationWindow
import dev.dertyp.data.User
import dev.dertyp.data.UserSong
import dev.dertyp.db.SongAudioEmbeddingTable
import dev.dertyp.db.SongAudioFeatureTable
import dev.dertyp.db.SongEmbeddingTable
import dev.dertyp.core.db.dbQuery
import dev.dertyp.services.recommendation.TasteCluster
import dev.dertyp.services.recommendation.TasteIndex
import dev.dertyp.services.recommendation.TasteIndexEntry
import dev.dertyp.services.recommendation.TasteRanker
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.jdbc.select
import org.koin.core.component.inject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes

class RecommendationServingService : Service() {
    private val songService by inject<SongService>()
    private val listenService by inject<ListenService>()
    private val ranker = TasteRanker()

    private data class Stamp(val audio: Long, val hybrid: Long)

    private class Cached(val stamp: Stamp, val loadedAt: Long, val index: TasteIndex)

    @Volatile
    private var cached: Cached? = null
    private val mutex = Mutex()

    private suspend fun index(): TasteIndex {
        val audioMax = SongAudioEmbeddingTable.updatedAt.max()
        val hybridMax = SongEmbeddingTable.updatedAt.max()
        val stamp = dbQuery {
            Stamp(
                SongAudioEmbeddingTable.select(audioMax).firstOrNull()?.get(audioMax) ?: 0L,
                SongEmbeddingTable.select(hybridMax).firstOrNull()?.get(hybridMax) ?: 0L,
            )
        }
        fun usable(current: Cached?): TasteIndex? = current?.takeIf {
            it.stamp == stamp || System.currentTimeMillis() - it.loadedAt < RELOAD_INTERVAL.inWholeMilliseconds
        }?.index
        usable(cached)?.let { return it }
        return mutex.withLock {
            usable(cached) ?: loadIndex().also { cached = Cached(stamp, System.currentTimeMillis(), it) }
        }
    }

    private suspend fun loadIndex(): TasteIndex {
        val model = dbQuery { SongAudioEmbeddingTable.dominantModelVersion() }
        return ranker.index(if (model == null) hybridEntries() else audioEntries(model))
    }

    private suspend fun audioEntries(model: String): List<TasteIndexEntry> {
        val features = dbQuery {
            SongAudioFeatureTable.select(
                SongAudioFeatureTable.songId,
                SongAudioFeatureTable.introToPeakSubDelta,
                SongAudioFeatureTable.peakSubDominance,
                SongAudioFeatureTable.hiHatOnsetDensity,
                SongAudioFeatureTable.midrangeScoop,
            )
                .where { SongAudioFeatureTable.modelVersion eq model }
                .associate { row ->
                    row[SongAudioFeatureTable.songId].value to doubleArrayOf(
                        row[SongAudioFeatureTable.introToPeakSubDelta] ?: Double.NaN,
                        row[SongAudioFeatureTable.peakSubDominance] ?: Double.NaN,
                        row[SongAudioFeatureTable.hiHatOnsetDensity] ?: Double.NaN,
                        row[SongAudioFeatureTable.midrangeScoop] ?: Double.NaN,
                    )
                }
        }
        val entries = ArrayList<TasteIndexEntry>()
        var offset = 0L
        while (true) {
            val page = dbQuery {
                SongAudioEmbeddingTable
                    .select(SongAudioEmbeddingTable.songId, SongAudioEmbeddingTable.vector, SongAudioEmbeddingTable.peakVector)
                    .where { SongAudioEmbeddingTable.modelVersion eq model }
                    .orderBy(SongAudioEmbeddingTable.songId to SortOrder.ASC)
                    .limit(PAGE_SIZE).offset(offset)
                    .map { row ->
                        val id = row[SongAudioEmbeddingTable.songId].value
                        TasteIndexEntry(
                            id,
                            ranker.represent(
                                unpack(row[SongAudioEmbeddingTable.vector]),
                                row[SongAudioEmbeddingTable.peakVector]?.let(::unpack)
                            ),
                            features[id],
                        )
                    }
            }
            if (page.isEmpty()) break
            entries.addAll(page)
            offset += PAGE_SIZE
        }
        return entries
    }

    private suspend fun hybridEntries(): List<TasteIndexEntry> = dbQuery {
        SongEmbeddingTable.select(SongEmbeddingTable.songId, SongEmbeddingTable.vector).map { row ->
            TasteIndexEntry(
                row[SongEmbeddingTable.songId].value,
                ranker.represent(unpack(row[SongEmbeddingTable.vector]), null),
                null,
            )
        }
    }

    suspend fun similarSongs(seedIds: List<PlatformUUID>, userId: PlatformUUID, limit: Int): List<UserSong> {
        val idx = index()
        if (idx.isEmpty()) return emptyList()
        val seeds = seedIds.associateWith { 1f }
        val clusters = if (seeds.size <= TasteRanker.SINGLE_CENTROID_MAX_SEEDS) {
            ranker.singleCluster(idx, seeds)
        } else {
            ranker.clusterSeeds(idx, seeds)
        }
        return resolve(idx, clusters, seeds.keys, limit, userId)
    }

    suspend fun mix(userId: PlatformUUID, window: RecommendationWindow, limit: Int): List<UserSong> {
        val idx = index()
        if (idx.isEmpty()) return emptyList()

        val cutoff = System.currentTimeMillis() - window.duration().inWholeMilliseconds
        val seeds = listenService.recentSeedWeights(userId, cutoff)

        return resolve(idx, ranker.clusterSeeds(idx, seeds), seeds.keys, limit, userId)
    }

    suspend fun superLikeMix(userId: PlatformUUID, limit: Int): List<UserSong> {
        val seeds = songService.superLikedSongIds(true, userId).toList().associateWith { 1f }
        if (seeds.isEmpty()) return emptyList()
        val idx = index()
        if (idx.isEmpty()) return emptyList()

        val cutoff = System.currentTimeMillis() - RECENTLY_HEARD.inWholeMilliseconds
        val heard = listenService.songIdsHeardSince(userId, cutoff)

        return resolve(idx, ranker.clusterSeeds(idx, seeds), seeds.keys + heard, limit, userId)
    }

    suspend fun moodPlaylist(mood: String, userId: PlatformUUID, limit: Int): List<UserSong> {
        val ids = dbQuery {
            SongEmbeddingTable.select(SongEmbeddingTable.songId)
                .where { SongEmbeddingTable.mood eq mood }
                .limit(limit)
                .map { it[SongEmbeddingTable.songId].value }
        }
        val byId = songService.byIds(ids, userId).associateBy { it.id }
        return ids.mapNotNull { byId[it] }
    }

    suspend fun moods(): List<MoodSummary> = dbQuery {
        val countCol = SongEmbeddingTable.songId.count()
        SongEmbeddingTable
            .select(SongEmbeddingTable.mood, countCol)
            .where { SongEmbeddingTable.mood.isNotNull() }
            .groupBy(SongEmbeddingTable.mood)
            .map { MoodSummary(it[SongEmbeddingTable.mood]!!, it[countCol].toInt()) }
            .sortedByDescending { it.count }
    }

    private suspend fun resolve(
        idx: TasteIndex,
        clusters: List<TasteCluster>,
        exclude: Set<PlatformUUID>,
        limit: Int,
        userId: PlatformUUID,
    ): List<UserSong> {
        val top = ranker.rank(idx, clusters, exclude, limit)
        val byId = songService.byIds(top, userId).associateBy { it.id }
        return top.mapNotNull { byId[it] }
    }

    private fun unpack(bytes: ByteArray): FloatArray {
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val out = FloatArray(bytes.size / 4)
        for (i in out.indices) out[i] = buffer.float
        return out
    }

    private fun RecommendationWindow.duration(): Duration = when (this) {
        RecommendationWindow.DAY -> 1.days
        RecommendationWindow.WEEK -> 7.days
        RecommendationWindow.MONTH -> 30.days
    }

    companion object {
        private const val PAGE_SIZE = 2000
        private val RELOAD_INTERVAL = 5.minutes
        private val RECENTLY_HEARD = 7.days
    }
}

class RpcRecommendationService(
    private val user: User,
    private val service: RecommendationServingService,
) : IRecommendationService {
    override suspend fun getSimilarSongs(seedSongIds: List<PlatformUUID>, limit: Int): List<UserSong> =
        service.similarSongs(seedSongIds, user.id, limit)

    override suspend fun getMix(window: RecommendationWindow, limit: Int): List<UserSong> =
        service.mix(user.id, window, limit)

    override suspend fun getSuperLikeMix(limit: Int): List<UserSong> =
        service.superLikeMix(user.id, limit)

    override suspend fun getMoodPlaylist(mood: String, limit: Int): List<UserSong> =
        service.moodPlaylist(mood, user.id, limit)

    override suspend fun getMoods(): List<MoodSummary> = service.moods()
}
