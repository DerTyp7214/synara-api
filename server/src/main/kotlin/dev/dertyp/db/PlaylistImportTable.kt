package dev.dertyp.db

import dev.dertyp.services.import.playlist.PlaylistImportFailure
import dev.dertyp.services.import.playlist.PlaylistImportStatus
import dev.dertyp.services.import.playlist.PlaylistImportTrackState
import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.dao.id.java.UUIDTable
import java.time.Instant

object PlaylistImportTable : UUIDTable("playlist_import") {
    val user = reference("user", UserTable.id, onDelete = ReferenceOption.CASCADE)
    val sourceUrl = text("sourceUrl")
    val name = text("name").nullable()
    val description = text("description").nullable()
    val status = enumerationByName("status", 16, PlaylistImportStatus::class)
    val failure = enumerationByName("failure", 16, PlaylistImportFailure::class).nullable()
    val libraryOnly = bool("libraryOnly").default(false)
    val playlist = reference("playlist", UserPlaylistTable.id, onDelete = ReferenceOption.SET_NULL).nullable()
    val createdAt = long("createdAt").clientDefault { Instant.now().toEpochMilli() }

    init {
        index(false, user, createdAt)
        index(false, playlist)
    }
}

object PlaylistImportTrackTable : UUIDTable("playlist_import_track") {
    val playlistImport = reference("import", PlaylistImportTable.id, onDelete = ReferenceOption.CASCADE)
    val position = integer("position")
    val track = text("track")
    val state = enumerationByName("state", 16, PlaylistImportTrackState::class)
    val chosen = text("chosen").nullable()
    val candidates = text("candidates")
    val failedSources = text("failedSources")

    init {
        uniqueIndex(playlistImport, position)
    }
}
