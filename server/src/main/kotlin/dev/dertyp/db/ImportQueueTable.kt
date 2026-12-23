package dev.dertyp.db

import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.dao.id.java.UUIDTable
import java.time.Instant

object ImportQueueTable : UUIDTable("import_queue") {
    val position = long("position")
    val user = reference("user", UserTable.id, onDelete = ReferenceOption.CASCADE).nullable()
    val entry = text("entry")
    val maxRetries = integer("maxRetries")
    val tracks = text("tracks").nullable()
    val completion = text("completion").nullable()
    val attempts = integer("attempts").default(0)
    val createdAt = long("createdAt").clientDefault { Instant.now().toEpochMilli() }
}
