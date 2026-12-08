package dev.dertyp.services

import dev.dertyp.PlatformUUID
import dev.dertyp.audio.SynaraIdTag
import dev.dertyp.core.db.dbQuery
import dev.dertyp.data.EntityType
import dev.dertyp.db.SongTable
import dev.dertyp.db.SongVariantKind
import dev.dertyp.db.SongVariantTable
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.update
import org.koin.core.component.inject
import java.io.File

data class SynaraIdTarget(val songId: PlatformUUID, val path: String, val atmos: Boolean)

class SynaraIdService : Service() {
    private val entityEvents by inject<EntityEventPublisher>()

    suspend fun targets(): List<SynaraIdTarget> = dbQuery {
        val songs = SongTable.select(SongTable.id, SongTable.filePath)
            .map { SynaraIdTarget(it[SongTable.id].value, it[SongTable.filePath], atmos = false) }
        val variants = SongVariantTable.select(SongVariantTable.songId, SongVariantTable.path)
            .where { SongVariantTable.kind eq SongVariantKind.ATMOS }
            .map { SynaraIdTarget(it[SongVariantTable.songId].value, it[SongVariantTable.path], atmos = true) }
        songs + variants
    }

    suspend fun tag(target: SynaraIdTarget): Boolean {
        val file = File(target.path)
        if (!file.isFile || !SynaraIdTag.ensure(file, target.songId)) return false
        val size = file.length()
        dbQuery {
            val updated = if (target.atmos) {
                SongVariantTable.update({
                    (SongVariantTable.songId eq target.songId) and
                        (SongVariantTable.kind eq SongVariantKind.ATMOS) and
                        (SongVariantTable.path eq target.path)
                }) { it[fileSize] = size }
            } else {
                SongTable.update({ (SongTable.id eq target.songId) and (SongTable.filePath eq target.path) }) {
                    it[fileSize] = size
                }
            }
            if (updated > 0) entityEvents.updated(EntityType.SONG, listOf(target.songId))
        }
        return true
    }
}
