package dev.dertyp.db

import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.dao.id.IdTable
import org.jetbrains.exposed.v1.core.dao.id.java.UUIDTable
import org.jetbrains.exposed.v1.core.java.javaUUID
import java.time.Instant
import java.util.UUID

object QuizTable : IdTable<UUID>("quiz") {
    override val id: Column<EntityID<UUID>> = javaUUID("id").entityId()
    override val primaryKey = PrimaryKey(id)

    val user = reference("user", UserTable.id, onDelete = ReferenceOption.CASCADE)
    val title = varchar("title", 100)
    val displayName = varchar("displayName", 50)
    val createdAt = long("createdAt").clientDefault { Instant.now().toEpochMilli() }
    val expiresAt = long("expiresAt")
    val endedAt = long("endedAt").nullable()
    val questionCount = integer("questionCount")
    val clipSeconds = integer("clipSeconds")
    val bundleSize = long("bundleSize").nullable()
    val keyBytes = binary("keyBytes", 32)
    val questions = text("questions")
    val period = text("period")

    init {
        index(false, user, createdAt)
        index(false, expiresAt)
    }
}

object QuizResultTable : UUIDTable("quiz_result") {
    val quiz = reference("quiz", QuizTable.id, onDelete = ReferenceOption.CASCADE)
    val name = varchar("name", 24)
    val score = integer("score")
    val rightCount = integer("rightCount")
    val answers = text("answers")
    val createdAt = long("createdAt").clientDefault { Instant.now().toEpochMilli() }
    val seen = bool("seen").default(false)

    init {
        index(false, quiz, createdAt)
    }
}
