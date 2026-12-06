package dev.dertyp.services.settings

import dev.dertyp.DbDialect
import dev.dertyp.TestDatabase
import dev.dertyp.db.ServerSettingTable
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.deleteAll
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.seconds

class ServerSettingsServiceTest {
    private lateinit var database: Database
    private val registry = ServerSettingsRegistry(QuizSettings.all)

    private fun setup(dialect: DbDialect) {
        database = TestDatabase.connect(dialect, "server_settings_test", ServerSettingTable)
    }

    @AfterEach
    fun tearDown() = TestDatabase.cleanUp()

    private fun storeRaw(settingKey: String, raw: String) = transaction(database) {
        ServerSettingTable.insert {
            it[key] = settingKey
            it[value] = raw
        }
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `unset settings fall back to their defaults`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val service = ServerSettingsService(registry)

        assertEquals(true, service.get(QuizSettings.ENABLED))
        assertEquals(10, service.get(QuizSettings.MAX_ACTIVE_PER_USER))
        assertEquals(3, service.get(QuizSettings.VARIANTS_PER_QUESTION))
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `values outside the range are clamped on write and on read`(dialect: DbDialect): Unit = runBlocking {
        setup(dialect)
        val service = ServerSettingsService(registry)

        assertEquals(50, service.set(QuizSettings.MAX_ACTIVE_PER_USER, 500))
        assertEquals(50, service.get(QuizSettings.MAX_ACTIVE_PER_USER))
        assertEquals(1, service.set(QuizSettings.MAX_ACTIVE_PER_USER, -3))
        assertEquals(1, service.get(QuizSettings.MAX_ACTIVE_PER_USER))
        val stored = transaction(database) {
            ServerSettingTable.selectAll().associate { it[ServerSettingTable.key] to it[ServerSettingTable.value] }
        }
        assertEquals(mapOf(QuizSettings.MAX_ACTIVE_PER_USER.key to "1"), stored)

        transaction(database) { ServerSettingTable.deleteAll() }
        storeRaw(QuizSettings.MAX_ACTIVE_PER_USER.key, "99")
        storeRaw(QuizSettings.ENABLED.key, "maybe")
        val fresh = ServerSettingsService(registry)
        assertEquals(50, fresh.get(QuizSettings.MAX_ACTIVE_PER_USER))
        assertEquals(true, fresh.get(QuizSettings.ENABLED))
    }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `written values persist and a new service reloads them from the database`(dialect: DbDialect): Unit =
        runBlocking {
            setup(dialect)
            val service = ServerSettingsService(registry)

            service.set(QuizSettings.ENABLED, false)
            service.set(QuizSettings.MAX_ACTIVE_PER_USER, 7)
            service.set(QuizSettings.MAX_ACTIVE_PER_USER, 12)
            assertFalse(service.get(QuizSettings.ENABLED))
            assertEquals(12, service.get(QuizSettings.MAX_ACTIVE_PER_USER))

            val reloaded = ServerSettingsService(registry)
            assertFalse(reloaded.get(QuizSettings.ENABLED))
            assertEquals(12, reloaded.get(QuizSettings.MAX_ACTIVE_PER_USER))
            assertEquals(2, transaction(database) { ServerSettingTable.selectAll().count() })
        }

    @ParameterizedTest
    @EnumSource(DbDialect::class)
    fun `changes emits the current value first and then every distinct write of that setting`(dialect: DbDialect): Unit =
        runBlocking {
            setup(dialect)
            val service = ServerSettingsService(registry)
            service.set(QuizSettings.MAX_ACTIVE_PER_USER, 5)

            val emissions = mutableListOf<Int>()
            val job = launch { service.changes(QuizSettings.MAX_ACTIVE_PER_USER).take(3).toList(emissions) }
            withTimeout(5.seconds) { while (emissions.isEmpty()) yield() }
            service.set(QuizSettings.MAX_ACTIVE_PER_USER, 5)
            service.set(QuizSettings.ENABLED, false)
            service.set(QuizSettings.MAX_ACTIVE_PER_USER, 8)
            service.set(QuizSettings.MAX_ACTIVE_PER_USER, 80)
            withTimeout(5.seconds) { job.join() }

            assertEquals(listOf(5, 8, 50), emissions)
        }

    @Test
    fun `unregistered settings cannot be written`(): Unit = runBlocking {
        val service = ServerSettingsService(ServerSettingsRegistry(emptyList()))

        assertThrows<IllegalArgumentException> { service.set(QuizSettings.ENABLED, false) }
    }

    @Test
    fun `the registry rejects duplicate keys and invalid ranges`() {
        assertThrows<IllegalArgumentException> {
            ServerSettingsRegistry(listOf(QuizSettings.ENABLED, ServerSetting.Bool("quiz.enabled", QuizSettings.GROUP, "t", default = false)))
        }
        assertThrows<IllegalArgumentException> {
            ServerSetting.IntRange("x", QuizSettings.GROUP, "t", default = 0, min = 1, max = 5)
        }
        assertEquals(listOf(QuizSettings.GROUP), registry.groups().keys.toList())
    }
}
