package dev.dertyp.services

import dev.dertyp.core.db.dbQuery
import dev.dertyp.data.AdminHealthReport
import dev.dertyp.data.BackupHealth
import dev.dertyp.data.HealthCheck
import dev.dertyp.data.HealthStatus
import dev.dertyp.data.TaskConfiguration
import dev.dertyp.data.TaskHealthCheck
import dev.dertyp.data.TaskKeys
import dev.dertyp.data.TaskStatus
import dev.dertyp.data.TriggerDefinition
import dev.dertyp.db.ListenBackupConfigTable
import dev.dertyp.db.ScheduledTaskLogTable
import dev.dertyp.plugins.CronTrigger
import dev.dertyp.services.schedule.ScheduledTaskConfigurationService
import dev.dertyp.services.schedule.WorkerTasks
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.koin.core.component.inject
import java.time.Duration
import java.time.Instant

class TaskHealthService : Service() {
    private val configService by inject<ScheduledTaskConfigurationService>()

    companion object {
        val BACKUP_KEYS = setOf(TaskKeys.DATABASE_BACKUP, TaskKeys.USER_PLAYLIST_BACKUP, TaskKeys.LISTEN_BACKUP)
        val MIN_STUCK_AFTER: Duration = Duration.ofHours(12)
        const val OVERDUE_INTERVALS = 2L
    }

    private class Run(val startTime: Long, val endTime: Long, val status: TaskStatus, val message: String?)

    private data class Check(
        val status: HealthStatus,
        val lastRunAt: Long?,
        val lastSuccessAt: Long?,
        val message: String?,
    ) {
        fun atLeast(status: HealthStatus, message: String): Check =
            if (status > this.status) copy(status = status, message = message) else this

        fun toHealthCheck() = HealthCheck(status, lastRunAt, lastSuccessAt, message)

        fun toTaskHealthCheck(key: String) = TaskHealthCheck(key, status, lastRunAt, lastSuccessAt, message)
    }

    private class ListenBackupState(val enabled: Boolean, val lastError: String?)

    suspend fun getHealthReport(): AdminHealthReport {
        val now = Instant.now()
        val stored = configService.getConfigurations().associateBy { it.key }
        val configs = WorkerTasks.defaults.map { stored[it.key] ?: it }.associateBy { it.key }
        val names = WorkerTasks.byKey.mapValues { it.value.name }

        val runs = dbQuery {
            ScheduledTaskLogTable
                .select(
                    ScheduledTaskLogTable.taskName,
                    ScheduledTaskLogTable.startTime,
                    ScheduledTaskLogTable.endTime,
                    ScheduledTaskLogTable.status,
                    ScheduledTaskLogTable.message,
                )
                .where { ScheduledTaskLogTable.taskName inList names.values }
                .groupBy(
                    { it[ScheduledTaskLogTable.taskName] },
                    {
                        Run(
                            startTime = it[ScheduledTaskLogTable.startTime],
                            endTime = it[ScheduledTaskLogTable.endTime],
                            status = it[ScheduledTaskLogTable.status],
                            message = it[ScheduledTaskLogTable.message],
                        )
                    },
                )
        }
        val listenBackup = dbQuery {
            ListenBackupConfigTable.selectAll()
                .where { ListenBackupConfigTable.id eq ListenBackupConfigTable.DEFAULT_KEY }
                .singleOrNull()
                ?.let { ListenBackupState(it[ListenBackupConfigTable.enabled], it[ListenBackupConfigTable.lastError]) }
                ?: ListenBackupState(enabled = false, lastError = null)
        }

        fun runCheck(key: String): Check = taskCheck(configs.getValue(key), runs[names.getValue(key)].orEmpty(), now)

        fun backupCheck(key: String): Check {
            val config = configs.getValue(key)
            val check = runCheck(key)
            return when {
                !config.enabled -> check.atLeast(HealthStatus.WARNING, "The backup is disabled")
                check.lastSuccessAt == null -> check.atLeast(HealthStatus.WARNING, "No successful backup is recorded")
                else -> check
            }
        }

        val listensCheck = backupCheck(TaskKeys.LISTEN_BACKUP).let { check ->
            when {
                listenBackup.lastError != null -> check.atLeast(HealthStatus.ERROR, listenBackup.lastError)
                !listenBackup.enabled -> check.atLeast(HealthStatus.WARNING, "The listen backup is disabled")
                else -> check
            }
        }

        val backups = BackupHealth(
            database = backupCheck(TaskKeys.DATABASE_BACKUP).toHealthCheck(),
            userPlaylists = backupCheck(TaskKeys.USER_PLAYLIST_BACKUP).toHealthCheck(),
            listens = listensCheck.toHealthCheck(),
        )
        val tasks = configs.values
            .filter { it.key !in BACKUP_KEYS && it.enabled }
            .sortedBy { it.key }
            .map { runCheck(it.key).toTaskHealthCheck(it.key) }

        val status = (listOf(backups.database.status, backups.userPlaylists.status, backups.listens.status) +
            tasks.map { it.status }).max()

        return AdminHealthReport(status = status, backups = backups, tasks = tasks)
    }

    private fun taskCheck(config: TaskConfiguration, runs: List<Run>, now: Instant): Check {
        val lastFinished = runs.filter { it.status != TaskStatus.RUNNING }.maxByOrNull { it.startTime }
        val oldestRunning = runs.filter { it.status == TaskStatus.RUNNING }.minByOrNull { it.startTime }
        val lastSuccessAt = runs.filter { it.status == TaskStatus.SUCCESS }.maxOfOrNull { it.endTime }
        val interval = scheduleInterval(config.trigger, now)
        val stuckAfter = interval?.multipliedBy(OVERDUE_INTERVALS)?.let { maxOf(it, MIN_STUCK_AFTER) } ?: MIN_STUCK_AFTER

        val check = Check(
            status = HealthStatus.OK,
            lastRunAt = runs.maxOfOrNull { it.startTime },
            lastSuccessAt = lastSuccessAt,
            message = null,
        )

        return when {
            lastFinished?.status == TaskStatus.FAILURE ->
                check.atLeast(HealthStatus.ERROR, lastFinished.message ?: "The last run failed")

            oldestRunning != null && Instant.ofEpochMilli(oldestRunning.startTime) < now - stuckAfter ->
                check.atLeast(
                    HealthStatus.WARNING,
                    "Running since ${Instant.ofEpochMilli(oldestRunning.startTime)} without finishing",
                )

            oldestRunning == null && interval != null && lastSuccessAt != null &&
                Instant.ofEpochMilli(lastSuccessAt) < now - interval.multipliedBy(OVERDUE_INTERVALS) ->
                check.atLeast(HealthStatus.WARNING, "No successful run since ${Instant.ofEpochMilli(lastSuccessAt)}")

            else -> check
        }
    }

    private fun scheduleInterval(trigger: TriggerDefinition, now: Instant): Duration? = when (trigger) {
        is TriggerDefinition.Cron -> {
            val cron = CronTrigger(trigger.expression)
            val next = cron.nextExecution(now)
            val following = cron.nextExecution(next)
            if (next == Instant.MIN || following == Instant.MIN) null else Duration.between(next, following)
        }

        is TriggerDefinition.Interval -> Duration.ofSeconds(trigger.intervalSeconds)
        is TriggerDefinition.AfterTask, TriggerDefinition.Manual -> null
    }
}
