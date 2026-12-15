@file:OptIn(ExperimentalSerializationApi::class, FlowPreview::class)

package dev.dertyp.services

import dev.dertyp.core.ApplicationScope
import dev.dertyp.data.AdminHealthReport
import dev.dertyp.data.ScheduledTaskLog
import dev.dertyp.data.TaskStatus
import dev.dertyp.data.User
import dev.dertyp.db.ScheduledTaskLogTable
import dev.dertyp.core.db.dbQuery
import dev.dertyp.serializers.AppCbor
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.encodeToByteArray
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.core.notInList
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import java.time.Instant
import java.util.UUID

class RpcScheduledTaskLogService(
    private val user: User,
    private val logService: ScheduledTaskLogService,
    private val healthService: TaskHealthService,
) : IScheduledTaskLogService {
    override suspend fun getGroupedLogs(): Map<String, List<ScheduledTaskLog>> {
        if (!user.isAdmin) {
            throw SecurityException("Only admins can access scheduled task logs")
        }
        return logService.getGroupedLogs()
    }

    override fun observeGroupedLogs(): Flow<Map<String, List<ScheduledTaskLog>>> {
        if (!user.isAdmin) {
            throw SecurityException("Only admins can access scheduled task logs")
        }
        return logService.groupedLogsFlow
    }

    override suspend fun getHealthReport(): AdminHealthReport {
        if (!user.isAdmin) {
            throw SecurityException("Only admins can access the health report")
        }
        return healthService.getHealthReport()
    }
}

class ScheduledTaskLogService : Service() {
    private val updateTrigger = MutableSharedFlow<Unit>(replay = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    val changes: Flow<Unit> = updateTrigger.onStart { emit(Unit) }

    val groupedLogsFlow: Flow<Map<String, List<ScheduledTaskLog>>> = changes
        .sample(1.seconds)
        .map { getGroupedLogs() }

    private fun triggerUpdate() {
        updateTrigger.tryEmit(Unit)
    }

    suspend fun startLog(taskName: String, startTime: Long) = dbQuery {
        val id = ScheduledTaskLogTable.insert {
            it[ScheduledTaskLogTable.taskName] = taskName
            it[ScheduledTaskLogTable.startTime] = startTime
            it[ScheduledTaskLogTable.endTime] = 0
            it[ScheduledTaskLogTable.status] = TaskStatus.RUNNING
        } get ScheduledTaskLogTable.id
        triggerUpdate()
        id
    }

    suspend fun updateProgress(runningId: UUID, progress: Double, logs: List<String>) = dbQuery {
        ScheduledTaskLogTable.update({ ScheduledTaskLogTable.id eq runningId }) {
            it[ScheduledTaskLogTable.progress] = progress
            it[ScheduledTaskLogTable.logs] = ApplicationScope.json.encodeToString(logs)
        }
        triggerUpdate()
    }

    suspend fun logTask(
        taskName: String,
        startTime: Long,
        endTime: Long,
        status: TaskStatus,
        message: String? = null,
        details: Map<String, String>? = null,
        progress: Double = 0.0,
        logs: List<String> = emptyList(),
        runningId: UUID? = null
    ) {
        dbQuery {
            if (runningId != null) {
                ScheduledTaskLogTable.update({ ScheduledTaskLogTable.id eq runningId }) {
                    it[ScheduledTaskLogTable.taskName] = taskName
                    it[ScheduledTaskLogTable.startTime] = startTime
                    it[ScheduledTaskLogTable.endTime] = endTime
                    it[ScheduledTaskLogTable.status] = status
                    it[ScheduledTaskLogTable.message] = message
                    it[ScheduledTaskLogTable.details] = details?.let { details -> AppCbor.encodeToByteArray(details) }
                    it[ScheduledTaskLogTable.progress] = progress
                    it[ScheduledTaskLogTable.logs] = ApplicationScope.json.encodeToString(logs)
                    it[ScheduledTaskLogTable.logTime] = Instant.now().toEpochMilli()
                }
            } else {
                ScheduledTaskLogTable.insert {
                    it[ScheduledTaskLogTable.taskName] = taskName
                    it[ScheduledTaskLogTable.startTime] = startTime
                    it[ScheduledTaskLogTable.endTime] = endTime
                    it[ScheduledTaskLogTable.status] = status
                    it[ScheduledTaskLogTable.message] = message
                    it[ScheduledTaskLogTable.details] = details?.let { details -> AppCbor.encodeToByteArray(details) }
                    it[ScheduledTaskLogTable.progress] = progress
                    it[ScheduledTaskLogTable.logs] = ApplicationScope.json.encodeToString(logs)
                }
            }

            val taskLogs = ScheduledTaskLogTable.selectAll()
                .where { ScheduledTaskLogTable.taskName eq taskName }
                .orderBy(ScheduledTaskLogTable.logTime, SortOrder.DESC)
                .toList()

            if (taskLogs.size > 100) {
                val idsToKeep = taskLogs.take(100).map { it[ScheduledTaskLogTable.id] }
                ScheduledTaskLogTable.deleteWhere {
                    (ScheduledTaskLogTable.taskName eq taskName) and (id notInList idsToKeep)
                }
            }
        }
        triggerUpdate()
    }

    private fun ResultRow.toLog() = ScheduledTaskLog(
        id = this[ScheduledTaskLogTable.id].value,
        taskName = this[ScheduledTaskLogTable.taskName],
        startTime = this[ScheduledTaskLogTable.startTime],
        endTime = this[ScheduledTaskLogTable.endTime],
        status = this[ScheduledTaskLogTable.status],
        message = this[ScheduledTaskLogTable.message],
        details = this[ScheduledTaskLogTable.details]?.let { bytes ->
            AppCbor.decodeFromByteArray<Map<String, String>>(
                bytes
            )
        },
        progress = this[ScheduledTaskLogTable.progress],
        logs = try {
            ApplicationScope.json.decodeFromString<List<String>>(this[ScheduledTaskLogTable.logs])
        } catch (_: Exception) {
            emptyList()
        },
        logTime = this[ScheduledTaskLogTable.logTime]
    )

    suspend fun getGroupedLogs(): Map<String, List<ScheduledTaskLog>> = dbQuery {
        ScheduledTaskLogTable.selectAll()
            .orderBy(ScheduledTaskLogTable.logTime, SortOrder.DESC)
            .map { it.toLog() }
            .groupBy { it.taskName }.toSortedMap(String.CASE_INSENSITIVE_ORDER)
    }

    suspend fun logsOf(taskNames: Collection<String>): Map<String, List<ScheduledTaskLog>> = dbQuery {
        ScheduledTaskLogTable.selectAll()
            .where { ScheduledTaskLogTable.taskName inList taskNames }
            .orderBy(ScheduledTaskLogTable.startTime, SortOrder.DESC)
            .map { it.toLog() }
            .groupBy { it.taskName }
    }

    private fun settledRuns(taskName: String): List<UUID> =
        ScheduledTaskLogTable.select(ScheduledTaskLogTable.id)
            .where { ScheduledTaskLogTable.taskName eq taskName }
            .andWhere { ScheduledTaskLogTable.status neq TaskStatus.RUNNING }
            .map { it[ScheduledTaskLogTable.id].value }

    private fun firstRunBesides(taskName: String, settled: List<UUID>): UUID? =
        ScheduledTaskLogTable.select(ScheduledTaskLogTable.id)
            .where { ScheduledTaskLogTable.taskName eq taskName }
            .andWhere { ScheduledTaskLogTable.id notInList settled }
            .orderBy(ScheduledTaskLogTable.startTime, SortOrder.ASC)
            .firstOrNull()?.get(ScheduledTaskLogTable.id)?.value

    suspend fun startRun(taskName: String, startTimeout: Duration, start: suspend () -> Unit): UUID? {
        val settled = dbQuery { settledRuns(taskName) }
        start()
        return withTimeoutOrNull(startTimeout) {
            changes.mapNotNull { dbQuery { firstRunBesides(taskName, settled) } }.first()
        }
    }

    suspend fun awaitFinished(runId: UUID, timeout: Duration): ScheduledTaskLog? = withTimeoutOrNull(timeout) {
        changes
            .map {
                dbQuery {
                    ScheduledTaskLogTable.selectAll()
                        .where { ScheduledTaskLogTable.id eq runId }
                        .singleOrNull()?.toLog()
                        ?: throw IllegalStateException("The log of task run $runId is gone")
                }
            }
            .first { it.status != TaskStatus.RUNNING }
    }

    suspend fun cleanupRunningLogs() = dbQuery {
        logger.info("Cleaning up stuck running task logs")
        ScheduledTaskLogTable.deleteWhere { status eq TaskStatus.RUNNING }
        triggerUpdate()
    }
}
