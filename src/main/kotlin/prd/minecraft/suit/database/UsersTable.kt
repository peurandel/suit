package prd.minecraft.suit.database

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.java.javaUUID
import org.jetbrains.exposed.v1.javatime.timestamp

object UsersTable : Table("users") {
    val uuid = javaUUID("uuid")
    val username = varchar("username", 32)
    val balance = long("balance").default(0L)
    val firstJoinedAt = timestamp("first_joined_at")
    val lastSeenAt = timestamp("last_seen_at")

    override val primaryKey = PrimaryKey(uuid)
}

