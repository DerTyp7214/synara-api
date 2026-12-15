package dev.dertyp.core

import dev.dertyp.data.TaskStatus
import dev.dertyp.plugins.CronTrigger
import dev.dertyp.plugins.ScheduleTrigger
import dev.dertyp.plugins.Task
import dev.dertyp.services.ScheduledTaskLogService
import dev.dertyp.services.schedule.CronPresets
import dev.dertyp.services.schedule.ScheduledTask
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.jetbrains.annotations.Range
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.time.Duration
import java.time.Instant
import kotlin.time.Duration as KDuration

interface TaskContext {
    suspend fun updateProgress(progress: Double, vararg logs: String)
    suspend fun log(line: String)
}

suspend fun KoinComponent.logTask(name: String, block: suspend TaskContext.() -> Map<String, Any?>) {
    val logService by inject<ScheduledTaskLogService>()
    val startTime = Instant.now().toEpochMilli()
    val runningId = logService.startLog(name, startTime).value

    class TaskContextImpl : TaskContext {
        @Volatile
        var currentProgress = 0.0
        val currentLogs = mutableListOf<String>()

        override suspend fun updateProgress(progress: Double, vararg logs: String) {
            currentProgress = progress
            val logsSnapshot = synchronized(currentLogs) {
                if (logs.isNotEmpty()) {
                    currentLogs.clear()
                    currentLogs.addAll(logs.takeLast(5))
                }
                ArrayList(currentLogs)
            }
            logService.updateProgress(runningId, currentProgress, logsSnapshot)
        }

        override suspend fun log(line: String) {
            val logsSnapshot = synchronized(currentLogs) {
                currentLogs.add(line)
                while (currentLogs.size > 5) {
                    currentLogs.removeAt(0)
                }
                ArrayList(currentLogs)
            }
            logService.updateProgress(runningId, currentProgress, logsSnapshot)
        }
    }

    val context = TaskContextImpl()

    try {
        val details = block(context)
        logService.logTask(
            name,
            startTime,
            Instant.now().toEpochMilli(),
            TaskStatus.SUCCESS,
            details = details.mapValues { it.value.toString() },
            progress = context.currentProgress,
            logs = synchronized(context.currentLogs) { ArrayList(context.currentLogs) },
            runningId = runningId,
        )
    } catch (e: Throwable) {
        withContext(NonCancellable) {
            logService.logTask(
                name,
                startTime,
                Instant.now().toEpochMilli(),
                TaskStatus.FAILURE,
                message = e.message,
                progress = context.currentProgress,
                logs = synchronized(context.currentLogs) { ArrayList(context.currentLogs) },
                runningId = runningId,
            )
        }
        throw e
    }
}

infix fun Task.scheduleIn(duration: Duration) = ScheduledTask(
    trigger = ScheduleTrigger(scheduledTime = Instant.now() + duration),
    task = this
)

infix fun Task.scheduleIn(duration: KDuration) = ScheduledTask(
    trigger = ScheduleTrigger(scheduledTime = Instant.now() + duration),
    task = this
)

infix fun Task.schedule(cronExpression: String) = ScheduledTask(
    trigger = CronTrigger(cronExpression, scheduledTime = CronTrigger(cronExpression).nextExecution()),
    task = this
)

fun Task.dailyAt(
    hour: @Range(from = 0, to = 23) Int,
    minute: @Range(from = 0, to = 59) Int = 0
) = ScheduledTask(
    trigger = CronPresets.dailyAt(hour, minute),
    task = this
)

fun Task.weeklyOn(
    dayOfWeek: @Range(from = 1, to = 7) Int,
    hour: @Range(from = 0, to = 23) Int = 0,
    minute: @Range(from = 0, to = 59) Int = 0
) = ScheduledTask(
    trigger = CronPresets.weeklyOn(dayOfWeek, hour, minute),
    task = this
)

fun Task.hourlyAt(
    minute: @Range(from = 0, to = 59) Int = 0
) = ScheduledTask(
    trigger = CronPresets.hourlyAt(minute),
    task = this
)
