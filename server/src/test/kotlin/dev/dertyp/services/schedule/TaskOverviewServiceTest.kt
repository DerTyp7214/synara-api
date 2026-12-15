package dev.dertyp.services.schedule

import dev.dertyp.DbDialect
import dev.dertyp.TestDatabase
import dev.dertyp.core.ApplicationScope
import dev.dertyp.data.*
import dev.dertyp.db.ListenBackupConfigTable
import dev.dertyp.db.ScheduledTaskConfigurationTable
import dev.dertyp.db.ScheduledTaskLogTable
import dev.dertyp.plugins.CronTrigger
import dev.dertyp.plugins.ScheduleTrigger
import dev.dertyp.plugins.TaskCompletionTrigger
import dev.dertyp.services.ScheduledTaskLogService
import dev.dertyp.services.TaskHealthService
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.parallel.Isolated
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.koin.test.KoinTest
import org.koin.test.inject
import java.time.Duration
import java.time.Instant

@Isolated
class TaskOverviewServiceTest : KoinTest {
    private lateinit var database: Database
    private val scheduleService by inject<ScheduleService>()
    private val configService by inject<ScheduledTaskConfigurationService>()
    private val logService by inject<ScheduledTaskLogService>()
    private val overviewService by inject<TaskOverviewService>()

    private fun setup(dialect: DbDialect) {
        database = TestDatabase.connect(
            dialect,
            "task_overview_test",
            ScheduledTaskLogTable,
            ScheduledTaskConfigurationTable,
            ListenBackupConfigTable,
        )
        startKoin {
            modules(module {
                single { ScheduleService() }
                single { ScheduledTaskConfigurationService() }
                single { ScheduledTaskLogService() }
                single { TaskHealthService() }
                single { TaskOverviewService() }
            })
        }
    }

    @AfterEach
    fun tearDown() = runBlocking {
        ApplicationScope.scope.coroutineContext[Job]?.cancelChildren()
        ApplicationScope.scope.coroutineContext[Job]?.children?.toList()?.joinAll()
        stopKoin()
        TestDatabase.cleanUp()
    }

    private fun name(key: String) = WorkerTasks.byKey.getValue(key).name

    private fun queueCron(key: String, expression: String): CronTrigger {
        val trigger = CronPresets.create(expression)
        scheduleService.schedule(ScheduledTask(key = key, name = name(key), trigger = trigger, task = {}))
        return trigger
    }

    private suspend fun finishedRun(key: String, start: Instant, duration: Duration, status: TaskStatus = TaskStatus.SUCCESS) {
        logService.logTask(
            taskName = name(key),
            startTime = start.toEpochMilli(),
            endTime = (start + duration).toEpochMilli(),
            status = status,
            message = if (status == TaskStatus.FAILURE) "boom" else null,
        )
    }

    private fun storeRaw(key: String, enabled: Boolean, trigger: TriggerDefinition) {
        val taskName = name(key)
        transaction(database) {
            ScheduledTaskConfigurationTable.insert {
                it[id] = key
                it[name] = taskName
                it[ScheduledTaskConfigurationTable.enabled] = enabled
                it[ScheduledTaskConfigurationTable.trigger] = ApplicationScope.json.encodeToString(trigger)
            }
        }
    }

    private fun List<TaskOverview>.byKey(key: String) = single { it.key == key }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `managed, one-off and event tasks get their kind and next run`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        configService.updateConfiguration(
            TaskConfiguration(TaskKeys.STORAGE_SIZE_REFRESH, name(TaskKeys.STORAGE_SIZE_REFRESH), true, TriggerDefinition.Interval(3600))
        )
        val cron = queueCron(TaskKeys.QUIZ_EXPIRY, "15 * * * *")
        val intervalTrigger = ScheduleTrigger(Instant.now() + Duration.ofHours(1), repeat = Duration.ofHours(1))
        scheduleService.schedule(
            ScheduledTask(key = TaskKeys.STORAGE_SIZE_REFRESH, trigger = intervalTrigger, task = {})
        )
        scheduleService.schedule(
            ScheduledTask(key = TaskKeys.SEARCH_INDEX_REBUILD_WORKER, trigger = ScheduleTrigger(Instant.MAX), task = {})
        )
        scheduleService.schedule(
            ScheduledTask(
                key = TaskKeys.DELETE_UNREFERENCED_ARTISTS,
                trigger = TaskCompletionTrigger(dependencyKey = TaskKeys.DELETE_EMPTY_ALBUMS),
                task = {},
            )
        )
        val oneOffTrigger = ScheduleTrigger(Instant.now() + Duration.ofMinutes(5))
        val postIndex = scheduleService.schedule(
            ScheduledTask(
                name = "MusicBrainz Worker-AfterIndex",
                trigger = oneOffTrigger,
                task = {},
                dependsOn = ScheduleService.LIBRARY_INDEXED_HOOK,
            )
        )
        val event = scheduleService.register("library-changed") {}
        val unnamed = scheduleService.scheduleTask(ScheduleTrigger(Instant.now() + Duration.ofMinutes(10))) {}

        val overview = overviewService.getTaskOverview()

        assertEquals(WorkerTasks.defaults.size + 3, overview.size)

        val quiz = overview.byKey(TaskKeys.QUIZ_EXPIRY)
        assertEquals(TaskKind.CRON, quiz.kind)
        assertEquals(TriggerDefinition.Cron("15 * * * *"), quiz.trigger)
        assertEquals(cron.scheduledTime.toEpochMilli(), quiz.nextRunAt)
        assertNull(quiz.id)
        assertTrue(quiz.enabled)

        val storage = overview.byKey(TaskKeys.STORAGE_SIZE_REFRESH)
        assertEquals(TaskKind.INTERVAL, storage.kind)
        assertEquals(TriggerDefinition.Interval(3600), storage.trigger)
        assertEquals(intervalTrigger.scheduledTime.toEpochMilli(), storage.nextRunAt)

        val search = overview.byKey(TaskKeys.SEARCH_INDEX_REBUILD_WORKER)
        assertEquals(TaskKind.MANUAL, search.kind)
        assertNull(search.nextRunAt)
        assertNull(search.estimatedNextRunAt)

        val artists = overview.byKey(TaskKeys.DELETE_UNREFERENCED_ARTISTS)
        assertEquals(TaskKind.AFTER_TASK, artists.kind)
        assertEquals(TaskKeys.DELETE_EMPTY_ALBUMS, artists.dependsOn)
        assertNull(artists.nextRunAt)

        val oneOff = overview.single { it.id == postIndex.id }
        assertNull(oneOff.key)
        assertEquals(TaskKind.ONE_OFF, oneOff.kind)
        assertEquals("MusicBrainz Worker-AfterIndex", oneOff.name)
        assertEquals(ScheduleService.LIBRARY_INDEXED_HOOK, oneOff.dependsOn)
        assertEquals(oneOffTrigger.scheduledTime.toEpochMilli(), oneOff.nextRunAt)
        assertNull(oneOff.trigger)

        val eventTask = overview.single { it.id == event.id }
        assertEquals(TaskKind.EVENT, eventTask.kind)
        assertEquals("library-changed", eventTask.name)
        assertNull(eventTask.nextRunAt)

        val unnamedTask = overview.single { it.id == unnamed.id }
        assertEquals(TaskKind.ONE_OFF, unnamedTask.kind)
        assertNull(unnamedTask.dependsOn)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `after-task chains are estimated from the parent's next run and last successful duration`(dialect: DbDialect): Unit =
        runBlocking {
            setup(dialect)
            val now = Instant.now()
            val albums = queueCron(TaskKeys.DELETE_EMPTY_ALBUMS, "0 0 * * *")
            finishedRun(TaskKeys.DELETE_EMPTY_ALBUMS, now - Duration.ofDays(2), Duration.ofSeconds(50))
            finishedRun(TaskKeys.DELETE_EMPTY_ALBUMS, now - Duration.ofDays(1), Duration.ofSeconds(60))
            finishedRun(TaskKeys.DELETE_EMPTY_ALBUMS, now - Duration.ofHours(1), Duration.ofSeconds(5), TaskStatus.FAILURE)
            finishedRun(TaskKeys.DELETE_UNREFERENCED_ARTISTS, now - Duration.ofDays(1), Duration.ofSeconds(30))

            val overview = overviewService.getTaskOverview()

            val albumsStart = albums.scheduledTime.toEpochMilli()
            assertEquals(albumsStart, overview.byKey(TaskKeys.DELETE_EMPTY_ALBUMS).nextRunAt)
            assertNull(overview.byKey(TaskKeys.DELETE_EMPTY_ALBUMS).estimatedNextRunAt)
            assertEquals(albumsStart + 60_000, overview.byKey(TaskKeys.DELETE_UNREFERENCED_ARTISTS).estimatedNextRunAt)
            assertEquals(
                albumsStart + 90_000,
                overview.byKey(TaskKeys.DELETE_UNREFERENCED_IMAGES).estimatedNextRunAt,
            )
            assertEquals(
                albumsStart + 90_000,
                overview.byKey(TaskKeys.DELETE_UNREFERENCED_ANIMATED_IMAGES).estimatedNextRunAt,
            )
            assertEquals(
                albumsStart + 90_000,
                overview.byKey(TaskKeys.IMAGE_ANALYSIS).estimatedNextRunAt,
            )
        }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a running parent estimates its dependents from the start of the current run`(dialect: DbDialect): Unit =
        runBlocking {
            setup(dialect)
            val now = Instant.now()
            finishedRun(TaskKeys.DELETE_EMPTY_ALBUMS, now - Duration.ofDays(1), Duration.ofMinutes(10))
            val runningStart = now - Duration.ofMinutes(2)
            logService.startLog(name(TaskKeys.DELETE_EMPTY_ALBUMS), runningStart.toEpochMilli())

            val overview = overviewService.getTaskOverview()

            assertEquals(
                (runningStart + Duration.ofMinutes(10)).toEpochMilli(),
                overview.byKey(TaskKeys.DELETE_UNREFERENCED_ARTISTS).estimatedNextRunAt,
            )
        }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a dependency cycle yields no estimate`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        storeRaw(TaskKeys.SESSION_CLEANUP, true, TriggerDefinition.AfterTask(TaskKeys.QUEUE_CLEANUP))
        storeRaw(TaskKeys.QUEUE_CLEANUP, true, TriggerDefinition.AfterTask(TaskKeys.SESSION_CLEANUP))
        storeRaw(TaskKeys.CLIENT_SETTINGS_CLEANUP, true, TriggerDefinition.AfterTask(TaskKeys.SESSION_CLEANUP))

        val overview = overviewService.getTaskOverview()

        assertEquals(TaskKind.AFTER_TASK, overview.byKey(TaskKeys.SESSION_CLEANUP).kind)
        assertNull(overview.byKey(TaskKeys.SESSION_CLEANUP).estimatedNextRunAt)
        assertNull(overview.byKey(TaskKeys.QUEUE_CLEANUP).estimatedNextRunAt)
        assertNull(overview.byKey(TaskKeys.CLIENT_SETTINGS_CLEANUP).estimatedNextRunAt)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `logs are joined as the running row and the last ten finished runs`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val now = Instant.now()
        repeat(12) { index ->
            finishedRun(
                TaskKeys.SESSION_CLEANUP,
                now - Duration.ofHours(12L - index),
                Duration.ofSeconds(10),
                if (index == 11) TaskStatus.FAILURE else TaskStatus.SUCCESS,
            )
        }
        val runningStart = now.toEpochMilli()
        val runningId = logService.startLog(name(TaskKeys.SESSION_CLEANUP), runningStart).value
        logService.updateProgress(runningId, 42.0, listOf("halfway"))
        finishedRun(TaskKeys.QUEUE_CLEANUP, now - Duration.ofHours(1), Duration.ofSeconds(1))

        val overview = overviewService.getTaskOverview()

        val session = overview.byKey(TaskKeys.SESSION_CLEANUP)
        val running = requireNotNull(session.running)
        assertEquals(runningId, running.id)
        assertEquals(TaskStatus.RUNNING, running.status)
        assertEquals(42.0, running.progress)
        assertEquals(listOf("halfway"), running.logs)
        assertEquals(10, session.recentRuns.size)
        assertEquals(
            (0 until 10).map { (now - Duration.ofHours(1L + it)).toEpochMilli() },
            session.recentRuns.map { it.startTime },
        )
        assertEquals(TaskStatus.FAILURE, session.recentRuns.first().status)
        assertEquals("boom", session.recentRuns.first().message)
        assertTrue(session.recentRuns.drop(1).all { it.status == TaskStatus.SUCCESS })
        assertEquals(HealthStatus.ERROR, session.health?.status)

        val queue = overview.byKey(TaskKeys.QUEUE_CLEANUP)
        assertNull(queue.running)
        assertEquals(1, queue.recentRuns.size)
        assertEquals(HealthStatus.OK, queue.health?.status)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `disabled tasks are listed without a next run, estimate or health`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        queueCron(TaskKeys.DELETE_EMPTY_ALBUMS, "0 0 * * *")
        configService.updateConfiguration(
            TaskConfiguration(
                TaskKeys.DELETE_UNREFERENCED_ARTISTS,
                name(TaskKeys.DELETE_UNREFERENCED_ARTISTS),
                false,
                TriggerDefinition.AfterTask(TaskKeys.DELETE_EMPTY_ALBUMS),
            )
        )
        configService.updateConfiguration(
            TaskConfiguration(TaskKeys.SESSION_CLEANUP, name(TaskKeys.SESSION_CLEANUP), false, TriggerDefinition.Cron("0 0 * * *"))
        )

        val overview = overviewService.getTaskOverview()

        val artists = overview.byKey(TaskKeys.DELETE_UNREFERENCED_ARTISTS)
        assertFalse(artists.enabled)
        assertNull(artists.estimatedNextRunAt)
        assertNull(artists.health)
        assertNull(overview.byKey(TaskKeys.DELETE_UNREFERENCED_IMAGES).estimatedNextRunAt)

        val session = overview.byKey(TaskKeys.SESSION_CLEANUP)
        assertFalse(session.enabled)
        assertEquals(TaskKind.CRON, session.kind)
        assertNull(session.nextRunAt)
        assertNull(session.health)

        assertNotNull(overview.byKey(TaskKeys.DELETE_EMPTY_ALBUMS).health)
    }
}
