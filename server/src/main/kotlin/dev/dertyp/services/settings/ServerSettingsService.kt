package dev.dertyp.services.settings

import dev.dertyp.core.db.dbQuery
import dev.dertyp.db.ServerSettingTable
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.upsert
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

class ServerSettingsService(private val registry: ServerSettingsRegistry) {
    private val values = ConcurrentHashMap<String, String>()
    private val loadLock = Mutex()
    @Volatile
    private var loaded = false
    private val updates = MutableSharedFlow<Pair<String, String>>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    private suspend fun ensureLoaded() {
        if (loaded) return
        loadLock.withLock {
            if (loaded) return
            val rows = dbQuery {
                ServerSettingTable.selectAll().associate { it[ServerSettingTable.key] to it[ServerSettingTable.value] }
            }
            values.putAll(rows)
            loaded = true
        }
    }

    suspend fun <T : Any> get(setting: ServerSetting<T>): T {
        ensureLoaded()
        return values[setting.key]?.let(setting::decode)?.let(setting::normalize) ?: setting.default
    }

    suspend fun <T : Any> set(setting: ServerSetting<T>, value: T): T {
        require(registry.contains(setting)) { "Server setting '${setting.key}' is not registered" }
        ensureLoaded()
        val normalized = setting.normalize(value)
        val encoded = setting.encode(normalized)
        dbQuery {
            ServerSettingTable.upsert(ServerSettingTable.key) {
                it[key] = setting.key
                it[ServerSettingTable.value] = encoded
                it[updatedAt] = Instant.now().toEpochMilli()
            }
        }
        values[setting.key] = encoded
        updates.emit(setting.key to encoded)
        return normalized
    }

    fun <T : Any> changes(setting: ServerSetting<T>): Flow<T> =
        updates.onSubscription { emit(setting.key to setting.encode(get(setting))) }
            .filter { it.first == setting.key }
            .map { setting.normalize(setting.decode(it.second) ?: setting.default) }
            .distinctUntilChanged()
}
