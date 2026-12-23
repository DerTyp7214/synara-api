package dev.dertyp.services.import.playlist

import dev.dertyp.serializers.UUIDSerializer
import kotlinx.serialization.Serializable
import java.util.UUID

@Serializable
enum class PlaylistMatchSource(val prefix: String) {
    LIBRARY("library"),
    TIDAL("tidal"),
    APPLE_MUSIC("apple"),
    YOUTUBE("youtube"),
}

@Serializable
enum class PlaylistMatchRating { CLEAR, UNCERTAIN, NONE }

@Serializable
data class PlaylistMatchCandidate(
    val source: PlaylistMatchSource,
    val sourceId: String,
    val title: String,
    val artists: List<String>,
    val album: String? = null,
    val durationMs: Long? = null,
    val explicit: Boolean? = null,
    val coverUrl: String? = null,
    @Serializable(with = UUIDSerializer::class)
    val coverId: UUID? = null,
    @Serializable(with = UUIDSerializer::class)
    val songId: UUID? = null,
    val url: String? = null,
    val importerId: String? = null,
    val rating: PlaylistMatchRating,
) {
    val id: String get() = "${source.prefix}:$sourceId"
}

@Serializable
data class PlaylistTrackMatch(
    val rating: PlaylistMatchRating,
    val candidates: List<PlaylistMatchCandidate> = emptyList(),
    val failedSources: List<PlaylistMatchSource> = emptyList(),
)

data class PlaylistCandidateSearch(
    val candidates: List<PlaylistMatchCandidate>,
    val failedSources: List<PlaylistMatchSource>,
)
