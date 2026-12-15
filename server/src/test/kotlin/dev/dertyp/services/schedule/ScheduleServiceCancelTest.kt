package dev.dertyp.services.schedule

import dev.dertyp.DbDialect
import dev.dertyp.TestDatabase
import dev.dertyp.core.ApplicationScope
import dev.dertyp.core.db.dbQuery
import dev.dertyp.data.ScheduledTaskLog
import dev.dertyp.data.TaskStatus
import dev.dertyp.db.ScheduledTaskLogTable
import dev.dertyp.plugins.ScheduleTrigger
import dev.dertyp.plugins.TaskCompletionTrigger
import dev.dertyp.services.ScheduledTaskLogService
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.emptyFlow
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.parallel.Isolated
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.koin.test.KoinTest
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

@Isolated
class ScheduleServiceCancelTest : KoinTest {

    class HangingWorker : Worker("HangingWorker") {
        val started = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()

        override suspend fun execute(onProgress: suspend (Double, String) -> Unit): Map<String, Any?> {
            try {
                onProgress(10.0, "working")
                started.complete(Unit)
                awaitCancellation()
            } finally {
                stopped.complete(Unit)
            }
        }
    }

    private val logService = ScheduledTaskLogService()

    private fun setup(dialect: DbDialect) {
        TestDatabase.connect(dialect, "schedule_cancel_test", ScheduledTaskLogTable)
        val configService = mockk<ScheduledTaskConfigurationService>()
        every { configService.configurationsFlow } returns emptyFlow()
        startKoin {
            modules(module {
                single { configService }
                single { logService }
            })
        }
    }

    @AfterEach
    fun tearDown() = runBlocking {
        ApplicationScope.scope.coroutineContext.cancelChildren()
        ApplicationScope.scope.coroutineContext[Job]?.children?.toList()?.joinAll()
        stopKoin()
        TestDatabase.cleanUp()
    }

    private suspend fun runningRow(name: String): UUID = dbQuery {
        ScheduledTaskLogTable.select(ScheduledTaskLogTable.id)
            .where { ScheduledTaskLogTable.taskName eq name }
            .single()[ScheduledTaskLogTable.id].value
    }

    private suspend fun finishedLog(name: String): ScheduledTaskLog =
        requireNotNull(logService.awaitFinished(runningRow(name), 5.seconds))

    private fun ScheduleService.dependentOn(key: String, runs: AtomicInteger): ScheduledTask = schedule(
        ScheduledTask(
            trigger = TaskCompletionTrigger(dependencyKey = key),
            task = { runs.incrementAndGet() },
        )
    )

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `cancelling a scheduled run stops the worker, logs a failure and neither retries nor runs dependents`(
        dialect: DbDialect,
    ): Unit = runBlocking {
        setup(dialect)
        val service = ScheduleService()
        val worker = HangingWorker()
        val dependentRuns = AtomicInteger(0)
        val dependent = service.dependentOn("hanging", dependentRuns)
        service.schedule(
            ScheduledTask(
                key = "hanging",
                name = "Hanging",
                trigger = ScheduleTrigger(Instant.now()),
                task = service.workerTask("Hanging", worker),
            )
        )

        val loop = launch { service.startService() }
        withTimeout(5.seconds) { worker.started.await() }

        assertTrue(service.cancelTask("hanging"))

        val log = withTimeout(5.seconds) {
            worker.stopped.await()
            finishedLog("Hanging")
        }
        assertEquals(TaskStatus.FAILURE, log.status)
        assertEquals(ScheduleService.CANCELLED_BY_ADMIN, log.message)
        assertEquals(10.0, log.progress)

        service.stopService()
        withTimeout(5.seconds) { loop.join() }

        assertFalse(worker.active)
        assertEquals(0, dependentRuns.get())
        assertEquals(listOf(dependent.id), service.getScheduledTasks().map { it.id })
        assertEquals(Instant.MAX, service.getScheduledTasks().single().trigger.scheduledTime)
        assertFalse(service.cancelTask("hanging"))
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `cancelling a manually triggered managed task logs a failure and does not run dependents`(
        dialect: DbDialect,
    ): Unit = runBlocking {
        setup(dialect)
        val service = ScheduleService()
        val worker = HangingWorker()
        val dependentRuns = AtomicInteger(0)
        service.registerManagedWorker("hanging", "Hanging", worker)
        service.dependentOn("hanging", dependentRuns)

        assertTrue(service.triggerTask("hanging"))
        withTimeout(5.seconds) { worker.started.await() }

        assertTrue(service.cancelTask("hanging"))

        val log = withTimeout(5.seconds) {
            worker.stopped.await()
            finishedLog("Hanging")
        }
        assertEquals(TaskStatus.FAILURE, log.status)
        assertEquals(ScheduleService.CANCELLED_BY_ADMIN, log.message)
        assertEquals(0, dependentRuns.get())
        assertEquals(Instant.MAX, service.getScheduledTasks().single().trigger.scheduledTime)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `cancelling a task that is not running returns false`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val service = ScheduleService()
        service.registerManagedTask("idle", "Idle") {}

        assertFalse(service.cancelTask("idle"))
        assertFalse(service.cancelTask("unknown"))
    }
}
