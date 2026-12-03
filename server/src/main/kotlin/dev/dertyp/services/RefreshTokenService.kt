package dev.dertyp.services

import dev.dertyp.core.date
import dev.dertyp.core.plus
import dev.dertyp.data.RefreshToken
import dev.dertyp.db.RefreshTokenTable
import dev.dertyp.core.db.dbQuery
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.jdbc.*
import java.security.MessageDigest
import java.time.Instant
import java.util.*
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

sealed interface RefreshTokenRedemption {
    data class Accepted(val userId: UUID, val sessionId: UUID?) : RefreshTokenRedemption
    data class Reused(val userId: UUID, val sessionId: UUID?) : RefreshTokenRedemption
    data object Rejected : RefreshTokenRedemption
}

class RefreshTokenService : Service() {
    companion object {
        val REUSE_GRACE = 30.seconds

        fun hash(token: String): String =
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8)))

        fun isHash(value: String): Boolean =
            value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }

        fun mapRefreshToken(row: ResultRow): RefreshToken {
            return RefreshToken(
                id = row[RefreshTokenTable.id].value,
                userId = row[RefreshTokenTable.userId].value,
                tokenHash = row[RefreshTokenTable.tokenHash],
                isRevoked = row[RefreshTokenTable.isRevoked],
                expiresAt = Date(row[RefreshTokenTable.expiresAt])
            )
        }
    }

    private fun map(row: ResultRow): RefreshToken = mapRefreshToken(row)

    suspend fun byId(id: UUID): RefreshToken? = queryRefreshToken {
        where { RefreshTokenTable.id eq id }
    }.singleOrNull()

    suspend fun byUserId(userId: UUID): List<RefreshToken> = queryRefreshToken {
        where { RefreshTokenTable.userId eq userId }
    }

    suspend fun validByUserId(userId: UUID): RefreshToken? = queryRefreshToken {
        where { RefreshTokenTable.userId eq userId }
        andWhere { RefreshTokenTable.expiresAt greater Instant.now().toEpochMilli() }
        andWhere { RefreshTokenTable.isRevoked eq false }
        orderBy(RefreshTokenTable.expiresAt, SortOrder.DESC)
    }.firstOrNull()

    suspend fun byToken(token: String): RefreshToken? = queryRefreshToken {
        where { RefreshTokenTable.tokenHash eq hash(token) }
    }.singleOrNull()

    suspend fun validByToken(token: String): RefreshToken? = queryRefreshToken {
        where { RefreshTokenTable.tokenHash eq hash(token) }
        andWhere { RefreshTokenTable.expiresAt greater Instant.now().toEpochMilli() }
        andWhere { RefreshTokenTable.isRevoked eq false }
        orderBy(RefreshTokenTable.expiresAt, SortOrder.DESC)
    }.firstOrNull()

    suspend fun getSessionId(token: String): UUID? = dbQuery {
        RefreshTokenTable.select(RefreshTokenTable.sessionId)
            .where { RefreshTokenTable.tokenHash eq hash(token) }
            .singleOrNull()
            ?.get(RefreshTokenTable.sessionId)
            ?.value
    }

    suspend fun invalidateToken(userId: UUID, token: String) = dbQuery {
        val op = (RefreshTokenTable.userId eq userId)
            .and { RefreshTokenTable.tokenHash eq hash(token) }

        RefreshTokenTable.deleteWhere { op }
    }

    suspend fun redeem(token: String): RefreshTokenRedemption = dbQuery {
        val now = Instant.now().toEpochMilli()
        val row = RefreshTokenTable.selectAll()
            .where { RefreshTokenTable.tokenHash eq hash(token) }
            .andWhere { RefreshTokenTable.expiresAt greater now }
            .singleOrNull()
            ?: return@dbQuery RefreshTokenRedemption.Rejected

        val userId = row[RefreshTokenTable.userId].value
        val sessionId = row[RefreshTokenTable.sessionId]?.value
        val revokedAt = row[RefreshTokenTable.revokedAt]
        when {
            revokedAt == null && row[RefreshTokenTable.isRevoked] -> RefreshTokenRedemption.Rejected
            revokedAt == null -> {
                RefreshTokenTable.update({ RefreshTokenTable.id eq row[RefreshTokenTable.id] }) {
                    it[isRevoked] = true
                    it[RefreshTokenTable.revokedAt] = now
                }
                RefreshTokenRedemption.Accepted(userId, sessionId)
            }
            now - revokedAt <= REUSE_GRACE.inWholeMilliseconds -> RefreshTokenRedemption.Accepted(userId, sessionId)
            else -> RefreshTokenRedemption.Reused(userId, sessionId)
        }
    }

    suspend fun createToken(
        userId: UUID,
        expirationMillis: Duration,
        token: String,
        sessionId: UUID?
    ): RefreshToken? = dbQuery {
        val expirationDate = Instant.now().toEpochMilli().date + expirationMillis

        RefreshTokenTable.insert {
            it[RefreshTokenTable.userId] = userId
            it[RefreshTokenTable.expiresAt] = expirationDate.time
            it[RefreshTokenTable.tokenHash] = hash(token)
            it[RefreshTokenTable.sessionId] = sessionId
        }.resultedValues?.singleOrNull()?.let(::map)
    }

    private suspend fun queryRefreshToken(query: Query.() -> Query = { this }): List<RefreshToken> {
        return dbQuery {
            RefreshTokenTable
                .selectAll()
                .query()
                .map(::map)
        }
    }
}
