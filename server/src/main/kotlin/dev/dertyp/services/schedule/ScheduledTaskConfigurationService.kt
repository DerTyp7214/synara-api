package dev.dertyp.services.schedule

import dev.dertyp.core.ApplicationScope
import dev.dertyp.data.TaskConfiguration
import dev.dertyp.data.TaskOverview
import dev.dertyp.data.TriggerDefinition
import dev.dertyp.db.ScheduledTaskConfigurationTable
import dev.dertyp.core.db.dbQuery
import dev.dertyp.plugins.CronTrigger
import dev.dertyp.services.IScheduledTaskConfigurationService
import dev.dertyp.services.Service
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.onStart
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.upsert
import org.koin.core.component.inject

class RpcScheduledTaskConfigurationService(
    private val configService: ScheduledTaskConfigurationService,
    private val scheduleService: ScheduleService,
    private val overviewService: TaskOverviewService,
) : IScheduledTaskConfigurationService {
    override suspend fun getConfigurations(): List<TaskConfiguration> {
        return configService.getConfigurations()
    }

    override suspend fun updateConfiguration(configuration: TaskConfiguration) {
        configService.updateConfiguration(configuration)
    }

    override fun observeConfigurations(): Flow<List<TaskConfiguration>> {
        return configService.configurationsFlow
    }

    override suspend fun triggerTask(key: String): Boolean {
        return scheduleService.triggerTask(key)
    }

    override suspend fun getTaskOverview(): List<TaskOverview> {
        return overviewService.getTaskOverview()
    }

    override fun observeTaskOverview(): Flow<List<TaskOverview>> {
        return overviewService.overviewFlow
    }

    override suspend fun cancelTask(key: String): Boolean {
        return scheduleService.cancelTask(key)
    }
}

class ScheduledTaskConfigurationService : Service() {
    companion object {
        val DEFAULTS: List<TaskConfiguration>
            get() = WorkerTasks.defaults
    }

    private val scheduleService by inject<ScheduleService>()

    private val _configurationsFlow = MutableSharedFlow<List<TaskConfiguration>>(replay = 1)
    val configurationsFlow: Flow<List<TaskConfiguration>> = _configurationsFlow.onStart {
        emit(getConfigurations())
    }

    suspend fun getConfigurations(): List<TaskConfiguration> = dbQuery {
        ScheduledTaskConfigurationTable.selectAll().map {
            TaskConfiguration(
                key = it[ScheduledTaskConfigurationTable.id].value,
                name = it[ScheduledTaskConfigurationTable.name],
                enabled = it[ScheduledTaskConfigurationTable.enabled],
                trigger = ApplicationScope.json.decodeFromString<TriggerDefinition>(it[ScheduledTaskConfigurationTable.trigger])
            )
        }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
    }

    suspend fun updateConfiguration(configuration: TaskConfiguration) {
        validate(configuration)
        dbQuery {
            ScheduledTaskConfigurationTable.upsert(ScheduledTaskConfigurationTable.id) {
                it[id] = configuration.key
                it[name] = configuration.name
                it[enabled] = configuration.enabled
                it[trigger] = ApplicationScope.json.encodeToString(configuration.trigger)
            }
        }
        _configurationsFlow.emit(getConfigurations())
    }

    private suspend fun validate(configuration: TaskConfiguration) {
        val knownKeys = WorkerTasks.byKey.keys + scheduleService.getManagedTasks().keys
        require(configuration.key in knownKeys) { "Unknown task key: ${configuration.key}" }
        when (val trigger = configuration.trigger) {
            is TriggerDefinition.Cron -> try {
                CronTrigger(trigger.expression)
            } catch (e: Exception) {
                throw IllegalArgumentException("Invalid cron expression '${trigger.expression}': ${e.message}", e)
            }

            is TriggerDefinition.Interval ->
                require(trigger.intervalSeconds > 0) { "The interval must be at least one second" }

            is TriggerDefinition.AfterTask -> {
                require(trigger.dependencyKey in knownKeys) { "Unknown dependency task key: ${trigger.dependencyKey}" }
                val triggers = (WorkerTasks.defaults + getConfigurations()).associate { it.key to it.trigger } +
                    (configuration.key to trigger)
                val chain = mutableListOf(configuration.key)
                var next: String? = trigger.dependencyKey
                while (next != null) {
                    require(next !in chain) {
                        "The trigger of ${configuration.key} forms a dependency cycle: ${(chain + next).joinToString(" -> ")}"
                    }
                    chain += next
                    next = (triggers[next] as? TriggerDefinition.AfterTask)?.dependencyKey
                }
            }

            TriggerDefinition.Manual -> {}
        }
    }

    suspend fun ensureDefaults(defaults: List<TaskConfiguration>) {
        val existing = getConfigurations().map { it.key }.toSet()
        defaults.filter { it.key !in existing }.forEach {
            updateConfiguration(it)
        }
    }
}
