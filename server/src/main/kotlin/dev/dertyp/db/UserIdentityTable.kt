package dev.dertyp.db

import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.dao.id.java.UUIDTable
import java.time.Instant

object UserIdentityTable : UUIDTable("user_identity") {
    val userId = reference("userId", UserTable.id, onDelete = ReferenceOption.CASCADE)
    val issuer = varchar("issuer", 255)
    val subject = varchar("subject", 255)
    val label = varchar("label", 255)
    val createdAt = long("createdAt").clientDefault { Instant.now().toEpochMilli() }
    val lastLoginAt = long("lastLoginAt").nullable()

    init {
        uniqueIndex(issuer, subject)
        uniqueIndex(userId, issuer)
    }
}
