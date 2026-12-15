package dev.dertyp.services

import dev.dertyp.DbDialect
import dev.dertyp.TestDatabase
import dev.dertyp.data.HealthStatus
import dev.dertyp.data.TaskConfiguration
import dev.dertyp.data.TaskKeys
import dev.dertyp.data.TaskStatus
import dev.dertyp.data.TriggerDefinition
import dev.dertyp.db.ListenBackupConfigTable
import dev.dertyp.db.ScheduledTaskConfigurationTable
import dev.dertyp.db.ScheduledTaskLogTable
import dev.dertyp.services.schedule.ScheduleService
import dev.dertyp.services.schedule.ScheduledTaskConfigurationService
import dev.dertyp.services.schedule.WorkerTasks
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.deleteAll
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import java.time.Duration
import java.time.Instant
import java.util.UUID

class TaskHealthServiceTest {
    private lateinit var database: Database
    private val logService = ScheduledTaskLogService()
    private val configService = ScheduledTaskConfigurationService()
    private val now = Instant.now()

    private val dailyCron = TriggerDefinition.Cron("0 2 * * *")
    private val genericKey = TaskKeys.SESSION_CLEANUP

    private fun setup(dialect: DbDialect) {
        database = TestDatabase.connect(
            dialect,
            "task_health_test",
            ScheduledTaskLogTable,
            ScheduledTaskConfigurationTable,
            ListenBackupConfigTable,
        )
        startKoin {
            modules(module {
                single { configService }
                single { ScheduleService() }
            })
        }
    }

    @AfterEach
    fun tearDown() {
        stopKoin()
        TestDatabase.cleanUp()
    }

    private fun name(key: String) = WorkerTasks.byKey.getValue(key).name

    private fun ago(duration: Duration) = (now - duration).toEpochMilli()

    private suspend fun run(key: String, startedAgo: Duration, status: TaskStatus, message: String? = null) {
        val start = ago(startedAgo)
        logService.logTask(
            taskName = name(key),
            startTime = start,
            endTime = if (status == TaskStatus.RUNNING) 0 else start + 1000,
            status = status,
            message = message,
        )
    }

    private suspend fun allSucceededRecentlyExcept(vararg keys: String) {
        WorkerTasks.byKey.keys
            .filter { it !in keys }
            .forEach { run(it, Duration.ofMinutes(5), TaskStatus.SUCCESS) }
    }

    private suspend fun configure(key: String, enabled: Boolean = true, trigger: TriggerDefinition = dailyCron) {
        configService.updateConfiguration(TaskConfiguration(key, name(key), enabled, trigger))
    }

    private fun listenBackup(enabled: Boolean, lastError: String? = null) = transaction(database) {
        ListenBackupConfigTable.insert {
            it[id] = ListenBackupConfigTable.DEFAULT_KEY
            it[ListenBackupConfigTable.enabled] = enabled
            it[url] = "http://receiver.test"
            it[serverId] = UUID.randomUUID()
            it[ListenBackupConfigTable.lastError] = lastError
        }
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `everything recent and successful is OK`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        allSucceededRecentlyExcept()
        listenBackup(enabled = true)

        val report = TaskHealthService().getHealthReport()

        assertEquals(HealthStatus.OK, report.status)
        listOf(report.backups.database, report.backups.userPlaylists, report.backups.listens).forEach {
            assertEquals(HealthStatus.OK, it.status)
            assertNull(it.message)
            assertEquals(ago(Duration.ofMinutes(5)), it.lastRunAt)
            assertEquals(ago(Duration.ofMinutes(5)) + 1000, it.lastSuccessAt)
        }
        val expectedTasks = WorkerTasks.defaults
            .filter { it.enabled && it.key !in TaskHealthService.BACKUP_KEYS }
            .map { it.key }
            .sorted()
        assertEquals(expectedTasks, report.tasks.map { it.key })
        assertTrue(report.tasks.all { it.status == HealthStatus.OK })
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a failed last run is an error with the run message`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        allSucceededRecentlyExcept()
        listenBackup(enabled = true)
        run(TaskKeys.DATABASE_BACKUP, Duration.ofMinutes(1), TaskStatus.FAILURE, "No space left on device")
        run(genericKey, Duration.ofMinutes(1), TaskStatus.FAILURE)

        val report = TaskHealthService().getHealthReport()

        assertEquals(HealthStatus.ERROR, report.status)
        assertEquals(HealthStatus.ERROR, report.backups.database.status)
        assertEquals("No space left on device", report.backups.database.message)
        assertEquals(ago(Duration.ofMinutes(1)), report.backups.database.lastRunAt)
        assertEquals(ago(Duration.ofMinutes(5)) + 1000, report.backups.database.lastSuccessAt)
        val generic = report.tasks.single { it.key == genericKey }
        assertEquals(HealthStatus.ERROR, generic.status)
        assertEquals("The last run failed", generic.message)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a success after a failure clears the error`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        listenBackup(enabled = true)
        allSucceededRecentlyExcept()
        run(genericKey, Duration.ofMinutes(10), TaskStatus.FAILURE)

        val report = TaskHealthService().getHealthReport()

        assertEquals(HealthStatus.OK, report.tasks.single { it.key == genericKey }.status)
        assertEquals(HealthStatus.OK, report.status)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a last success older than two intervals is overdue`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        listenBackup(enabled = true)
        configure(TaskKeys.DATABASE_BACKUP)
        configure(TaskKeys.USER_PLAYLIST_BACKUP)
        configure(genericKey, trigger = TriggerDefinition.Interval(Duration.ofHours(1).seconds))
        allSucceededRecentlyExcept(TaskKeys.DATABASE_BACKUP, TaskKeys.USER_PLAYLIST_BACKUP, genericKey)
        run(TaskKeys.DATABASE_BACKUP, Duration.ofDays(3), TaskStatus.SUCCESS)
        run(TaskKeys.USER_PLAYLIST_BACKUP, Duration.ofHours(30), TaskStatus.SUCCESS)
        run(genericKey, Duration.ofHours(3), TaskStatus.SUCCESS)

        val report = TaskHealthService().getHealthReport()

        assertEquals(HealthStatus.WARNING, report.status)
        assertEquals(HealthStatus.WARNING, report.backups.database.status)
        assertEquals(ago(Duration.ofDays(3)) + 1000, report.backups.database.lastSuccessAt)
        assertTrue(report.backups.database.message!!.startsWith("No successful run since"))
        assertEquals(HealthStatus.OK, report.backups.userPlaylists.status)
        assertEquals(HealthStatus.WARNING, report.tasks.single { it.key == genericKey }.status)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a run that keeps running past the timeout is stuck`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        listenBackup(enabled = true)
        configure(genericKey)
        configure(TaskKeys.USER_PLAYLIST_BACKUP)
        allSucceededRecentlyExcept(genericKey, TaskKeys.USER_PLAYLIST_BACKUP)
        run(genericKey, Duration.ofDays(4), TaskStatus.SUCCESS)
        run(genericKey, Duration.ofDays(3), TaskStatus.RUNNING)
        run(TaskKeys.USER_PLAYLIST_BACKUP, Duration.ofHours(26), TaskStatus.SUCCESS)
        run(TaskKeys.USER_PLAYLIST_BACKUP, Duration.ofHours(2), TaskStatus.RUNNING)

        val report = TaskHealthService().getHealthReport()

        val generic = report.tasks.single { it.key == genericKey }
        assertEquals(HealthStatus.WARNING, generic.status)
        assertEquals(ago(Duration.ofDays(3)), generic.lastRunAt)
        assertTrue(generic.message!!.startsWith("Running since"))
        assertEquals(HealthStatus.OK, report.backups.userPlaylists.status)
        assertEquals(ago(Duration.ofHours(2)), report.backups.userPlaylists.lastRunAt)
        assertEquals(HealthStatus.WARNING, report.status)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a disabled backup is a warning and a disabled task is not listed`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        listenBackup(enabled = true)
        allSucceededRecentlyExcept()
        configure(TaskKeys.USER_PLAYLIST_BACKUP, enabled = false)
        configure(genericKey, enabled = false)

        val report = TaskHealthService().getHealthReport()

        assertEquals(HealthStatus.WARNING, report.backups.userPlaylists.status)
        assertEquals("The backup is disabled", report.backups.userPlaylists.message)
        assertFalse(report.tasks.any { it.key == genericKey })
        assertEquals(HealthStatus.WARNING, report.status)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a backup without any recorded success is a warning`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        listenBackup(enabled = true)
        allSucceededRecentlyExcept(TaskKeys.DATABASE_BACKUP)

        val report = TaskHealthService().getHealthReport()

        assertEquals(HealthStatus.WARNING, report.backups.database.status)
        assertNull(report.backups.database.lastRunAt)
        assertNull(report.backups.database.lastSuccessAt)
        assertEquals("No successful backup is recorded", report.backups.database.message)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `the listen backup reports its last error and its disabled state`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        allSucceededRecentlyExcept()
        listenBackup(enabled = true, lastError = "Receiver answered 503")

        val failing = TaskHealthService().getHealthReport()

        assertEquals(HealthStatus.ERROR, failing.backups.listens.status)
        assertEquals("Receiver answered 503", failing.backups.listens.message)
        assertEquals(HealthStatus.ERROR, failing.status)

        transaction(database) { ListenBackupConfigTable.deleteAll() }
        listenBackup(enabled = false)

        val disabled = TaskHealthService().getHealthReport()

        assertEquals(HealthStatus.WARNING, disabled.backups.listens.status)
        assertEquals("The listen backup is disabled", disabled.backups.listens.message)
    }
}
