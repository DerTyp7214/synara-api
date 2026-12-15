@file:OptIn(FlowPreview::class)

package dev.dertyp.services.schedule

import dev.dertyp.data.*
import dev.dertyp.plugins.*
import dev.dertyp.services.ScheduledTaskLogService
import dev.dertyp.services.Service
import dev.dertyp.services.TaskHealthService
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.sample
import org.koin.core.component.inject
import java.time.Instant
import kotlin.time.Duration.Companion.seconds

class TaskOverviewService : Service() {
    private val scheduleService by inject<ScheduleService>()
    private val configService by inject<ScheduledTaskConfigurationService>()
    private val logService by inject<ScheduledTaskLogService>()
    private val healthService by inject<TaskHealthService>()

    companion object {
        const val RECENT_RUNS = 10
    }

    val overviewFlow: Flow<List<TaskOverview>>
        get() = merge(
            logService.changes,
            configService.configurationsFlow.map {},
            scheduleService.scheduleChanges.map {},
        )
            .sample(1.seconds)
            .map { getTaskOverview() }

    suspend fun getTaskOverview(): List<TaskOverview> {
        val now = Instant.now()
        val stored = configService.getConfigurations().associateBy { it.key }
        val defaults = WorkerTasks.defaults.associateBy { it.key }
        val managed = scheduleService.getManagedTasks()
        val queued = scheduleService.getScheduledTasks()
        val (keyedQueue, unkeyedQueue) = queued.partition { it.key != null }
        val keys = (defaults.keys + managed.keys).toSortedSet()

        val logNames = keys.associateWith { managed[it]?.name ?: WorkerTasks.byKey[it]?.name ?: it }
        val logs = logService.logsOf(logNames.values + unkeyedQueue.mapNotNull { it.name })
        val health = healthByKey(healthService.getHealthReport())

        fun runsOf(name: String?): List<ScheduledTaskLog> = name?.let { logs[it] }.orEmpty()

        val keyed = keys.associateWith { key ->
            val config = stored[key] ?: defaults[key]
            val runs = runsOf(logNames.getValue(key))
            TaskOverview(
                key = key,
                id = null,
                name = config?.name ?: managed[key]?.name ?: key,
                kind = config?.trigger.kind(),
                enabled = config?.enabled ?: false,
                trigger = config?.trigger,
                dependsOn = (config?.trigger as? TriggerDefinition.AfterTask)?.dependencyKey,
                nextRunAt = keyedQueue.filter { it.key == key }.mapNotNull { it.trigger.nextRunAt() }.minOrNull(),
                estimatedNextRunAt = null,
                running = runs.firstOrNull { it.status == TaskStatus.RUNNING },
                recentRuns = runs.recentRuns(),
                health = health[key],
            )
        }

        val lastSuccessDuration = keys.associateWith { key ->
            runsOf(logNames.getValue(key))
                .firstOrNull { it.status == TaskStatus.SUCCESS }
                ?.let { it.endTime - it.startTime }
                ?: 0L
        }

        fun estimate(key: String, visiting: Set<String>): Long? {
            val task = keyed[key] ?: return null
            if (key in visiting || !task.enabled || task.kind != TaskKind.AFTER_TASK) return null
            val parentKey = task.dependsOn ?: return null
            val parent = keyed[parentKey]?.takeIf { it.enabled } ?: return null
            val parentStart = parent.running?.startTime
                ?: parent.nextRunAt
                ?: estimate(parentKey, visiting + key)
                ?: return null
            return maxOf(parentStart + lastSuccessDuration.getValue(parentKey), now.toEpochMilli())
        }

        val keyedOverviews = keyed.map { (key, task) ->
            if (task.nextRunAt == null) task.copy(estimatedNextRunAt = estimate(key, emptySet())) else task
        }

        val unkeyedOverviews = unkeyedQueue.map { scheduled ->
            val runs = runsOf(scheduled.name)
            val trigger = scheduled.trigger
            TaskOverview(
                key = null,
                id = scheduled.id,
                name = scheduled.name ?: "Unnamed task",
                kind = trigger.kind(),
                enabled = true,
                trigger = null,
                dependsOn = scheduled.dependsOn ?: (trigger as? TaskCompletionTrigger)?.dependencyKey,
                nextRunAt = trigger.nextRunAt(),
                estimatedNextRunAt = null,
                running = runs.firstOrNull { it.status == TaskStatus.RUNNING },
                recentRuns = runs.recentRuns(),
                health = null,
            )
        }

        return (keyedOverviews + unkeyedOverviews).sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
    }

    private fun List<ScheduledTaskLog>.recentRuns(): List<TaskRunSummary> =
        filter { it.status != TaskStatus.RUNNING }
            .take(RECENT_RUNS)
            .map { TaskRunSummary(it.status, it.startTime, it.endTime, it.message) }

    private fun Trigger.nextRunAt(): Long? =
        scheduledTime.takeIf { it != Instant.MAX && it != Instant.MIN }?.toEpochMilli()

    private fun TriggerDefinition?.kind(): TaskKind = when (this) {
        is TriggerDefinition.Cron -> TaskKind.CRON
        is TriggerDefinition.Interval -> TaskKind.INTERVAL
        is TriggerDefinition.AfterTask -> TaskKind.AFTER_TASK
        TriggerDefinition.Manual, null -> TaskKind.MANUAL
    }

    private fun Trigger.kind(): TaskKind = when (this) {
        is CronTrigger -> TaskKind.CRON
        is ScheduleTrigger -> if (doesRepeat()) TaskKind.INTERVAL else TaskKind.ONE_OFF
        is TaskCompletionTrigger -> TaskKind.AFTER_TASK
        is EventTrigger, is CustomTrigger -> TaskKind.EVENT
    }

    private fun healthByKey(report: AdminHealthReport): Map<String, TaskHealthCheck> {
        fun HealthCheck.forKey(key: String) = TaskHealthCheck(key, status, lastRunAt, lastSuccessAt, message)
        return report.tasks.associateBy { it.key } + listOf(
            report.backups.database.forKey(TaskKeys.DATABASE_BACKUP),
            report.backups.userPlaylists.forKey(TaskKeys.USER_PLAYLIST_BACKUP),
            report.backups.listens.forKey(TaskKeys.LISTEN_BACKUP),
        ).associateBy { it.key }
    }
}
