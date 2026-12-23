package dev.dertyp.services.import.playlist

import dev.dertyp.services.youtube.YoutubeMusicTrack
import java.util.UUID

enum class PlaylistImportStatus { MATCHING, REVIEW, SUBMITTING, IMPORTED, FAILED }

enum class PlaylistImportFailure { NOT_FOUND, EMPTY, UNAVAILABLE, ERROR }

enum class PlaylistImportTrackState { PENDING, CLEAR, UNCERTAIN, CONFIRMED, SKIPPED, NONE }

data class PlaylistImportTrack(
    val id: UUID,
    val importId: UUID,
    val position: Int,
    val source: YoutubeMusicTrack,
    val state: PlaylistImportTrackState,
    val chosen: PlaylistMatchCandidate?,
    val candidates: List<PlaylistMatchCandidate>,
    val failedSources: List<PlaylistMatchSource>,
) {
    val included: Boolean
        get() = chosen != null && (state == PlaylistImportTrackState.CLEAR || state == PlaylistImportTrackState.CONFIRMED)
}

data class PlaylistImport(
    val id: UUID,
    val user: UUID,
    val sourceUrl: String,
    val name: String?,
    val description: String?,
    val status: PlaylistImportStatus,
    val failure: PlaylistImportFailure?,
    val libraryOnly: Boolean,
    val playlistId: UUID?,
    val createdAt: Long,
    val tracks: List<PlaylistImportTrack>,
) {
    val included: List<PlaylistImportTrack> get() = tracks.filter { it.included }

    val editable: Boolean
        get() = status == PlaylistImportStatus.MATCHING || status == PlaylistImportStatus.REVIEW

    fun count(state: PlaylistImportTrackState): Int = tracks.count { it.state == state }
}

data class PlaylistImportProgress(
    val arrived: List<PlaylistImportTrack>,
    val waiting: List<PlaylistImportTrack>,
    val failed: List<PlaylistImportTrack>,
)

class PlaylistImportException(val reason: Reason, cause: Throwable? = null) :
    Exception("Playlist import: $reason", cause) {
    enum class Reason {
        INVALID_LINK,
        NOT_FOUND,
        NOT_EDITABLE,
        CANDIDATE_NOT_FOUND,
        SOURCE_UNAVAILABLE,
        NAME_MISSING,
        NOTHING_TO_IMPORT,
        SUBMIT_FAILED,
    }
}
