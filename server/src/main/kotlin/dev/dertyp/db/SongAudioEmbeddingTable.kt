package dev.dertyp.db

import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.count
import org.jetbrains.exposed.v1.core.max
import org.jetbrains.exposed.v1.jdbc.select

object SongAudioEmbeddingTable : Table("song_audio_embedding") {
    val songId = reference("songId", SongTable.id, onDelete = ReferenceOption.CASCADE)
    val vector = binary("vector")
    val peakVector = binary("peakVector").nullable()
    val peakStartMs = integer("peakStartMs").nullable()
    val dim = integer("dim")
    val modelVersion = varchar("modelVersion", 64)
    val updatedAt = long("updatedAt")

    override val primaryKey = PrimaryKey(songId)

    fun dominantModelVersion(): String? {
        val songs = songId.count()
        val latest = updatedAt.max()
        return select(modelVersion, songs, latest)
            .groupBy(modelVersion)
            .orderBy(songs to SortOrder.DESC, latest to SortOrder.DESC)
            .limit(1)
            .firstOrNull()
            ?.get(modelVersion)
    }
}
