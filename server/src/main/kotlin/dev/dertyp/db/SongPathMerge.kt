package dev.dertyp.db

import dev.dertyp.core.db.SchemaTables
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.jdbc.*
import org.jetbrains.exposed.v1.jdbc.vendors.currentDialectMetadata
import java.util.UUID

object SongPathMerge {
    const val BEFORE_VERSION = "1.120"

    data class Merged(val kept: UUID, val removed: Set<UUID>, val likedBy: Set<UUID>, val taggedBy: Set<UUID>)

    private class Reference(val column: Column<*>, val keys: List<List<Column<*>>>)

    fun merge(): List<Merged> {
        val paths = SongTable.select(SongTable.filePath)
            .groupBy(SongTable.filePath)
            .having { SongTable.id.count() greater 1L }
            .map { it[SongTable.filePath] }
        return mergeAll(paths.map { path ->
            oldestFirst(SongTable.select(SongTable.id).where { SongTable.filePath eq path }.map { it[SongTable.id].value })
        })
    }

    fun oldestFirst(ids: Collection<UUID>): List<UUID> =
        SongTable.select(SongTable.id)
            .where { SongTable.id inList ids }
            .orderBy(SongTable.inserted to SortOrder.ASC, SongTable.id to SortOrder.ASC)
            .map { it[SongTable.id].value }

    fun mergeAll(groups: List<List<UUID>>): List<Merged> {
        if (groups.none { it.size > 1 }) return emptyList()
        currentDialectMetadata.resetCaches()
        val references = existingReferences()
        return groups.filter { it.size > 1 }.map { group ->
            val kept = group.first()
            val removed = group.drop(1)
            val likedBy = UserSongTable.select(UserSongTable.userId)
                .where { UserSongTable.songId inList removed }
                .mapTo(mutableSetOf()) { it[UserSongTable.userId].value }
            val taggedBy = TimecodeTagTable.select(TimecodeTagTable.userId)
                .where { TimecodeTagTable.songId inList removed }
                .mapTo(mutableSetOf()) { it[TimecodeTagTable.userId].value }
            removed.forEach { duplicate ->
                if (SongArtistTable.select(SongArtistTable.songId).where { SongArtistTable.songId eq kept }.any()) {
                    SongArtistTable.deleteWhere { songId eq duplicate }
                }
                mergeUserSongs(duplicate, kept)
                references.forEach { it.move(duplicate, kept) }
            }
            SongTable.deleteWhere { id inList removed }
            Merged(kept, removed.toSet(), likedBy, taggedBy)
        }
    }

    private fun existingReferences(): List<Reference> {
        val columns = SchemaTables.all.flatMap { it.foreignKeys }
            .filter { it.targetTable == SongTable }
            .flatMap { it.from }
            .distinct()
        val tables = columns.map { it.table }.distinct().filter { it.exists() }.toTypedArray()
        val present = currentDialectMetadata.tableColumns(*tables)
            .mapValues { (_, existing) -> existing.map { it.name.lowercase() }.toSet() }
        val primaryKeys = currentDialectMetadata.existingPrimaryKeys(*tables)
        val uniqueIndices = currentDialectMetadata.existingIndices(*tables)
        return columns.filter { it.nameUnquoted().lowercase() in present[it.table].orEmpty() }.map { column ->
            val table = column.table
            val primaryKey = primaryKeys[table]?.columnNames?.map { name ->
                table.columns.firstOrNull { it.nameUnquoted().equals(name, ignoreCase = true) }
            }
            val keys = listOfNotNull(primaryKey?.takeIf { key -> key.none { it == null } }?.filterNotNull()) +
                uniqueIndices[table].orEmpty().filter { it.unique }.map { it.columns }
            Reference(column, keys.filter { column in it }.distinct())
        }
    }

    private fun Reference.move(duplicate: UUID, kept: UUID) {
        if (keys.isEmpty()) {
            column.repoint(column.isId(duplicate), kept)
            return
        }
        val table = column.table
        val others = keys.flatten().distinct() - column
        val selected = others.ifEmpty { listOf(column) }
        val taken = table.select(selected)
            .where { column.isId(kept) }
            .map { row -> keys.map { key -> (key - column).map { row[it] } } }
        table.select(selected).where { column.isId(duplicate) }.toList().forEach { row ->
            val conflicts = keys.indices.any { index ->
                val values = (keys[index] - column).map { row[it] }
                values.none { it == null } && taken.any { it[index] == values }
            }
            if (!conflicts) {
                column.repoint(others.fold(column.isId(duplicate)) { identity, other -> identity and other.sameAs(row) }, kept)
            }
        }
        table.deleteWhere { column.isId(duplicate) }
    }

    private fun mergeUserSongs(duplicate: UUID, kept: UUID) {
        val columns = listOf(
            UserSongTable.userId,
            UserSongTable.isFavourite,
            UserSongTable.superLikedAt,
            UserSongTable.createdAt,
            UserSongTable.updatedAt,
        )
        val keptRows = UserSongTable.select(columns)
            .where { UserSongTable.songId eq kept }
            .associateBy { it[UserSongTable.userId].value }
        UserSongTable.select(columns).where { UserSongTable.songId eq duplicate }.forEach { row ->
            val existing = keptRows[row[UserSongTable.userId].value] ?: return@forEach
            val superLiked = listOfNotNull(row[UserSongTable.superLikedAt], existing[UserSongTable.superLikedAt]).minOrNull()
            UserSongTable.update({
                (UserSongTable.songId eq kept) and (UserSongTable.userId eq existing[UserSongTable.userId])
            }) {
                it[isFavourite] = row[isFavourite] || existing[isFavourite] || superLiked != null
                it[superLikedAt] = superLiked
                it[createdAt] = minOf(row[createdAt], existing[createdAt])
                it[updatedAt] = maxOf(row[updatedAt], existing[updatedAt])
            }
        }
    }

    private fun <T> Column<T>.isId(id: UUID): Op<Boolean> = EqOp(this, QueryParameter(columnType.valueFromDB(id), columnType))

    private fun <T> Column<T>.sameAs(row: ResultRow): Op<Boolean> {
        val value = row[this]
        return if (value == null) isNull() else EqOp(this, QueryParameter(value, columnType))
    }

    private fun <T> Column<T>.repoint(where: Op<Boolean>, kept: UUID): Int {
        val column = this
        val target = QueryParameter(columnType.valueFromDB(kept), columnType)
        return table.update({ where }) { it[column] = target }
    }
}
