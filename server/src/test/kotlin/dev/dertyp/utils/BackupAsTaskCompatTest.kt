package dev.dertyp.utils

import dev.dertyp.DbDialect
import dev.dertyp.TestDatabase
import dev.dertyp.core.ApplicationScope
import dev.dertyp.core.ClientFeature
import dev.dertyp.core.ClientInfo
import dev.dertyp.core.UnauthorizedException
import dev.dertyp.data.ApiVersion
import dev.dertyp.data.ScheduledTaskLog
import dev.dertyp.data.TaskKeys
import dev.dertyp.data.TaskStatus
import dev.dertyp.data.User
import dev.dertyp.db.ScheduledTaskLogTable
import dev.dertyp.services.BackupResult
import dev.dertyp.services.BackupService
import dev.dertyp.services.IBackupService
import dev.dertyp.services.RpcBackupService
import dev.dertyp.services.ScheduledTaskLogService
import dev.dertyp.routing.rest.registerIBackupServiceRest
import dev.dertyp.rpc.rest.client.RestBackupService
import dev.dertyp.rpc.rest.client.RestClientConfig
import dev.dertyp.serializers.AppJson
import dev.dertyp.services.schedule.DatabaseBackupWorker
import dev.dertyp.services.schedule.ScheduleService
import dev.dertyp.services.schedule.Worker
import dev.dertyp.services.schedule.WorkerTasks
import io.github.smiley4.ktoropenapi.OpenApi
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.koin.test.KoinTest
import java.lang.reflect.UndeclaredThrowableException
import java.time.Instant
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

class BackupAsTaskCompatTest : KoinTest {
    private val logService = ScheduledTaskLogService()
    private val scheduleService = ScheduleService()
    private val admin = User(id = UUID.randomUUID(), username = "admin", isAdmin = true)
    private val taskName = WorkerTasks.byKey.getValue(TaskKeys.DATABASE_BACKUP).name

    private val oldClient = ClientInfo(ClientFeature.BACKUP_AS_TASK.minApiVersion - 1)
    private val currentClient = ClientInfo(ApiVersion.CURRENT)

    private val started = CompletableDeferred<Unit>()
    private val release = CompletableDeferred<Map<String, Any?>>()
    private val finished = CompletableDeferred<Unit>()
    private val returnedTriggers = MutableStateFlow(0)
    private var failure: Exception? = null

    private lateinit var database: Database

    private inner class GatedBackupWorker : Worker("GatedBackupWorker") {
        override suspend fun execute(onProgress: suspend (Double, String) -> Unit): Map<String, Any?> {
            started.complete(Unit)
            val details = release.await()
            failure?.let { throw it }
            return details.also { finished.complete(Unit) }
        }
    }

    private fun setup(dialect: DbDialect) {
        database = TestDatabase.connect(dialect, "backup_compat_test", ScheduledTaskLogTable)
        startKoin { modules(module { single { logService } }) }
        val backup = scheduleService.workerTask(taskName, GatedBackupWorker())
        scheduleService.registerManagedTask(TaskKeys.DATABASE_BACKUP, taskName) {
            try {
                backup()
            } finally {
                returnedTriggers.update { it + 1 }
            }
        }
    }

    @AfterEach
    fun tearDown(): Unit = runBlocking {
        ApplicationScope.scope.coroutineContext.cancelChildren()
        yield()
        stopKoin()
        TestDatabase.cleanUp()
    }

    private fun service(client: ClientInfo, user: User = admin): IBackupService =
        RpcBackupService(user, mockk<BackupService>(), scheduleService)
            .withAuthorization<IBackupService>(user)
            .withClientCompat(IBackupService::class.java, ResponseShaper(client, user = user))

    private fun runs(): List<ScheduledTaskLog> = transaction(database) {
        ScheduledTaskLogTable.selectAll()
            .orderBy(ScheduledTaskLogTable.startTime, SortOrder.ASC)
            .map {
                ScheduledTaskLog(
                    id = it[ScheduledTaskLogTable.id].value,
                    taskName = it[ScheduledTaskLogTable.taskName],
                    startTime = it[ScheduledTaskLogTable.startTime],
                    endTime = it[ScheduledTaskLogTable.endTime],
                    status = it[ScheduledTaskLogTable.status],
                    message = it[ScheduledTaskLogTable.message],
                    details = null,
                    logTime = it[ScheduledTaskLogTable.logTime],
                )
            }
    }

    private val backupDetails = mapOf(
        DatabaseBackupWorker.FILE_NAME to "backup-2026-12-05_02-00-00.zip",
        DatabaseBackupWorker.SIZE to 123456789L,
        DatabaseBackupWorker.IMAGE_COUNT to 42,
    )

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a current client gets null right away while the backup task runs`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)

        val result = withTimeout(5.seconds) { service(currentClient).createBackup() }

        assertNull(result)
        withTimeout(5.seconds) { started.await() }
        assertFalse(finished.isCompleted)
        assertEquals(listOf(TaskStatus.RUNNING), runs().map { it.status })

        release.complete(backupDetails)
        withTimeout(5.seconds) { finished.await() }
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `an old client waits for the new run and gets its result`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        logService.logTask(
            taskName = taskName,
            startTime = Instant.now().minusSeconds(3600).toEpochMilli(),
            endTime = Instant.now().minusSeconds(3500).toEpochMilli(),
            status = TaskStatus.SUCCESS,
            details = mapOf(
                DatabaseBackupWorker.FILE_NAME to "previous.zip",
                DatabaseBackupWorker.SIZE to "1",
                DatabaseBackupWorker.IMAGE_COUNT to "1",
            ),
        )

        val call = async(Dispatchers.Default) { service(oldClient).createBackup() }
        withTimeout(5.seconds) { started.await() }
        assertFalse(call.isCompleted)

        release.complete(backupDetails)
        val result = withTimeout(10.seconds) { call.await() }

        assertEquals(BackupResult("backup-2026-12-05_02-00-00.zip", 123456789L, 42), result)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `an old client joins a backup that is already running`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        assertTrue(scheduleService.triggerTask(TaskKeys.DATABASE_BACKUP))
        withTimeout(5.seconds) { started.await() }

        val call = async(Dispatchers.Default) { service(oldClient).createBackup() }
        withTimeout(5.seconds) { returnedTriggers.first { it == 1 } }
        release.complete(backupDetails)
        val result = withTimeout(10.seconds) { call.await() }

        assertEquals("backup-2026-12-05_02-00-00.zip", result?.fileName)
        assertEquals(1, runs().size)
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `an old client gets the failure of the run`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        failure = IllegalStateException("No space left on device")

        val call = async(SupervisorJob() + Dispatchers.Default) { service(oldClient).createBackup() }
        withTimeout(5.seconds) { started.await() }
        release.complete(emptyMap())

        val error = assertThrows<IllegalStateException> { withTimeout(10.seconds) { call.await() } }
        assertEquals("No space left on device", error.message)
        assertEquals(listOf(TaskStatus.FAILURE), runs().map { it.status })
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `cancelling an old client call leaves the backup running`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)

        val call = async(Dispatchers.Default) { service(oldClient).createBackup() }
        withTimeout(5.seconds) { started.await() }
        call.cancelAndJoin()

        release.complete(backupDetails)
        withTimeout(5.seconds) { finished.await() }
        val runId = runs().single().id
        val run = logService.awaitFinished(runId, 10.seconds)

        assertTrue(call.isCancelled)
        assertEquals(TaskStatus.SUCCESS, run?.status)
        assertEquals("backup-2026-12-05_02-00-00.zip", run?.details?.get(DatabaseBackupWorker.FILE_NAME))
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `a non admin old client is refused without starting a backup`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val user = admin.copy(isAdmin = false)

        val error = assertThrows<UndeclaredThrowableException> { service(oldClient, user).createBackup() }

        assertTrue(error.undeclaredThrowable is UnauthorizedException)

        assertFalse(started.isCompleted)
        assertTrue(runs().isEmpty())
    }

    private fun ApplicationTestBuilder.backupRoutes() {
        environment { config = MapApplicationConfig() }
        application {
            install(OpenApi)
            routing {
                registerIBackupServiceRest {
                    RpcBackupService(admin, mockk<BackupService>(), scheduleService).withAuthorization<IBackupService>(admin)
                }
            }
        }
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `REST answers 204 to a current client and the generated client reads it as null`(dialect: DbDialect): Unit =
        runBlocking {
            setup(dialect)
            testApplication {
                backupRoutes()

                val response = client.post("/backup/backup") {
                    header(ApiVersion.HEADER, ApiVersion.CURRENT.toString())
                }
                assertEquals(HttpStatusCode.NoContent, response.status)
                assertEquals("", response.bodyAsText())
                withTimeout(5.seconds) { started.await() }

                val restClient = RestBackupService(
                    RestClientConfig(httpClient = client, baseUrl = { "http://localhost" }, token = { "token" })
                )
                assertNull(restClient.createBackup())

                release.complete(backupDetails)
                withTimeout(5.seconds) { finished.await() }
            }
        }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `REST gives an old client the result of the finished run`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        testApplication {
            backupRoutes()

            val call = async {
                client.post("/backup/backup") {
                    header(ApiVersion.HEADER, oldClient.apiVersion.toString())
                }
            }
            withTimeout(5.seconds) { started.await() }
            assertFalse(call.isCompleted)
            release.complete(backupDetails)
            val response = withTimeout(10.seconds) { call.await() }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(
                BackupResult("backup-2026-12-05_02-00-00.zip", 123456789L, 42),
                AppJson.decodeFromString<BackupResult>(response.bodyAsText()),
            )
        }
    }
}
