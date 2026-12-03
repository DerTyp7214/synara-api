package dev.dertyp.migrations.custom

import dev.dertyp.core.CustomMigration
import dev.dertyp.core.Migration
import dev.dertyp.core.db.dbQuery
import dev.dertyp.core.logTask
import dev.dertyp.db.RefreshTokenTable
import dev.dertyp.services.RefreshTokenService
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.update

@Migration("3.36")
class HashRefreshTokens : CustomMigration() {
    override suspend fun migrate() = logTask("Hash Refresh Tokens") {
        val hashed = dbQuery {
            val plain = RefreshTokenTable.select(RefreshTokenTable.id, RefreshTokenTable.tokenHash)
                .map { it[RefreshTokenTable.id] to it[RefreshTokenTable.tokenHash] }
                .filterNot { (_, value) -> RefreshTokenService.isHash(value) }
            plain.forEach { (id, value) ->
                RefreshTokenTable.update({ RefreshTokenTable.id eq id }) {
                    it[tokenHash] = RefreshTokenService.hash(value)
                }
            }
            plain.size
        }
        log("Hashed $hashed stored refresh tokens")
        mapOf("tokens" to hashed)
    }
}
