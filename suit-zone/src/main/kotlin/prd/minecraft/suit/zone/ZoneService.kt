package prd.minecraft.suit.zone

import org.slf4j.LoggerFactory
import prd.minecraft.suit.database.DatabaseHandle
import java.sql.Connection
import java.time.Duration
import java.util.UUID

/**
 * PostgreSQL SSOT service for `:suit-zone` (`ADR-014` / `ADR-015` / `ADR-016`, `INV-ZONE-001 ~ 005`).
 *
 * Global PostgreSQL lock DAG (extends `:social` with zero lock cycles):
 * 1. `users` (`FOR NO KEY UPDATE`)
 * 2. `guilds` (`ORDER BY guild_id FOR UPDATE`)
 * 3. `zones` (`parent -> child` or `ORDER BY zone_id FOR UPDATE`)
 * 4. Child zone tables (`zone_flags`, `zone_acls`, `zone_leases`, `zone_bans`, `zone_shield_schedules`, `zone_audit_events`)
 *
 * Operations are organized as extension functions across `ZoneCrudService.kt`, `ZoneLeaseService.kt`,
 * `ZoneShieldService.kt`, and `ZoneSqlSupport.kt`.
 */
class ZoneService(
    internal val db: DatabaseHandle,
    internal val snapshotCache: ZoneSnapshotCache,
    internal val shieldCombatEngine: ZoneShieldCombatEngine? = null,
    internal val duelVerifier: ZoneDuelVerifier = ZoneDuelVerifier.DENY_ALL
) {

    companion object {
        internal val logger = LoggerFactory.getLogger(ZoneService::class.java)

        fun validateAndPrepareGuildDisband(jdbc: Connection, guildId: UUID): String? =
            ZoneSqlSupport.validateAndPrepareGuildDisband(jdbc, guildId)

        val LEASE_PROTECTED_DESTRUCTIVE_FLAGS: Set<ZoneFlag> = setOf(
            ZoneFlag.EXPLOSION_BLOCK_DAMAGE,
            ZoneFlag.EXPLOSION_ENTITY_DAMAGE,
            ZoneFlag.FIRE_SPREAD,
            ZoneFlag.FLUID_FLOW,
            ZoneFlag.PISTON_CROSS_BOUNDARY,
            ZoneFlag.PVP_DAMAGE,
            ZoneFlag.BLOCK_BREAK,
            ZoneFlag.BLOCK_PLACE,
            ZoneFlag.CONTAINER_ACCESS
        )
        val MIN_DURATION: Duration = Duration.ofSeconds(1)
        val MAX_LEASE_DURATION: Duration = Duration.ofDays(90)
        val DEFAULT_EVICTION_GRACE: Duration = Duration.ofHours(24)
        val MAX_GRACE_DURATION: Duration = Duration.ofDays(7)
        val MAX_BAN_DURATION: Duration = Duration.ofDays(365)
        val MAX_STATE_DURATION: Duration = Duration.ofDays(7)
        val DEFAULT_DUEL_DURATION: Duration = Duration.ofMinutes(30)
        val MAX_DUEL_DURATION: Duration = Duration.ofHours(2)

        const val MAX_ROOT_ZONES_PER_GUILD: Int = 8
        const val MAX_SUBZONES_PER_PARENT: Int = 64
        const val MAX_SHIELD_HP: Long = 10_000_000L
        const val MOTHERSHIP_DEFAULT_SHIELD_MAX_HP: Long = 50_000L

        const val GUILD_MAX_HORIZONTAL_SPAN: Long = 256L
        const val GUILD_MAX_VERTICAL_SPAN: Long = 384L
        const val GUILD_MAX_BOUNDING_CHUNKS: Long = 512L
        const val GUILD_MAX_CYLINDER_RADIUS: Double = 128.0

        const val ADMIN_MAX_HORIZONTAL_SPAN: Long = 2048L
        const val ADMIN_MAX_VERTICAL_SPAN: Long = 4096L
        const val ADMIN_MAX_BOUNDING_CHUNKS: Long = 16384L
        const val ADMIN_MAX_CYLINDER_RADIUS: Double = 1024.0
        const val MAX_POLYGON_VERTICES: Int = 64

        fun defaultPriorityFor(zoneType: ZoneType): Int = when (zoneType) {
            ZoneType.DIMENSION -> 0
            ZoneType.MOTHERSHIP -> 50
            ZoneType.ADMIN_PUBLIC -> 40
            ZoneType.GUILD_SHIP -> 20
            ZoneType.GUILD_OUTPOST -> 30
            ZoneType.GUILD_SUBZONE -> 80
        }

        fun defaultTrespassPolicyFor(zoneType: ZoneType): TrespassPolicy = when (zoneType) {
            ZoneType.DIMENSION -> TrespassPolicy.ALLOW_PASS
            ZoneType.MOTHERSHIP, ZoneType.ADMIN_PUBLIC -> TrespassPolicy.EVICT_TO_POINT
            ZoneType.GUILD_SHIP, ZoneType.GUILD_OUTPOST, ZoneType.GUILD_SUBZONE -> TrespassPolicy.MARK_TRESPASSER
        }

        fun defaultLeaseMask(leaseType: LeaseType): Long = when (leaseType) {
            LeaseType.BOARDING_PASS -> ZonePermission.BOARDING_PASS_DEFAULT_MASK
            LeaseType.CABIN_LEASE -> ZonePermission.CABIN_LEASE_DEFAULT_MASK
            LeaseType.DOCK_LEASE -> ZonePermission.DOCK_LEASE_DEFAULT_MASK
        }
    }
}
