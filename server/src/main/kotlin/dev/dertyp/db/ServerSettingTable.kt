package dev.dertyp.db

import org.jetbrains.exposed.v1.core.Table
import java.time.Instant

object ServerSettingTable : Table("serverSetting") {
    val key = varchar("key", 255)
    val value = text("value")
    val updatedAt = long("updatedAt").clientDefault { Instant.now().toEpochMilli() }

    override val primaryKey = PrimaryKey(key)
}
