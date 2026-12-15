package prd.minecraft.suit.zone

import java.time.Instant
import java.util.UUID

enum class ZoneType {
    DIMENSION,
    MOTHERSHIP,
    ADMIN_PUBLIC,
    GUILD_SHIP,
    GUILD_OUTPOST,
    GUILD_SUBZONE;

    fun isGuildOwned(): Boolean =
        this == GUILD_SHIP || this == GUILD_OUTPOST || this == GUILD_SUBZONE

    fun isSiegeableGuildRoot(): Boolean =
        this == GUILD_SHIP || this == GUILD_OUTPOST
}

enum class SubzoneRole {
    GENERAL,
    MODULE_BAY,
    VAULT,
    DOCK,
    CABIN
}

enum class ZoneShapeType {
    DIMENSION,
    AABB_3D,
    CYLINDER_Y,
    POLYGON_2D_WITH_Y
}

enum class ZoneOperationalState {
    SAFE_HARBOR,
    RESTRICTED,
    SHIELD_ENGAGED,
    DUEL_COMBAT,
    BREACHED
}

enum class ZoneStateReason {
    MANUAL,
    DUEL,
    WAR_SHIELD_TIMER,
    ADMIN_OVERRIDE
}

enum class TrespassPolicy {
    ALLOW_PASS,
    EVICT_TO_POINT,
    MARK_TRESPASSER
}

enum class FlagValue {
    ALLOW,
    DENY,
    INHERIT
}

/**
 * Granular zone policy flags (`ADR-014` §4.2, `ADR-016`).
 */
enum class ZoneFlag {
    BLOCK_BREAK,
    BLOCK_PLACE,
    CONTAINER_ACCESS,
    INTERACT,
    PVP_DAMAGE,
    PVE_DAMAGE,
    NON_HOSTILE_ENTITY_PROTECT,
    EXPLOSION_BLOCK_DAMAGE,
    EXPLOSION_ENTITY_DAMAGE,
    FIRE_SPREAD,
    FLUID_FLOW,
    PISTON_CROSS_BOUNDARY,
    PROJECTILE_ENTRY,
    ITEM_PICKUP_DROP,
    CHORUS_PEARL_TELEPORT,
    ENTRY,
    SUIT_FLIGHT,
    SUIT_COMBAT_MODE,
    ARMORY_STATION;

    companion object {
        fun fromNameOrNull(raw: String): ZoneFlag? =
            entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) }
    }
}

/**
 * Bitmask permissions granted via `zone_acls` and `zone_leases`.
 */
enum class ZonePermission(val bit: Long) {
    ENTRY(1L shl 0),
    BUILD(1L shl 1),
    CONTAINER(1L shl 2),
    INTERACT(1L shl 3),
    COMBAT_BYPASS(1L shl 4),
    MANAGE(1L shl 5),
    ARMORY(1L shl 6);

    companion object {
        val ALL_MASK: Long = entries.fold(0L) { acc, perm -> acc or perm.bit }
        val BOARDING_PASS_DEFAULT_MASK: Long = ENTRY.bit or INTERACT.bit or ARMORY.bit
        val CABIN_LEASE_DEFAULT_MASK: Long = ENTRY.bit or BUILD.bit or CONTAINER.bit or INTERACT.bit or ARMORY.bit
        val DOCK_LEASE_DEFAULT_MASK: Long = ENTRY.bit or CONTAINER.bit or INTERACT.bit or ARMORY.bit

        fun maskOf(vararg permissions: ZonePermission): Long =
            permissions.fold(0L) { acc, perm -> acc or perm.bit }

        fun hasPermission(mask: Long, permission: ZonePermission): Boolean =
            (mask and permission.bit) != 0L

        fun isValidMask(mask: Long): Boolean =
            mask >= 0L && (mask and ALL_MASK.inv()) == 0L
    }
}

enum class ZoneAclSubjectType {
    PLAYER,
    GUILD,
    GUILD_ROLE,
    PARTY_OF,
    ALLIED_GUILDS,
    EVERYONE
}

enum class AclEffect {
    ALLOW,
    DENY
}

enum class LeaseType {
    BOARDING_PASS,
    CABIN_LEASE,
    DOCK_LEASE;

    fun isExclusiveSubzoneLease(): Boolean =
        this == CABIN_LEASE || this == DOCK_LEASE
}

enum class LeasePhase {
    ACTIVE,
    EVICTION_GRACE,
    EXPIRED
}

data class EvictionPoint(
    val dimensionId: String,
    val x: Double,
    val y: Double,
    val z: Double
)

data class ZoneRecord(
    val zoneId: UUID,
    val zoneKey: String,
    val displayName: String,
    val zoneType: ZoneType,
    val subzoneRole: SubzoneRole?,
    val parentZoneId: UUID?,
    val ownerGuildId: UUID?,
    val ownerUserUuid: UUID?,
    val dimensionId: String,
    val bounds: ZoneBounds,
    val priority: Int,
    val operationalState: ZoneOperationalState,
    val stateReason: ZoneStateReason?,
    val stateExpiresAt: Instant?,
    val trespassPolicy: TrespassPolicy,
    val trespassGraceSeconds: Int,
    val evictionPoint: EvictionPoint?,
    val isVirtualFallback: Boolean = false
)

data class ZoneAclRecord(
    val aclId: UUID,
    val zoneId: UUID,
    val subjectType: ZoneAclSubjectType,
    val subjectId: UUID?,
    val subjectSubId: UUID?,
    val permissionsMask: Long,
    val effect: AclEffect
)

data class ZoneLeaseRecord(
    val leaseId: UUID,
    val zoneId: UUID,
    val tenantUuid: UUID,
    val leaseType: LeaseType,
    val permissionsMask: Long,
    val grantedBy: UUID?,
    val createdAt: Instant,
    val expiresAt: Instant,
    val graceEndsAt: Instant,
    val revokedAt: Instant?,
    val evictionDispatchedAt: Instant?
) {
    /**
     * Evaluates lease lifecycle strictly at query time (`INV-ZONE-002`), independent of background workers.
     */
    fun phaseAt(now: Instant): LeasePhase {
        if (revokedAt != null) return LeasePhase.EXPIRED
        if (now.isBefore(expiresAt)) return LeasePhase.ACTIVE
        if (now.isBefore(graceEndsAt)) return LeasePhase.EVICTION_GRACE
        return LeasePhase.EXPIRED
    }
}

data class ZoneBanRecord(
    val zoneId: UUID,
    val bannedUserUuid: UUID,
    val bannedBy: UUID?,
    val reason: String,
    val createdAt: Instant,
    val expiresAt: Instant?
) {
    fun isActiveAt(now: Instant): Boolean = expiresAt == null || now.isBefore(expiresAt)
}

data class ZoneShieldScheduleRecord(
    val zoneId: UUID,
    val activeDayMask: Int,
    val activeStartMinuteUtc: Int,
    val activeDurationMinutes: Int,
    val pendingDayMask: Int?,
    val pendingStartMinuteUtc: Int?,
    val pendingDurationMinutes: Int?,
    val pendingEffectiveAt: Instant?,
    val warGraceHours: Int,
    val shieldMaxHp: Long = ZoneShieldEvaluator.DEFAULT_SHIELD_MAX_HP,
    val shieldHp: Long = ZoneShieldEvaluator.DEFAULT_SHIELD_MAX_HP,
    val shieldRebootLockedUntil: Instant? = null,
    val shieldInvulnerable: Boolean = false,
    val shieldEpoch: Long = 0L
)

/**
 * SF weapon-tier multipliers applied when hostile attacks strike an active Protoss Plasma Shield (`ADR-016`).
 * Downstream `:suit-combat` plugs directly into `BALLISTIC_HEAVY` / `BALLISTIC_LIGHT` / `SIEGE_EXPLOSION`.
 */
enum class ZoneShieldDamageKind(val multiplier: Double) {
    SIEGE_EXPLOSION(2.5),
    SUIT_WEAPON(2.0),
    BALLISTIC_HEAVY(2.0),
    BALLISTIC_LIGHT(1.0),
    VANILLA_PROJECTILE(0.35),
    MELEE_OR_BLOCK(0.2)
}

data class ShieldImpactResult(
    val absorbed: Boolean,
    val zone: ZoneRecord?,
    val damageDealt: Long,
    val remainingHp: Long,
    val maxHp: Long,
    val collapsedToBreached: Boolean,
    val shieldEpoch: Long = 0L
)

data class ShieldCheckpoint(
    val hp: Long,
    val epoch: Long
)

data class ShieldRechargeResult(
    val zoneId: UUID,
    val previousHp: Long,
    val currentHp: Long,
    val maxHp: Long,
    val costPaid: Long,
    val rebootedState: ZoneOperationalState?,
    val addedHp: Long = (currentHp - previousHp).coerceAtLeast(0L),
    val shieldEpoch: Long = 0L
)

/**
 * Pluggable cost adapter for resource-powered Protoss Shield Batteries (`ADR-016`).
 * Stage 2 uses atomic `users.balance` coin debit (`zone.shield.coin_per_hp`);
 * Phase 3B extends to guild treasuries and Polymer shield battery cells without changing core logic.
 */
fun interface ShieldBatteryCostProvider {
    fun calculateCoinCost(zone: ZoneRecord, hpToRestore: Long): Long

    companion object {
        val DEFAULT: ShieldBatteryCostProvider = ShieldBatteryCostProvider { _, hp ->
            Math.multiplyExact(hp, ZoneShieldEvaluator.DEFAULT_COIN_PER_HP)
        }
    }
}

/**
 * SPI hook invoked exactly once when a lease finishes its [LeasePhase.EVICTION_GRACE] window (`ADR-016`).
 * Phase 3B binds container-to-settlement escrow transfer here.
 */
fun interface ZoneEvictionHandler {
    fun onLeaseEvictionFinalized(event: LeaseEvictionEvent)
}

/**
 * SPI verifying mutual duel consent before non-admin transitions to [ZoneOperationalState.DUEL_COMBAT] (`C-05`, `INV-ZONE-004`).
 * Defaults to fail-closed [DENY_ALL] until Phase 3B mutual ship-duel contracts are wired.
 */
fun interface ZoneDuelVerifier {
    fun isMutualDuelAuthorized(zoneId: UUID, actorUuid: UUID, now: Instant): Boolean

    companion object {
        val DENY_ALL: ZoneDuelVerifier = ZoneDuelVerifier { _, _, _ -> false }
    }
}

data class LeaseEvictionEvent(
    val leaseId: UUID,
    val zoneId: UUID,
    val zoneKey: String,
    val tenantUuid: UUID,
    val leaseType: LeaseType,
    val expiredAt: Instant,
    val graceEndedAt: Instant
)

data class ZoneActionResult<T>(
    val success: Boolean,
    val message: String,
    val data: T? = null
) {
    companion object {
        fun <T> ok(message: String, data: T? = null): ZoneActionResult<T> =
            ZoneActionResult(true, message, data)

        fun <T> fail(message: String): ZoneActionResult<T> =
            ZoneActionResult(false, message, null)
    }
}
