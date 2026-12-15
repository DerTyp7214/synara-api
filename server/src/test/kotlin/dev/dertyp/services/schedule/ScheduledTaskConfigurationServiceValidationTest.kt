package dev.dertyp.services.schedule

import dev.dertyp.DbDialect
import dev.dertyp.TestDatabase
import dev.dertyp.data.TaskConfiguration
import dev.dertyp.data.TaskKeys
import dev.dertyp.data.TriggerDefinition
import dev.dertyp.db.ScheduledTaskConfigurationTable
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.parallel.Isolated
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.koin.test.KoinTest
import org.koin.test.inject

@Isolated
class ScheduledTaskConfigurationServiceValidationTest : KoinTest {
    private val service by inject<ScheduledTaskConfigurationService>()
    private val scheduleService by inject<ScheduleService>()

    private fun setup(dialect: DbDialect) {
        TestDatabase.connect(dialect, "task_config_validation_test", ScheduledTaskConfigurationTable)
        startKoin {
            modules(module {
                single { ScheduledTaskConfigurationService() }
                single { ScheduleService() }
            })
        }
    }

    @AfterEach
    fun tearDown() {
        stopKoin()
        TestDatabase.cleanUp()
    }

    private fun config(key: String, trigger: TriggerDefinition) = TaskConfiguration(key, key, true, trigger)

    private fun rejected(configuration: TaskConfiguration): String = assertThrows(IllegalArgumentException::class.java) {
        runBlocking { service.updateConfiguration(configuration) }
    }.message.orEmpty()

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `an unknown key is rejected`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)

        val message = rejected(config("no-such-task", TriggerDefinition.Manual))

        assertTrue("no-such-task" in message, message)
        assertTrue(service.getConfigurations().isEmpty())
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `the key of a registered managed task is accepted`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        scheduleService.registerManagedTask("plugin-task", "Plugin Task") {}

        service.updateConfiguration(config("plugin-task", TriggerDefinition.Interval(60)))

        assertEquals(listOf("plugin-task"), service.getConfigurations().map { it.key })
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `an invalid cron expression is rejected`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)

        val message = rejected(config(TaskKeys.SESSION_CLEANUP, TriggerDefinition.Cron("61 25 * *")))

        assertTrue("61 25 * *" in message, message)
        assertTrue(service.getConfigurations().isEmpty())
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `an interval that is not positive is rejected`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)

        rejected(config(TaskKeys.SESSION_CLEANUP, TriggerDefinition.Interval(0)))
        rejected(config(TaskKeys.SESSION_CLEANUP, TriggerDefinition.Interval(-5)))

        assertTrue(service.getConfigurations().isEmpty())
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `an unknown dependency is rejected`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)

        val message = rejected(config(TaskKeys.SESSION_CLEANUP, TriggerDefinition.AfterTask("no-such-task")))

        assertTrue("no-such-task" in message, message)
        assertTrue(service.getConfigurations().isEmpty())
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a dependency cycle is rejected`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        service.updateConfiguration(config(TaskKeys.SESSION_CLEANUP, TriggerDefinition.AfterTask(TaskKeys.QUEUE_CLEANUP)))

        rejected(config(TaskKeys.QUEUE_CLEANUP, TriggerDefinition.AfterTask(TaskKeys.SESSION_CLEANUP)))
        rejected(config(TaskKeys.QUEUE_CLEANUP, TriggerDefinition.AfterTask(TaskKeys.QUEUE_CLEANUP)))

        assertEquals(listOf(TaskKeys.SESSION_CLEANUP), service.getConfigurations().map { it.key })
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a cycle through a default after-task trigger is rejected`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)

        val message = rejected(
            config(TaskKeys.DELETE_EMPTY_ALBUMS, TriggerDefinition.AfterTask(TaskKeys.DELETE_UNREFERENCED_IMAGES))
        )

        assertTrue(TaskKeys.DELETE_UNREFERENCED_ARTISTS in message, message)
        assertTrue(service.getConfigurations().isEmpty())
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `valid triggers are stored`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)

        service.updateConfiguration(config(TaskKeys.SESSION_CLEANUP, TriggerDefinition.Cron("*/5 * * * *")))
        service.updateConfiguration(config(TaskKeys.QUEUE_CLEANUP, TriggerDefinition.AfterTask(TaskKeys.SESSION_CLEANUP)))
        service.updateConfiguration(config(TaskKeys.CLIENT_SETTINGS_CLEANUP, TriggerDefinition.Interval(1)))
        service.updateConfiguration(config(TaskKeys.QUIZ_EXPIRY, TriggerDefinition.Manual))

        assertEquals(4, service.getConfigurations().size)
    }
}
