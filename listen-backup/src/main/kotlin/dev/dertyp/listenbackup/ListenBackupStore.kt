package dev.dertyp.listenbackup

import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.java.javaUUID
import org.jetbrains.exposed.v1.core.count
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.max
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.batchUpsert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.util.UUID
import javax.sql.DataSource

object BackupListenTable : Table("backup_listen") {
    val id = javaUUID("id")
    val serverId = javaUUID("serverId")
    val userId = javaUUID("userId").nullable()
    val songId = javaUUID("songId").nullable()
    val recordingMbid = javaUUID("recordingMbid").nullable()
    val recordingMsid = javaUUID("recordingMsid").nullable()
    val releaseMbid = javaUUID("releaseMbid").nullable()
    val isrcs = text("isrcs").nullable()
    val artistMbids = text("artistMbids").nullable()
    val trackName = text("trackName").nullable()
    val artistName = text("artistName").nullable()
    val releaseName = text("releaseName").nullable()
    val listenedAt = long("listenedAt")
    val msPlayed = long("msPlayed").nullable()
    val updatedAt = long("updatedAt")
    val receivedAt = long("receivedAt")

    override val primaryKey = PrimaryKey(id)

    init {
        index(false, serverId, updatedAt)
        index(false, userId, listenedAt)
    }
}

class ListenBackupStore(dataSource: DataSource) {
    private val database = Database.connect(dataSource)

    init {
        transaction(database) {
            SchemaUtils.create(BackupListenTable)
        }
    }

    fun count(): Long = transaction(database) {
        BackupListenTable.select(BackupListenTable.id.count()).single()[BackupListenTable.id.count()]
    }

    fun status(serverId: UUID?): ListenBackupStatus = transaction(database) {
        val countExpr = BackupListenTable.id.count()
        val maxUpdated = BackupListenTable.updatedAt.max()
        val maxReceived = BackupListenTable.receivedAt.max()
        val query = BackupListenTable.select(countExpr, maxUpdated, maxReceived)
        if (serverId != null) query.where { BackupListenTable.serverId eq serverId }
        val row = query.single()
        ListenBackupStatus(
            serverId = serverId,
            listenCount = row[countExpr],
            lastReceivedAt = row[maxReceived],
            maxUpdatedAt = row[maxUpdated],
        )
    }

    fun upsert(batch: ListenBackupBatch): Int {
        if (batch.listens.isEmpty()) return 0
        val now = System.currentTimeMillis()
        transaction(database) {
            BackupListenTable.batchUpsert(batch.listens) { listen ->
                this[BackupListenTable.id] = listen.id
                this[BackupListenTable.serverId] = batch.serverId
                this[BackupListenTable.userId] = listen.userId
                this[BackupListenTable.songId] = listen.songId
                this[BackupListenTable.recordingMbid] = listen.recordingMbid
                this[BackupListenTable.recordingMsid] = listen.recordingMsid
                this[BackupListenTable.releaseMbid] = listen.releaseMbid
                this[BackupListenTable.isrcs] = listen.isrcs
                this[BackupListenTable.artistMbids] = listen.artistMbids
                this[BackupListenTable.trackName] = listen.trackName
                this[BackupListenTable.artistName] = listen.artistName
                this[BackupListenTable.releaseName] = listen.releaseName
                this[BackupListenTable.listenedAt] = listen.listenedAt
                this[BackupListenTable.msPlayed] = listen.msPlayed
                this[BackupListenTable.updatedAt] = listen.updatedAt
                this[BackupListenTable.receivedAt] = now
            }
        }
        return batch.listens.size
    }

    fun page(serverId: UUID, afterUpdatedAt: Long?, afterId: UUID?, limit: Int): ListenBackupPage {
        require(afterId == null || afterUpdatedAt != null) { "afterId requires afterUpdatedAt" }
        val size = limit.coerceIn(1, ListenBackupProtocol.MAX_PAGE_LIMIT)
        val rows = transaction(database) {
            val query = BackupListenTable.selectAll()
                .where { BackupListenTable.serverId eq serverId }
            if (afterUpdatedAt != null) {
                query.andWhere {
                    if (afterId == null) {
                        BackupListenTable.updatedAt greater afterUpdatedAt
                    } else {
                        (BackupListenTable.updatedAt greater afterUpdatedAt) or
                            ((BackupListenTable.updatedAt eq afterUpdatedAt) and (BackupListenTable.id greater afterId))
                    }
                }
            }
            query
                .orderBy(BackupListenTable.updatedAt to SortOrder.ASC, BackupListenTable.id to SortOrder.ASC)
                .limit(size + 1)
                .map { it.toBackupListen() }
        }
        return ListenBackupPage(listens = rows.take(size), hasMore = rows.size > size)
    }

    fun servers(): List<ListenBackupServer> = transaction(database) {
        val countExpr = BackupListenTable.id.count()
        val maxUpdated = BackupListenTable.updatedAt.max()
        val maxReceived = BackupListenTable.receivedAt.max()
        BackupListenTable.select(BackupListenTable.serverId, countExpr, maxUpdated, maxReceived)
            .groupBy(BackupListenTable.serverId)
            .orderBy(maxReceived to SortOrder.DESC)
            .map {
                ListenBackupServer(
                    serverId = it[BackupListenTable.serverId],
                    listenCount = it[countExpr],
                    lastReceivedAt = it[maxReceived],
                    maxUpdatedAt = it[maxUpdated],
                )
            }
    }

    private fun ResultRow.toBackupListen() = BackupListen(
        id = this[BackupListenTable.id],
        userId = this[BackupListenTable.userId],
        songId = this[BackupListenTable.songId],
        recordingMbid = this[BackupListenTable.recordingMbid],
        recordingMsid = this[BackupListenTable.recordingMsid],
        releaseMbid = this[BackupListenTable.releaseMbid],
        isrcs = this[BackupListenTable.isrcs],
        artistMbids = this[BackupListenTable.artistMbids],
        trackName = this[BackupListenTable.trackName],
        artistName = this[BackupListenTable.artistName],
        releaseName = this[BackupListenTable.releaseName],
        listenedAt = this[BackupListenTable.listenedAt],
        msPlayed = this[BackupListenTable.msPlayed],
        updatedAt = this[BackupListenTable.updatedAt],
    )
}
