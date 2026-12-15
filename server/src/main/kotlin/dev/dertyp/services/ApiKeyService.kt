package dev.dertyp.services

import dev.dertyp.core.sha256
import dev.dertyp.data.ApiKeyInfo
import dev.dertyp.data.ApiKeyScopeInfo
import dev.dertyp.data.ApiServicePermissions
import dev.dertyp.data.User
import dev.dertyp.db.ApiKeyTable
import dev.dertyp.plugins.ApiKeyScope
import dev.dertyp.services.credentials.CredentialCipher
import dev.dertyp.core.db.dbQuery
import kotlinx.coroutines.launch
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import org.koin.core.component.inject
import java.security.SecureRandom
import java.util.UUID
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

@OptIn(ExperimentalEncodingApi::class)
class ApiKeyService : Service() {
    private val userService by inject<UserService>()
    private val scopeRegistry by inject<ApiKeyScopeRegistry>()
    private val cipher by inject<CredentialCipher>()
    private val catalogue by inject<ApiPermissionCatalogue>()

    data class ResolvedKey(val id: UUID, val user: User, val scopes: Set<String>)

    private fun generateRawKey(): String {
        val random = SecureRandom.getInstanceStrong()
        val bytes = ByteArray(32)
        random.nextBytes(bytes)
        return KEY_PREFIX + Base64.UrlSafe.encode(bytes).trimEnd('=')
    }

    private fun hash(rawKey: String): String = rawKey.toByteArray().sha256()

    private fun splitScopes(csv: String): List<String> =
        csv.split(',').map { it.trim() }.filter { it.isNotEmpty() }

    private fun map(row: ResultRow) = ApiKeyInfo(
        id = row[ApiKeyTable.id].value,
        label = row[ApiKeyTable.label],
        createdAt = row[ApiKeyTable.createdAt],
        lastUsed = row[ApiKeyTable.lastUsed],
        expiresAt = row[ApiKeyTable.expiresAt],
        isRevoked = row[ApiKeyTable.isRevoked],
        scopes = splitScopes(row[ApiKeyTable.scopes]),
    )

    suspend fun createKey(userId: UUID, label: String, scopes: List<String>): String {
        val (apiScopes, registered) = scopes.partition { it.startsWith(ApiPermissionCatalogue.SCOPE_PREFIX) }
        val unknown = registered.filterNot { scopeRegistry.contains(it) } + apiScopes.filterNot { catalogue.contains(it) }
        require(unknown.isEmpty()) { "Unknown API key scopes: ${unknown.joinToString()}" }
        if (apiScopes.isNotEmpty()) {
            val owner = userService.findUserById(userId) ?: throw IllegalArgumentException("Unknown user")
            val denied = apiScopes.filterNot { catalogue.grantableBy(owner, it) }
            require(denied.isEmpty()) { "API key scopes exceed the rights of the user: ${denied.joinToString()}" }
        }
        val raw = generateRawKey()
        val keyHash = hash(raw)
        dbQuery {
            ApiKeyTable.insert {
                it[ApiKeyTable.keyHash] = keyHash
                it[ApiKeyTable.rawKey] = cipher.encrypt(keyHash, raw)
                it[ApiKeyTable.userId] = userId
                it[ApiKeyTable.label] = label
                it[ApiKeyTable.scopes] = scopes.distinct().joinToString(",")
            }
        }
        return raw
    }

    suspend fun getKeyString(id: UUID, userId: UUID): String? {
        val row = dbQuery {
            ApiKeyTable.select(ApiKeyTable.keyHash, ApiKeyTable.rawKey)
                .where { ApiKeyTable.id eq id }
                .andWhere { ApiKeyTable.userId eq userId }
                .singleOrNull()
        } ?: return null
        val stored = row[ApiKeyTable.rawKey] ?: return null
        return cipher.decrypt(row[ApiKeyTable.keyHash], stored)
    }

    fun availableScopes(): List<ApiKeyScopeInfo> = scopeRegistry.all()

    fun apiPermissions(user: User): List<ApiServicePermissions> = catalogue.permissionsFor(user)

    private suspend fun activeKey(rawKey: String): ResultRow? {
        val keyHash = hash(rawKey)
        val now = System.currentTimeMillis()
        val row = dbQuery {
            ApiKeyTable.selectAll()
                .where { ApiKeyTable.keyHash eq keyHash }
                .singleOrNull()
        } ?: return null
        if (row[ApiKeyTable.isRevoked]) return null
        val expiresAt = row[ApiKeyTable.expiresAt]
        if (expiresAt != null && expiresAt <= now) return null
        return row
    }

    private fun markUsed(row: ResultRow) {
        val id = row[ApiKeyTable.id].value
        val now = System.currentTimeMillis()
        scope.launch {
            dbQuery { ApiKeyTable.update({ ApiKeyTable.id eq id }) { it[lastUsed] = now } }
        }
    }

    suspend fun resolveUser(rawKey: String, requiredScope: ApiKeyScope): User? {
        val row = activeKey(rawKey) ?: return null
        if (requiredScope.id !in splitScopes(row[ApiKeyTable.scopes])) return null
        markUsed(row)
        return userService.findUserById(row[ApiKeyTable.userId].value)
    }

    suspend fun resolveKey(rawKey: String): ResolvedKey? {
        val row = activeKey(rawKey) ?: return null
        val user = userService.findUserById(row[ApiKeyTable.userId].value) ?: return null
        markUsed(row)
        return ResolvedKey(row[ApiKeyTable.id].value, user, splitScopes(row[ApiKeyTable.scopes]).toSet())
    }

    suspend fun listKeys(userId: UUID): List<ApiKeyInfo> = dbQuery {
        ApiKeyTable.selectAll()
            .where { ApiKeyTable.userId eq userId }
            .orderBy(ApiKeyTable.createdAt)
            .map(::map)
    }

    suspend fun revokeKey(id: UUID, userId: UUID): Boolean = dbQuery {
        ApiKeyTable.update({ (ApiKeyTable.id eq id) and (ApiKeyTable.userId eq userId) }) {
            it[isRevoked] = true
        } > 0
    }

    companion object {
        const val KEY_PREFIX = "synara_"
    }
}
