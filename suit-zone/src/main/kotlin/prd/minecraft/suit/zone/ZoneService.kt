package prd.minecraft.suit.zone

import org.slf4j.LoggerFactory
import prd.minecraft.suit.database.DatabaseHandle
import java.sql.Connection
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * PostgreSQL SSOT service for `:zone-protection` (`ADR-014` / `ADR-015` / `ADR-016`, `INV-ZONE-001 ~ 005`).
 *
 * Global PostgreSQL lock DAG (extends `:social` with zero lock cycles):
 * 1. `users` (`FOR NO KEY UPDATE`)
 * 2. `guilds` (`ORDER BY guild_id FOR UPDATE`)
 * 3. `zones` (`parent -> child` or `ORDER BY zone_id FOR UPDATE`)
 * 4. Child zone tables (`zone_flags`, `zone_acls`, `zone_leases`, `zone_bans`, `zone_shield_schedules`, `zone_audit_events`)
 *
 * Domain implementations are decomposed into [ZoneCrudService], [ZoneLeaseService],
 * [ZoneShieldService], and [ZoneSqlSupport] (`ADR-020` M1).
 */
class ZoneService(
    private val db: DatabaseHandle,
    private val snapshotCache: ZoneSnapshotCache,
    private val shieldCombatEngine: ZoneShieldCombatEngine? = null,
    private val duelVerifier: ZoneDuelVerifier = ZoneDuelVerifier.DENY_ALL
) {
    private val crud = ZoneCrudService(db, snapshotCache)
    private val leases = ZoneLeaseService(db, snapshotCache)
    private val shields = ZoneShieldService(db, snapshotCache, shieldCombatEngine, duelVerifier)

    // Zone Creation, Deletion, Flags, ACLs & Bans
    suspend fun createRootZone(
        actorUuid: UUID?,
        isAdmin: Boolean,
        rawZoneKey: String,
        rawDisplayName: String,
        zoneType: ZoneType,
        dimensionId: String,
        bounds: ZoneBounds,
        ownerGuildId: UUID? = null,
        ownerUserUuid: UUID? = null,
        priority: Int = defaultPriorityFor(zoneType),
        trespassPolicy: TrespassPolicy = defaultTrespassPolicyFor(zoneType),
        trespassGraceSeconds: Int = 10,
        evictionPoint: EvictionPoint? = null
    ): ZoneActionResult<ZoneRecord> = crud.createRootZone(
        actorUuid, isAdmin, rawZoneKey, rawDisplayName, zoneType, dimensionId, bounds,
        ownerGuildId, ownerUserUuid, priority, trespassPolicy, trespassGraceSeconds, evictionPoint
    )

    suspend fun createSubzone(
        actorUuid: UUID,
        isAdmin: Boolean,
        parentZoneId: UUID,
        rawZoneKey: String,
        rawDisplayName: String,
        subzoneRole: SubzoneRole,
        bounds: ZoneBounds,
        priority: Int? = null,
        trespassPolicy: TrespassPolicy = TrespassPolicy.EVICT_TO_POINT,
        trespassGraceSeconds: Int = 10,
        evictionPoint: EvictionPoint? = null
    ): ZoneActionResult<ZoneRecord> = crud.createSubzone(
        actorUuid, isAdmin, parentZoneId, rawZoneKey, rawDisplayName, subzoneRole,
        bounds, priority, trespassPolicy, trespassGraceSeconds, evictionPoint
    )

    suspend fun deleteZone(actorUuid: UUID, isAdmin: Boolean, zoneId: UUID): ZoneActionResult<Unit> =
        crud.deleteZone(actorUuid, isAdmin, zoneId)

    suspend fun setFlag(
        actorUuid: UUID,
        isAdmin: Boolean,
        zoneId: UUID,
        flag: ZoneFlag,
        value: FlagValue
    ): ZoneActionResult<Unit> = crud.setFlag(actorUuid, isAdmin, zoneId, flag, value)

    suspend fun setAcl(
        actorUuid: UUID,
        isAdmin: Boolean,
        zoneId: UUID,
        subjectType: ZoneAclSubjectType,
        subjectId: UUID?,
        subjectSubId: UUID?,
        permissionsMask: Long,
        effect: AclEffect = AclEffect.ALLOW
    ): ZoneActionResult<ZoneAclRecord> = crud.setAcl(
        actorUuid, isAdmin, zoneId, subjectType, subjectId, subjectSubId, permissionsMask, effect
    )

    suspend fun removeAcl(
        actorUuid: UUID,
        isAdmin: Boolean,
        zoneId: UUID,
        subjectType: ZoneAclSubjectType,
        subjectId: UUID?,
        subjectSubId: UUID?,
        effect: AclEffect? = null
    ): ZoneActionResult<Unit> = crud.removeAcl(
        actorUuid, isAdmin, zoneId, subjectType, subjectId, subjectSubId, effect
    )

    suspend fun banPlayer(
        actorUuid: UUID,
        isAdmin: Boolean,
        zoneId: UUID,
        targetUserUuid: UUID,
        reason: String,
        duration: Duration? = null
    ): ZoneActionResult<Unit> = crud.banPlayer(actorUuid, isAdmin, zoneId, targetUserUuid, reason, duration)

    suspend fun unbanPlayer(
        actorUuid: UUID,
        isAdmin: Boolean,
        zoneId: UUID,
        targetUserUuid: UUID
    ): ZoneActionResult<Unit> = crud.unbanPlayer(actorUuid, isAdmin, zoneId, targetUserUuid)

    // Expiring Leases & WITHDRAW_ONLY Eviction
    suspend fun grantLease(
        actorUuid: UUID,
        isAdmin: Boolean,
        zoneId: UUID,
        tenantUuid: UUID,
        leaseType: LeaseType,
        duration: Duration,
        graceDuration: Duration = if (leaseType.isExclusiveSubzoneLease()) DEFAULT_EVICTION_GRACE else Duration.ZERO,
        permissionsMask: Long = defaultLeaseMask(leaseType)
    ): ZoneActionResult<ZoneLeaseRecord> = leases.grantLease(
        actorUuid, isAdmin, zoneId, tenantUuid, leaseType, duration, graceDuration, permissionsMask
    )

    suspend fun revokeLease(actorUuid: UUID, isAdmin: Boolean, leaseId: UUID): ZoneActionResult<Unit> =
        leases.revokeLease(actorUuid, isAdmin, leaseId)

    suspend fun dispatchExpiredLeaseEvictions(
        evictionHandler: ZoneEvictionHandler,
        nowOverride: Instant? = null
    ): List<LeaseEvictionEvent> = leases.dispatchExpiredLeaseEvictions(evictionHandler, nowOverride)

    // Shield Timer Scheduling & Operational State Transitions
    suspend fun scheduleShieldWindow(
        actorUuid: UUID,
        isAdmin: Boolean,
        zoneId: UUID,
        dayMask: Int,
        startMinuteUtc: Int,
        durationMinutes: Int
    ): ZoneActionResult<ZoneShieldScheduleRecord> = shields.scheduleShieldWindow(
        actorUuid, isAdmin, zoneId, dayMask, startMinuteUtc, durationMinutes
    )

    suspend fun transitionOperationalState(
        actorUuid: UUID?,
        isAdmin: Boolean,
        zoneId: UUID,
        targetState: ZoneOperationalState,
        reason: ZoneStateReason,
        duration: Duration? = null,
        evaluationNow: Instant? = null
    ): ZoneActionResult<ZoneOperationalState> = shields.transitionOperationalState(
        actorUuid, isAdmin, zoneId, targetState, reason, duration, evaluationNow
    )

    suspend fun persistShieldHpCheckpoint(
        zoneId: UUID,
        currentHp: Long,
        expectedEpoch: Long? = null
    ): Boolean = shields.persistShieldHpCheckpoint(zoneId, currentHp, expectedEpoch)

    suspend fun persistShieldHpCheckpointsBatch(
        checkpoints: Map<UUID, ShieldCheckpoint>
    ): Int = shields.persistShieldHpCheckpointsBatch(checkpoints)

    suspend fun collapseShieldToBreached(
        zoneId: UUID,
        nowOverride: Instant? = null
    ): ZoneActionResult<ZoneOperationalState> = shields.collapseShieldToBreached(zoneId, nowOverride)

    suspend fun rechargeShieldBattery(
        actorUuid: UUID,
        isAdmin: Boolean,
        zoneId: UUID,
        requestedHp: Long,
        costProvider: ShieldBatteryCostProvider = ShieldBatteryCostProvider.DEFAULT,
        nowOverride: Instant? = null
    ): ZoneActionResult<ShieldRechargeResult> = shields.rechargeShieldBattery(
        actorUuid, isAdmin, zoneId, requestedHp, costProvider, nowOverride
    )

    suspend fun configureShieldParams(
        actorUuid: UUID,
        isAdmin: Boolean,
        zoneId: UUID,
        maxHp: Long,
        currentHp: Long = maxHp,
        invulnerable: Boolean = false
    ): ZoneActionResult<ZoneShieldScheduleRecord> = shields.configureShieldParams(
        actorUuid, isAdmin, zoneId, maxHp, currentHp, invulnerable
    )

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
