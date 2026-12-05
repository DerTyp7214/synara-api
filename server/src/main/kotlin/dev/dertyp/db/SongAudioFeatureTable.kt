package dev.dertyp.db

import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.Table

object SongAudioFeatureTable : Table("song_audio_feature") {
    val songId = reference("songId", SongTable.id, onDelete = ReferenceOption.CASCADE)
    val introToPeakSubDelta = double("introToPeakSubDelta").nullable()
    val peakSubDominance = double("peakSubDominance").nullable()
    val hiHatOnsetDensity = double("hiHatOnsetDensity").nullable()
    val midrangeScoop = double("midrangeScoop").nullable()
    val modelVersion = varchar("modelVersion", 64)
    val updatedAt = long("updatedAt")

    override val primaryKey = PrimaryKey(songId)
}
