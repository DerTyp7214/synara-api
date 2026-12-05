package dev.dertyp.services.recommendation

import dev.dertyp.db.*
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

class TasteLibrary(val model: String?, val songs: List<TasteSong>, val superLiked: List<UUID>) {
    companion object {
        fun load(database: Database, userId: UUID, modelVersion: String?): TasteLibrary = transaction(database) {
            val model = modelVersion ?: SongAudioEmbeddingTable.dominantModelVersion()
            val songs = if (model == null) {
                SongEmbeddingTable.select(SongEmbeddingTable.songId, SongEmbeddingTable.vector).map { row ->
                    TasteSong(row[SongEmbeddingTable.songId].value, unpack(row[SongEmbeddingTable.vector]), null, null)
                }
            } else {
                val features = SongAudioFeatureTable.select(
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
                SongAudioEmbeddingTable
                    .select(SongAudioEmbeddingTable.songId, SongAudioEmbeddingTable.vector, SongAudioEmbeddingTable.peakVector)
                    .where { SongAudioEmbeddingTable.modelVersion eq model }
                    .orderBy(SongAudioEmbeddingTable.songId to SortOrder.ASC)
                    .map { row ->
                        val id = row[SongAudioEmbeddingTable.songId].value
                        TasteSong(
                            id,
                            unpack(row[SongAudioEmbeddingTable.vector]),
                            row[SongAudioEmbeddingTable.peakVector]?.let(::unpack),
                            features[id],
                        )
                    }
            }
            val superLiked = UserSongTable.select(UserSongTable.songId)
                .where { UserSongTable.userId eq userId }
                .andWhere { UserSongTable.superLikedAt.isNotNull() }
                .map { it[UserSongTable.songId].value }
            TasteLibrary(model, songs, superLiked)
        }

        private fun unpack(bytes: ByteArray): FloatArray {
            val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            return FloatArray(bytes.size / 4) { buffer.float }
        }
    }
}
