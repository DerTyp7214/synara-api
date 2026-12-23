package dev.dertyp.services.import

import dev.dertyp.core.db.dbQuery
import dev.dertyp.db.ImportQueueTable
import dev.dertyp.serializers.AppJson
import dev.dertyp.services.Service
import dev.dertyp.services.metadata.IMetadataService
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.SerializationException
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.max
import org.jetbrains.exposed.v1.core.plus
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import java.util.UUID

class ImportQueueStore : Service() {
    data class StoredImport(
        val jobId: UUID,
        val entry: ImportQueueEntry,
        val completion: ImportCompletion?,
        val attempts: Int,
    )

    suspend fun insert(jobId: UUID, entry: ImportQueueEntry, completion: ImportCompletion?) {
        val album = (entry as? UrlImportQueueEntry)?.metadata as? IMetadataService.Album
        val tracks = album?.tracks?.toList()?.takeIf { it.isNotEmpty() }
        dbQuery {
            val last = ImportQueueTable.position.max()
            val position = ImportQueueTable.select(last).single()[last] ?: 0L
            ImportQueueTable.insert {
                it[id] = jobId
                it[ImportQueueTable.position] = position + 1
                it[user] = entry.byUser
                it[ImportQueueTable.entry] = AppJson.encodeToString<ImportQueueEntry>(entry)
                it[maxRetries] = entry.maxRetries
                it[ImportQueueTable.tracks] = tracks?.let { list -> AppJson.encodeToString(list) }
                it[ImportQueueTable.completion] = completion?.let { data -> AppJson.encodeToString(data) }
            }
        }
    }

    suspend fun load(): List<StoredImport> = dbQuery {
        ImportQueueTable.selectAll()
            .orderBy(ImportQueueTable.position, SortOrder.ASC)
            .toList()
            .mapNotNull { row ->
                try {
                    decode(row)
                } catch (e: SerializationException) {
                    val jobId = row[ImportQueueTable.id].value
                    logger.error("Dropping import $jobId from the queue, its stored entry cannot be read", e)
                    ImportQueueTable.deleteWhere { ImportQueueTable.id eq jobId }
                    null
                }
            }
    }

    private fun decode(row: ResultRow): StoredImport {
        val maxRetries = row[ImportQueueTable.maxRetries]
        val tracks = row[ImportQueueTable.tracks]?.let { AppJson.decodeFromString<List<IMetadataService.Track>>(it) }
        val entry = when (val stored = AppJson.decodeFromString<ImportQueueEntry>(row[ImportQueueTable.entry])) {
            is UrlImportQueueEntry -> {
                val metadata = stored.metadata
                stored.copy(
                    maxRetries = maxRetries,
                    metadata = if (metadata is IMetadataService.Album && tracks != null) {
                        metadata.copy(tracks = tracks.asFlow())
                    } else metadata
                )
            }

            is FavouriteImportQueueEntry -> stored.copy(maxRetries = maxRetries)
        }
        return StoredImport(
            jobId = row[ImportQueueTable.id].value,
            entry = entry,
            completion = row[ImportQueueTable.completion]?.let { AppJson.decodeFromString<ImportCompletion>(it) },
            attempts = row[ImportQueueTable.attempts],
        )
    }

    suspend fun startAttempt(jobId: UUID) {
        dbQuery {
            ImportQueueTable.update({ ImportQueueTable.id eq jobId }) {
                it[attempts] = attempts + 1
            }
        }
    }

    suspend fun delete(jobId: UUID) {
        dbQuery { ImportQueueTable.deleteWhere { ImportQueueTable.id eq jobId } }
    }
}
