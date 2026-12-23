package dev.dertyp.services.import.playlist

import dev.dertyp.core.db.dbQuery
import dev.dertyp.db.PlaylistImportTable
import dev.dertyp.db.PlaylistImportTrackTable
import dev.dertyp.serializers.AppJson
import dev.dertyp.services.youtube.YoutubeMusicPlaylist
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.statements.UpdateStatement
import org.jetbrains.exposed.v1.jdbc.*
import java.util.UUID

class PlaylistImportStore {
    suspend fun create(user: UUID, sourceUrl: String, expiredBefore: Long): UUID = dbQuery {
        PlaylistImportTable.deleteWhere { createdAt less expiredBefore }
        PlaylistImportTable.insertAndGetId {
            it[PlaylistImportTable.user] = user
            it[PlaylistImportTable.sourceUrl] = sourceUrl
            it[status] = PlaylistImportStatus.MATCHING
        }.value
    }

    suspend fun load(id: UUID): PlaylistImport? = query { andWhere { PlaylistImportTable.id eq id } }.singleOrNull()

    suspend fun load(id: UUID, user: UUID): PlaylistImport? = query {
        andWhere { PlaylistImportTable.id eq id }
            .andWhere { PlaylistImportTable.user eq user }
    }.singleOrNull()

    suspend fun recent(user: UUID, limit: Int): List<PlaylistImport> =
        query { andWhere { PlaylistImportTable.user eq user }.limit(limit) }

    suspend fun withStatus(status: PlaylistImportStatus): List<PlaylistImport> =
        query { andWhere { PlaylistImportTable.status eq status } }.reversed()

    private suspend fun query(filter: Query.() -> Query): List<PlaylistImport> = dbQuery {
        val rows = PlaylistImportTable.selectAll()
            .filter()
            .orderBy(PlaylistImportTable.createdAt, SortOrder.DESC)
            .toList()
        val tracks = PlaylistImportTrackTable.selectAll()
            .where { PlaylistImportTrackTable.playlistImport inList rows.map { it[PlaylistImportTable.id] } }
            .orderBy(PlaylistImportTrackTable.position, SortOrder.ASC)
            .map(::track)
            .groupBy { it.importId }
        rows.map { row ->
            val id = row[PlaylistImportTable.id].value
            PlaylistImport(
                id = id,
                user = row[PlaylistImportTable.user].value,
                sourceUrl = row[PlaylistImportTable.sourceUrl],
                name = row[PlaylistImportTable.name],
                description = row[PlaylistImportTable.description],
                status = row[PlaylistImportTable.status],
                failure = row[PlaylistImportTable.failure],
                libraryOnly = row[PlaylistImportTable.libraryOnly],
                playlistId = row[PlaylistImportTable.playlist]?.value,
                createdAt = row[PlaylistImportTable.createdAt],
                tracks = tracks[id].orEmpty(),
            )
        }
    }

    suspend fun track(id: UUID, user: UUID): PlaylistImportTrack? = dbQuery {
        PlaylistImportTrackTable.innerJoin(PlaylistImportTable)
            .select(PlaylistImportTrackTable.columns)
            .where { PlaylistImportTrackTable.id eq id }
            .andWhere { PlaylistImportTable.user eq user }
            .singleOrNull()
            ?.let(::track)
    }

    private fun track(row: ResultRow) = PlaylistImportTrack(
        id = row[PlaylistImportTrackTable.id].value,
        importId = row[PlaylistImportTrackTable.playlistImport].value,
        position = row[PlaylistImportTrackTable.position],
        source = AppJson.decodeFromString(row[PlaylistImportTrackTable.track]),
        state = row[PlaylistImportTrackTable.state],
        chosen = row[PlaylistImportTrackTable.chosen]?.let { AppJson.decodeFromString<PlaylistMatchCandidate>(it) },
        candidates = AppJson.decodeFromString(row[PlaylistImportTrackTable.candidates]),
        failedSources = AppJson.decodeFromString(row[PlaylistImportTrackTable.failedSources]),
    )

    suspend fun saveSource(id: UUID, playlist: YoutubeMusicPlaylist) {
        dbQuery {
            val updated = PlaylistImportTable.update({ PlaylistImportTable.id eq id }) {
                it[name] = playlist.title
                it[description] = playlist.description
            }
            if (updated == 0) return@dbQuery
            PlaylistImportTrackTable.batchInsert(playlist.tracks.withIndex()) { (index, track) ->
                this[PlaylistImportTrackTable.playlistImport] = EntityID(id, PlaylistImportTable)
                this[PlaylistImportTrackTable.position] = index
                this[PlaylistImportTrackTable.track] = AppJson.encodeToString(track)
                this[PlaylistImportTrackTable.state] = PlaylistImportTrackState.PENDING
                this[PlaylistImportTrackTable.candidates] = AppJson.encodeToString(emptyList<PlaylistMatchCandidate>())
                this[PlaylistImportTrackTable.failedSources] = AppJson.encodeToString(emptyList<PlaylistMatchSource>())
            }
        }
    }

    suspend fun saveMatch(trackId: UUID, match: PlaylistTrackMatch) {
        val clear = match.candidates.firstOrNull()?.takeIf { match.rating == PlaylistMatchRating.CLEAR }
        dbQuery {
            PlaylistImportTrackTable.update({
                (PlaylistImportTrackTable.id eq trackId) and
                    (PlaylistImportTrackTable.state eq PlaylistImportTrackState.PENDING)
            }) {
                it[state] = when (match.rating) {
                    PlaylistMatchRating.CLEAR -> PlaylistImportTrackState.CLEAR
                    PlaylistMatchRating.UNCERTAIN -> PlaylistImportTrackState.UNCERTAIN
                    PlaylistMatchRating.NONE -> PlaylistImportTrackState.NONE
                }
                it[chosen] = clear?.let { candidate -> AppJson.encodeToString(candidate) }
                it[candidates] = AppJson.encodeToString(match.candidates)
                it[failedSources] = AppJson.encodeToString(match.failedSources)
            }
        }
    }

    suspend fun decide(
        track: PlaylistImportTrack,
        state: PlaylistImportTrackState,
        chosen: PlaylistMatchCandidate?,
        candidates: List<PlaylistMatchCandidate> = track.candidates,
    ): Boolean = dbQuery {
        PlaylistImportTrackTable.update({
            (PlaylistImportTrackTable.id eq track.id) and
                (PlaylistImportTrackTable.state neq PlaylistImportTrackState.PENDING) and
                (PlaylistImportTrackTable.playlistImport inSubQuery PlaylistImportTable
                    .select(PlaylistImportTable.id)
                    .where { PlaylistImportTable.status inList EDITABLE })
        }) {
            it[PlaylistImportTrackTable.state] = state
            it[PlaylistImportTrackTable.chosen] = chosen?.let { candidate -> AppJson.encodeToString(candidate) }
            it[PlaylistImportTrackTable.candidates] = AppJson.encodeToString(candidates)
        } > 0
    }

    suspend fun forgetMatches(trackIds: List<UUID>, state: PlaylistImportTrackState) {
        dbQuery {
            PlaylistImportTrackTable.update({ PlaylistImportTrackTable.id inList trackIds }) {
                it[PlaylistImportTrackTable.state] = state
                it[chosen] = null
                it[candidates] = AppJson.encodeToString(emptyList<PlaylistMatchCandidate>())
                it[failedSources] = AppJson.encodeToString(emptyList<PlaylistMatchSource>())
            }
        }
    }

    suspend fun setLibraryOnly(id: UUID) {
        dbQuery { PlaylistImportTable.update({ PlaylistImportTable.id eq id }) { it[libraryOnly] = true } }
    }

    suspend fun setPlaylist(id: UUID, playlistId: UUID, name: String) {
        dbQuery {
            PlaylistImportTable.update({ PlaylistImportTable.id eq id }) {
                it[playlist] = playlistId
                it[PlaylistImportTable.name] = name
            }
        }
    }

    suspend fun move(
        id: UUID,
        from: PlaylistImportStatus,
        to: PlaylistImportStatus,
        body: PlaylistImportTable.(UpdateStatement) -> Unit = {},
    ): Boolean = dbQuery {
        PlaylistImportTable.update({ (PlaylistImportTable.id eq id) and (PlaylistImportTable.status eq from) }) {
            it[status] = to
            body(it)
        } > 0
    }

    suspend fun delete(id: UUID, user: UUID): Boolean = dbQuery {
        PlaylistImportTable.deleteWhere {
            (PlaylistImportTable.id eq id) and
                (PlaylistImportTable.user eq user) and
                (status neq PlaylistImportStatus.SUBMITTING)
        } > 0
    }

    private companion object {
        val EDITABLE = listOf(PlaylistImportStatus.MATCHING, PlaylistImportStatus.REVIEW)
    }
}
