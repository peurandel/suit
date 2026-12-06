package prd.minecraft.suit.zone

import prd.minecraft.suit.social.DiplomacyStatus
import prd.minecraft.suit.social.GuildPermission
import prd.minecraft.suit.social.IffContext
import prd.minecraft.suit.social.SocialIffResolver
import java.time.Instant
import java.util.UUID

data class ZoneDecision(
    val allowed: Boolean,
    val reason: String = "",
    val zone: ZoneRecord? = null
) {
    companion object {
        val ALLOWED = ZoneDecision(true)
    }
}

sealed class ContainerAccessDecision {
    data class AllowFull(val zone: ZoneRecord?) : ContainerAccessDecision()
    data class AllowWithdrawOnly(
        val zone: ZoneRecord,
        val leaseId: UUID,
        val graceEndsAt: Instant
    ) : ContainerAccessDecision()
    data class Deny(val reason: String, val zone: ZoneRecord?) : ContainerAccessDecision()
}

sealed class EntryDecision {
    data class Allow(val primaryZone: ZoneRecord?) : EntryDecision()
    data class DenyCombatTag(val zone: ZoneRecord) : EntryDecision()
    data class DenyBanned(val zone: ZoneRecord, val reason: String) : EntryDecision()
    data class DenyUnauthorized(val zone: ZoneRecord) : EntryDecision()
}

data class SuitZonePolicy(
    val flightAllowed: Boolean,
    val combatModeAllowed: Boolean,
    val armoryStationAllowed: Boolean,
    val primaryZone: ZoneRecord?
)

enum class BoundaryActionKind {
    PISTON,
    FLUID_FLOW,
    FIRE_SPREAD,
    EXPLOSION_BLOCK,
    EXPLOSION_ENTITY,
    HOPPER_TRANSFER,
    PROJECTILE_ENTRY,
    CHORUS_PEARL_TELEPORT,
    DISPENSER
}

/**
 * Pure O(1) lock-free zone policy evaluator (`INV-ZONE-001 ~ 005`, `INV-THR-001`).
 *
 * Reads ONLY from [ZoneSnapshotCache] and [SocialIffResolver] (zero DB I/O on server thread).
 * Enforces:
 * - Hierarchical flag inheritance (`zone -> parent -> ... -> dimension -> type default`)
 * - Protoss Plasma Shield operational state machine (`SAFE_HARBOR`, `RESTRICTED`, `SHIELD_ENGAGED` [asymmetric bunker + lock-in CQB], `DUEL_COMBAT`, `BREACHED`)
 * - Hull-preserving siege rules (`DUEL_COMBAT` -> `MODULE_BAY` only; `BREACHED` -> containers/interact/breachables/`MODULE_BAY`, hull preserved)
 * - Exact query-time lease phase evaluation (`ACTIVE` -> `EVICTION_GRACE` [`WITHDRAW_ONLY` + landlord blocked] -> `EXPIRED`)
 * - Bidirectional safezone PvP/projectile defense, non-hostile NPC protection, and Suit policy flags.
 */
class ZonePolicyEvaluator(
    private val snapshotCache: ZoneSnapshotCache,
    private val iffResolver: SocialIffResolver
) {
    fun primaryZoneAt(dimensionId: String, x: Double, y: Double, z: Double): ZoneRecord? =
        snapshotCache.snapshot()
            .primaryZoneAt(dimensionId, x, y, z, snapshotCache.currentVirtualMothership())

    fun zonesAt(dimensionId: String, x: Double, y: Double, z: Double): List<ZoneRecord> =
        snapshotCache.snapshot()
            .zonesAt(dimensionId, x, y, z, snapshotCache.currentVirtualMothership())

    private fun statePrecedence(state: ZoneOperationalState): Int = when (state) {
        ZoneOperationalState.BREACHED -> 4
        ZoneOperationalState.SHIELD_ENGAGED -> 3
        ZoneOperationalState.DUEL_COMBAT -> 2
        ZoneOperationalState.RESTRICTED -> 1
        ZoneOperationalState.SAFE_HARBOR -> 0
    }

    /**
     * Cycle-safe iterative resolution of highest-precedence operational state (`BREACHED > SHIELD_ENGAGED > DUEL_COMBAT > RESTRICTED > SAFE_HARBOR`) (`BUG-08`).
     */
    fun effectiveOperationalState(zone: ZoneRecord, snapshot: ZoneSnapshot, now: Instant): ZoneOperationalState {
        var best = if (zone.stateExpiresAt != null && !now.isBefore(zone.stateExpiresAt)) {
            ZoneOperationalState.SAFE_HARBOR
        } else {
            zone.operationalState
        }
        var bestRank = statePrecedence(best)
        var parentId = zone.parentZoneId ?: return best
        if (bestRank == 4) return best

        var visited: HashSet<UUID>? = null
        var steps = 0
        while (true) {
            val parent = snapshot.zonesById[parentId] ?: break
            if (steps == 0) {
                if (parent.zoneId == zone.zoneId) break
            } else {
                val set = visited ?: HashSet<UUID>(4).also {
                    it.add(zone.zoneId)
                    it.add(zone.parentZoneId)
                    visited = it
                }
                if (!set.add(parent.zoneId)) break
            }
            val curState = if (parent.stateExpiresAt != null && !now.isBefore(parent.stateExpiresAt)) {
                ZoneOperationalState.SAFE_HARBOR
            } else {
                parent.operationalState
            }
            val curRank = statePrecedence(curState)
            if (curRank > bestRank) {
                best = curState
                bestRank = curRank
                if (bestRank == 4) break
            }
            parentId = parent.parentZoneId ?: break
            steps++
        }
        return best
    }

    /**
     * Single-pass cycle-safe resolution of [ZoneStateReason] responsible for the highest-precedence active
     * operational state across [zone] and its parent hierarchy (`C-05`, `BUG-08`).
     */
    fun effectiveStateReason(zone: ZoneRecord, snapshot: ZoneSnapshot, now: Instant): ZoneStateReason? {
        val ownExpired = zone.stateExpiresAt != null && !now.isBefore(zone.stateExpiresAt)
        var bestState = if (ownExpired) ZoneOperationalState.SAFE_HARBOR else zone.operationalState
        var bestRank = statePrecedence(bestState)
        var bestReason: ZoneStateReason? = if (ownExpired) null else zone.stateReason
        var parentId = zone.parentZoneId ?: return bestReason

        var visited: HashSet<UUID>? = null
        var steps = 0
        while (true) {
            val parent = snapshot.zonesById[parentId] ?: break
            if (steps == 0) {
                if (parent.zoneId == zone.zoneId) break
            } else {
                val set = visited ?: HashSet<UUID>(4).also {
                    it.add(zone.zoneId)
                    it.add(zone.parentZoneId)
                    visited = it
                }
                if (!set.add(parent.zoneId)) break
            }
            val pExpired = parent.stateExpiresAt != null && !now.isBefore(parent.stateExpiresAt)
            val pState = if (pExpired) ZoneOperationalState.SAFE_HARBOR else parent.operationalState
            val pReason = if (pExpired) null else parent.stateReason
            val pRank = statePrecedence(pState)
            if (pRank > bestRank) {
                bestState = pState
                bestRank = pRank
                bestReason = pReason
            } else if (pRank == bestRank && pReason != null) {
                bestReason = pReason
            }
            parentId = parent.parentZoneId ?: break
            steps++
        }
        return bestReason
    }

    /**
     * Returns `true` only when [zone] is in a genuine siege/admin `BREACHED` state (`INV-ZONE-005`, `C-05`).
     * `DUEL`-reasoned `BREACHED` (e.g. shield collapse during `DUEL_COMBAT`) MUST NEVER unlock exclusive
     * tenant leases, containers, non-hostile entities, hoppers, or item looting.
     */
    fun isTrueSiegeBreached(
        zone: ZoneRecord,
        snapshot: ZoneSnapshot,
        now: Instant = Instant.now()
    ): Boolean = effectiveOperationalState(zone, snapshot, now) == ZoneOperationalState.BREACHED &&
        effectiveStateReason(zone, snapshot, now) != ZoneStateReason.DUEL

    fun resolveFlag(zone: ZoneRecord, flag: ZoneFlag, snapshot: ZoneSnapshot): Boolean {
        val virtualFallback = snapshotCache.currentVirtualMothership()
        var current: ZoneRecord? = zone
        var visited: HashSet<UUID>? = null
        var steps = 0
        while (current != null) {
            if (steps >= 2) {
                val set = visited ?: HashSet<UUID>(4).also {
                    it.add(zone.zoneId)
                    zone.parentZoneId?.let { pid -> it.add(pid) }
                    visited = it
                }
                if (!set.add(current.zoneId)) break
            } else if (steps == 1 && current.zoneId == zone.zoneId) {
                break
            }
            when (snapshot.flagOf(current, flag, virtualFallback)) {
                FlagValue.ALLOW -> return true
                FlagValue.DENY -> return false
                FlagValue.INHERIT -> {
                    val parentId = current.parentZoneId ?: break
                    current = snapshot.zonesById[parentId]
                    steps++
                }
            }
        }
        return defaultFlagForZoneType(zone.zoneType, flag)
    }

    fun evaluateBlockBreak(
        actorUuid: UUID,
        dimensionId: String,
        bx: Int,
        by: Int,
        bz: Int,
        isBreachableBlock: Boolean = false,
        isAdminBypass: Boolean = false,
        now: Instant = Instant.now(),
        actorX: Double? = null,
        actorY: Double? = null,
        actorZ: Double? = null
    ): ZoneDecision {
        if (isAdminBypass) return ZoneDecision.ALLOWED
        val snapshot = snapshotCache.snapshot()
        val virtualFallback = snapshotCache.currentVirtualMothership()
        val primary = snapshot.primaryZoneAt(dimensionId, bx + 0.5, by + 0.5, bz + 0.5, virtualFallback)
            ?: return ZoneDecision.ALLOWED

        if (isBannedInHierarchy(actorUuid, primary, snapshot, now) != null) {
            return ZoneDecision(false, "이 구역에서 추방된 상태입니다.", primary)
        }

        val state = effectiveOperationalState(primary, snapshot, now)
        val siegeBreached = isTrueSiegeBreached(primary, snapshot, now)

        // Siege / Duel hull-preserving rules evaluated BEFORE EVICTION_GRACE so fake leases can never make MODULE_BAY invulnerable (INV-ZONE-004)
        if (siegeBreached && primary.zoneType.isGuildOwned()) {
            if (primary.subzoneRole == SubzoneRole.MODULE_BAY || isBreachableBlock) {
                return ZoneDecision(true, "breached_target_allowed", primary)
            }
            if (!hasZonePermission(actorUuid, primary, ZonePermission.BUILD, GuildPermission.ZONE_BUILD, snapshot, now)) {
                return ZoneDecision(false, "강습(BREACHED) 중에도 함선/거점의 기본 선체 구조는 파괴할 수 없습니다.", primary)
            }
        } else if ((state == ZoneOperationalState.DUEL_COMBAT || (state == ZoneOperationalState.BREACHED && !siegeBreached)) &&
            primary.zoneType.isGuildOwned()
        ) {
            if (primary.subzoneRole == SubzoneRole.MODULE_BAY) {
                return ZoneDecision(true, "duel_module_bay_allowed", primary)
            }
            if (!hasZonePermission(actorUuid, primary, ZonePermission.BUILD, GuildPermission.ZONE_BUILD, snapshot, now)) {
                return ZoneDecision(false, "결투(DUEL_COMBAT) 중에는 지정된 모듈 구획(MODULE_BAY)만 파손할 수 있습니다.", primary)
            }
        }

        // Check exclusive EVICTION_GRACE protection: neither tenant nor landlord may destroy blocks in a grace cabin/dock
        val graceLease = findAnyExclusiveGraceLease(primary, snapshot, now)
        if (graceLease != null) {
            return if (graceLease.tenantUuid == actorUuid) {
                ZoneDecision(false, "반출 유예 기간 중에는 블록을 파괴할 수 없습니다. 컨테이너에서 물품만 회수하세요.", primary)
            } else {
                ZoneDecision(false, "세입자 반출 유예 기간 중에는 해당 구획의 블록을 파괴할 수 없습니다.", primary)
            }
        }

        // Audit C-06 / INV-ZONE-005: Active exclusive cabin/dock lease excludes landlord & guild from breaking tenant blocks/chests!
        val activeExclusive = findAnyExclusiveActiveLease(primary, snapshot, now)
        if (activeExclusive != null && activeExclusive.tenantUuid != actorUuid && !siegeBreached) {
            return ZoneDecision(false, "단독 임대 중인 구획의 블록은 임차인 외에는 파괴할 수 없습니다.", primary)
        }

        if (hasZonePermission(actorUuid, primary, ZonePermission.BUILD, GuildPermission.ZONE_BUILD, snapshot, now)) {
            return ZoneDecision(true, "authorized_build", primary)
        }
        val flagAllowed = resolveFlag(primary, ZoneFlag.BLOCK_BREAK, snapshot)
        return if (flagAllowed) {
            ZoneDecision(true, "flag_allow", primary)
        } else {
            // BUG-08: Only exterior, non-friendly block strikes may emit "shield_absorbed" and drain the dome shield.
            val canDrainShield = if (state == ZoneOperationalState.SHIELD_ENGAGED) {
                val primaryRootId = rootZoneIdOf(primary, snapshot)
                val friendlyToShield = isFriendlyToShieldRoot(actorUuid, primary, snapshot, now)
                val insideSameDome = if (actorX != null && actorY != null && actorZ != null) {
                    val actorPrimary = snapshot.primaryZoneAt(dimensionId, actorX, actorY, actorZ, virtualFallback)
                    actorPrimary != null && rootZoneIdOf(actorPrimary, snapshot) == primaryRootId
                } else {
                    false
                }
                !friendlyToShield && !insideSameDome
            } else {
                false
            }
            val reason = if (canDrainShield) {
                "shield_absorbed"
            } else {
                "[${primary.displayName}] 구역에서는 블록을 파괴할 수 없습니다."
            }
            ZoneDecision(false, reason, primary)
        }
    }

    fun evaluateBlockPlace(
        actorUuid: UUID,
        dimensionId: String,
        bx: Int,
        by: Int,
        bz: Int,
        isAdminBypass: Boolean = false,
        now: Instant = Instant.now()
    ): ZoneDecision {
        if (isAdminBypass) return ZoneDecision.ALLOWED
        val snapshot = snapshotCache.snapshot()
        val primary = snapshot.primaryZoneAt(dimensionId, bx + 0.5, by + 0.5, bz + 0.5, snapshotCache.currentVirtualMothership())
            ?: return ZoneDecision.ALLOWED

        if (isBannedInHierarchy(actorUuid, primary, snapshot, now) != null) {
            return ZoneDecision(false, "이 구역에서 추방된 상태입니다.", primary)
        }

        // Strict WITHDRAW_ONLY during EVICTION_GRACE: no block placement by anyone
        val graceLease = findAnyExclusiveGraceLease(primary, snapshot, now)
        if (graceLease != null) {
            return ZoneDecision(false, "반출 유예 기간 중에는 블록을 설치할 수 없습니다.", primary)
        }

        // Audit C-06 / INV-ZONE-005: Active exclusive cabin/dock lease excludes landlord & guild from placing blocks inside leased space!
        val activeExclusive = findAnyExclusiveActiveLease(primary, snapshot, now)
        if (activeExclusive != null && activeExclusive.tenantUuid != actorUuid && !isTrueSiegeBreached(primary, snapshot, now)) {
            return ZoneDecision(false, "단독 임대 중인 구획에는 임차인 외에는 블록을 설치할 수 없습니다.", primary)
        }

        if (hasZonePermission(actorUuid, primary, ZonePermission.BUILD, GuildPermission.ZONE_BUILD, snapshot, now)) {
            return ZoneDecision(true, "authorized_build", primary)
        }
        val flagAllowed = resolveFlag(primary, ZoneFlag.BLOCK_PLACE, snapshot)
        return if (flagAllowed) {
            ZoneDecision(true, "flag_allow", primary)
        } else {
            ZoneDecision(false, "[${primary.displayName}] 구역에서는 블록을 설치할 수 없습니다.", primary)
        }
    }

    /**
     * Evaluates container opening/access, enforcing precise `WITHDRAW_ONLY` and mutual landlord protection
     * during [LeasePhase.EVICTION_GRACE] and [LeasePhase.ACTIVE] exclusive leases (`C-06`, `INV-ZONE-002`, `INV-ZONE-005`),
     * and full looting during genuine `BREACHED` sieges.
     */
    fun evaluateContainerAccess(
        actorUuid: UUID,
        dimensionId: String,
        bx: Int,
        by: Int,
        bz: Int,
        isAdminBypass: Boolean = false,
        now: Instant = Instant.now()
    ): ContainerAccessDecision {
        if (isAdminBypass) return ContainerAccessDecision.AllowFull(null)
        val snapshot = snapshotCache.snapshot()
        val primary = snapshot.primaryZoneAt(dimensionId, bx + 0.5, by + 0.5, bz + 0.5, snapshotCache.currentVirtualMothership())
            ?: return ContainerAccessDecision.AllowFull(null)

        if (isBannedInHierarchy(actorUuid, primary, snapshot, now) != null) {
            return ContainerAccessDecision.Deny("이 구역에서 추방되어 컨테이너에 접근할 수 없습니다.", primary)
        }

        // BREACHED guild zones open containers for raiding/looting during genuine sieges/admin overrides (ADR-016),
        // but NEVER allow DUEL-reasoned states to bypass exclusive tenant EVICTION_GRACE (C-05 defense-in-depth).
        if (isTrueSiegeBreached(primary, snapshot, now) && primary.zoneType.isGuildOwned()) {
            return ContainerAccessDecision.AllowFull(primary)
        }

        // Exclusive lease EVICTION_GRACE check (mutually protects tenant's assets from landlord AND restricts tenant to WITHDRAW_ONLY)
        val exclusiveGrace = findAnyExclusiveGraceLease(primary, snapshot, now)
        if (exclusiveGrace != null) {
            return if (exclusiveGrace.tenantUuid == actorUuid) {
                ContainerAccessDecision.AllowWithdrawOnly(primary, exclusiveGrace.leaseId, exclusiveGrace.graceEndsAt)
            } else {
                ContainerAccessDecision.Deny(
                    "세입자 반출 유예 기간 중에는 임대인/타인이 컨테이너에 접근할 수 없습니다.",
                    primary
                )
            }
        }

        // Audit C-06 / INV-ZONE-005: Active exclusive CABIN_LEASE / DOCK_LEASE excludes landlord & guild from looting tenant chests!
        val exclusiveActive = findAnyExclusiveActiveLease(primary, snapshot, now)
        if (exclusiveActive != null) {
            return if (exclusiveActive.tenantUuid == actorUuid &&
                ZonePermission.hasPermission(exclusiveActive.permissionsMask, ZonePermission.CONTAINER)
            ) {
                ContainerAccessDecision.AllowFull(primary)
            } else {
                ContainerAccessDecision.Deny(
                    "단독 임대 중인 구획의 컨테이너는 임차인만 접근할 수 있습니다.",
                    primary
                )
            }
        }

        // Non-exclusive active lease: tenant gets full access; check normal permissions otherwise
        val activeTenantLease = findActiveLease(primary, actorUuid, ZonePermission.CONTAINER, snapshot, now)
        if (activeTenantLease != null) {
            return ContainerAccessDecision.AllowFull(primary)
        }

        // Also check non-exclusive grace lease for this tenant
        val personalGraceLease = findPersonalGraceLease(primary, actorUuid, ZonePermission.CONTAINER, snapshot, now)
        if (personalGraceLease != null) {
            return ContainerAccessDecision.AllowWithdrawOnly(primary, personalGraceLease.leaseId, personalGraceLease.graceEndsAt)
        }

        if (hasZonePermission(actorUuid, primary, ZonePermission.CONTAINER, GuildPermission.ZONE_CONTAINER, snapshot, now)) {
            return ContainerAccessDecision.AllowFull(primary)
        }

        return if (resolveFlag(primary, ZoneFlag.CONTAINER_ACCESS, snapshot)) {
            ContainerAccessDecision.AllowFull(primary)
        } else {
            ContainerAccessDecision.Deny("[${primary.displayName}] 구역의 컨테이너 접근 권한이 없습니다.", primary)
        }
    }

    fun evaluateInteract(
        actorUuid: UUID,
        dimensionId: String,
        bx: Int,
        by: Int,
        bz: Int,
        isAdminBypass: Boolean = false,
        now: Instant = Instant.now()
    ): ZoneDecision {
        if (isAdminBypass) return ZoneDecision.ALLOWED
        val snapshot = snapshotCache.snapshot()
        val primary = snapshot.primaryZoneAt(dimensionId, bx + 0.5, by + 0.5, bz + 0.5, snapshotCache.currentVirtualMothership())
            ?: return ZoneDecision.ALLOWED

        if (isBannedInHierarchy(actorUuid, primary, snapshot, now) != null) {
            return ZoneDecision(false, "이 구역에서 추방된 상태입니다.", primary)
        }

        if (isTrueSiegeBreached(primary, snapshot, now) && primary.zoneType.isGuildOwned()) {
            return ZoneDecision(true, "breached_interact_allowed", primary)
        }

        // Tenant in EVICTION_GRACE may still open doors/hatches to reach containers and withdraw items
        if (findPersonalGraceLease(primary, actorUuid, ZonePermission.INTERACT, snapshot, now) != null ||
            findPersonalGraceLease(primary, actorUuid, ZonePermission.CONTAINER, snapshot, now) != null
        ) {
            return ZoneDecision(true, "grace_interact_allowed", primary)
        }

        // Audit AUD-12 / INV-ZONE-005: Exclusive ACTIVE/EVICTION_GRACE lease bars landlord/other guild members from interacting inside tenant's unit.
        val exclusiveLease = findAnyExclusiveActiveOrGraceLease(primary, snapshot, now)
        if (exclusiveLease != null && exclusiveLease.tenantUuid != actorUuid) {
            return ZoneDecision(false, "단독 임대 또는 반출 유예 중인 구획은 세입자 외 상호작용이 차단됩니다 (INV-ZONE-005).", primary)
        }

        if (hasZonePermission(actorUuid, primary, ZonePermission.INTERACT, GuildPermission.ZONE_CONTAINER, snapshot, now)) {
            return ZoneDecision(true, "authorized_interact", primary)
        }
        return if (resolveFlag(primary, ZoneFlag.INTERACT, snapshot)) {
            ZoneDecision(true, "flag_allow", primary)
        } else {
            ZoneDecision(false, "[${primary.displayName}] 구역에서 상호작용할 권한이 없습니다.", primary)
        }
    }

    /**
     * Bidirectional safezone PvP, Protoss `SHIELD_ENGAGED` asymmetric bunker defense + lock-in CQB,
     * Social IFF friendly-fire enforcement (`C-10`, `ADR-015`), and non-hostile entity protection
     * (`C-2`, `H-10`, `C-07`, `INV-SOC-002`, `INV-ZONE-001`, `ADR-016`):
     * - Social IFF (`SAME_PARTY`[FF off], `SAME_GUILD_OR_MERC`, `ALLY`): blocked everywhere (wilderness + zones).
     * - `SAFE_HARBOR` / `RESTRICTED`: blocks PvP if EITHER attacker or victim is protected (blocks border camping).
     * - `SHIELD_ENGAGED`:
     *   - Outside -> Inside: blocked with `"shield_absorbed"` so caller deducts live Protoss Shield HP.
     *   - Inside (authorized defender) -> Outside: ALLOWED (asymmetric bunker defense).
     *   - Inside <-> Inside (same shield root, e.g., trapped raiders after reboot): ALLOWED (lock-in CQB).
     *   - Interior environmental/PvE (`attackerUuid == null`): blocked WITHOUT draining own Plasma Shield (`C-07`).
     * - `BREACHED` / `DUEL_COMBAT`: PvP allowed (respecting IFF friendly fire).
     */
    fun evaluateEntityDamage(
        attackerUuid: UUID?,
        victimUuid: UUID?,
        attackerDim: String?,
        attackerX: Double?,
        attackerY: Double?,
        attackerZ: Double?,
        victimDim: String,
        victimX: Double,
        victimY: Double,
        victimZ: Double,
        isVictimPlayer: Boolean,
        isVictimNonHostile: Boolean,
        victimTrespassZoneId: UUID? = null,
        isAdminBypass: Boolean = false,
        now: Instant = Instant.now()
    ): ZoneDecision {
        if (isAdminBypass) return ZoneDecision.ALLOWED
        if (attackerUuid != null && victimUuid != null && attackerUuid == victimUuid) {
            return ZoneDecision(true, "self_damage")
        }

        val snapshot = snapshotCache.snapshot()
        val virtualFallback = snapshotCache.currentVirtualMothership()
        val victimPrimary = snapshot.primaryZoneAt(victimDim, victimX, victimY, victimZ, virtualFallback)
        val attackerPrimary = if (attackerDim != null && attackerX != null && attackerY != null && attackerZ != null) {
            snapshot.primaryZoneAt(attackerDim, attackerX, attackerY, attackerZ, virtualFallback)
        } else {
            null
        }

        // Audit C-10 / INV-SOC-002: Enforce deterministic Social IFF friendly-fire protection across wilderness & all zones!
        if (isVictimPlayer && attackerUuid != null && victimUuid != null) {
            val iff = iffResolver.resolve(attackerUuid, victimUuid, IffContext.COMBAT_DAMAGE, now)
            if (iff.friendlyFireBlocked) {
                return ZoneDecision(false, "아군(${iff.relation.name})에게는 피해를 줄 수 없습니다.", victimPrimary)
            }
        }

        val victimRootId = victimPrimary?.let { rootZoneIdOf(it, snapshot) }
        val attackerRootId = attackerPrimary?.let { rootZoneIdOf(it, snapshot) }
        val sameShieldDome = victimRootId != null && victimRootId == attackerRootId

        // 1. Non-hostile entity protection (villagers, pets, iron golems, armor stands, item frames — H-10, AUD-12)
        if (!isVictimPlayer && isVictimNonHostile && victimPrimary != null) {
            val state = effectiveOperationalState(victimPrimary, snapshot, now)
            val exclusiveLease = findAnyExclusiveActiveOrGraceLease(victimPrimary, snapshot, now)
            val protectNonHostile = resolveFlag(victimPrimary, ZoneFlag.NON_HOSTILE_ENTITY_PROTECT, snapshot) ||
                exclusiveLease != null
            if (protectNonHostile && !isTrueSiegeBreached(victimPrimary, snapshot, now)) {
                val blockedByExclusiveLease = exclusiveLease != null && exclusiveLease.tenantUuid != attackerUuid
                val allowedByOwner = !blockedByExclusiveLease && attackerUuid != null &&
                    hasZonePermission(attackerUuid, victimPrimary, ZonePermission.BUILD, GuildPermission.ZONE_BUILD, snapshot, now)
                if (!allowedByOwner) {
                    // Audit C-07: Never drain own Plasma Shield from environmental/non-player damage (attackerUuid == null)
                    val reason = if (state == ZoneOperationalState.SHIELD_ENGAGED && !sameShieldDome && attackerUuid != null) {
                        "shield_absorbed"
                    } else if (blockedByExclusiveLease) {
                        "단독 임대 또는 반출 유예 중인 구획의 비적대 엔티티는 세입자 외 공격이 차단됩니다 (INV-ZONE-005)."
                    } else {
                        "[${victimPrimary.displayName}] 구역의 비적대 엔티티는 보호됩니다."
                    }
                    return ZoneDecision(false, reason, victimPrimary)
                }
            }
        }

        // 2. Player-vs-Player evaluation (bidirectional safezone + SHIELD_ENGAGED asymmetric bunker & lock-in CQB)
        // Check attacker-side safezone denial BEFORE returning "shield_absorbed" so invulnerable SAFE_HARBOR
        // attackers cannot drain SHIELD_ENGAGED shields (#11).
        if (isVictimPlayer && attackerUuid != null) {
            if (attackerPrimary != null) {
                val attackerState = effectiveOperationalState(attackerPrimary, snapshot, now)
                if (attackerState == ZoneOperationalState.SHIELD_ENGAGED) {
                    if (!sameShieldDome) {
                        // Asymmetric bunker defense: authorized defenders inside SHIELD_ENGAGED may fire outward!
                        val isAuthorizedDefender = hasZonePermission(attackerUuid, attackerPrimary, ZonePermission.ENTRY, null, snapshot, now)
                        if (!isAuthorizedDefender) {
                            return ZoneDecision(false, "[${attackerPrimary.displayName}] 방어막 내부의 비인가 침입자는 외부로 사격할 수 없습니다.", attackerPrimary)
                        }
                    }
                } else if (!isPvpAllowedInZone(attackerPrimary, attackerUuid, victimTrespassZoneId, snapshot, now)) {
                    return ZoneDecision(false, "[${attackerPrimary.displayName}] 안전구역 경계 안에서 외부로 공격할 수 없습니다.", attackerPrimary)
                }
            }

            if (victimPrimary != null) {
                val victimState = effectiveOperationalState(victimPrimary, snapshot, now)
                if (victimState == ZoneOperationalState.SHIELD_ENGAGED) {
                    // Inside <-> Inside within same shield dome: CQB continues uninterrupted (e.g., trapped raiders after shield reboot!)
                    if (!sameShieldDome) {
                        // Outside -> Inside absorbed by active Protoss Plasma Shield!
                        return ZoneDecision(false, "shield_absorbed", victimPrimary)
                    }
                } else if (!isPvpAllowedInZone(victimPrimary, attackerUuid, victimTrespassZoneId, snapshot, now)) {
                    return ZoneDecision(false, "[${victimPrimary.displayName}] 안전구역 내에서는 PvP 공격이 차단됩니다.", victimPrimary)
                }
            }
        } else if (isVictimPlayer && attackerUuid == null) {
            // Audit C-07: PvE / mob / environmental attacker damaging a player inside safezone MUST NEVER emit "shield_absorbed"
            // (prevents 20-TPS lava self-drain, defender fall drain, and /kill one-shot shield collapse).
            if (victimPrimary != null) {
                val state = effectiveOperationalState(victimPrimary, snapshot, now)
                if (state != ZoneOperationalState.BREACHED && !resolveFlag(victimPrimary, ZoneFlag.PVE_DAMAGE, snapshot)) {
                    return ZoneDecision(false, "[${victimPrimary.displayName}] 안전구역 내에서는 PvE 피해가 차단됩니다.", victimPrimary)
                }
            }
        }

        return ZoneDecision.ALLOWED
    }

    /**
     * Checkpoint & border entry evaluation (`ADR-016`, `INV-ZONE-001`):
     * - PvP combat-tagged players cannot FLEE across the border into a PvP-protected safezone (never evicts players already inside!).
     * - Banned players are blocked at the border.
     * - `SHIELD_ENGAGED`: blocks unauthorized enemies crossing FROM outside, while allowing enemies already caught
     *   inside (e.g., after mid-combat shield reboot) to stay inside for CQB.
     * - `RESTRICTED` / `ENTRY=DENY`: requires guild membership, ACL `ENTRY`, active/grace lease, OR active/grace lease on a child subzone.
     */
    fun evaluateEntry(
        playerUuid: UUID,
        dimensionId: String,
        x: Double,
        y: Double,
        z: Double,
        isPvpCombatTagged: Boolean,
        isAdminBypass: Boolean = false,
        now: Instant = Instant.now(),
        wasAlreadyInsideZoneId: UUID? = null
    ): EntryDecision {
        val snapshot = snapshotCache.snapshot()
        val primary = snapshot.primaryZoneAt(dimensionId, x, y, z, snapshotCache.currentVirtualMothership())
            ?: return EntryDecision.Allow(null)

        if (isAdminBypass) return EntryDecision.Allow(primary)

        val alreadyInsideSameDome = wasAlreadyInsideZoneId != null &&
            (wasAlreadyInsideZoneId == primary.zoneId ||
                (snapshot.zonesById[wasAlreadyInsideZoneId]?.let { rootZoneIdOf(it, snapshot) } == rootZoneIdOf(primary, snapshot)))

        // 1. Explicit zone ban (Mothership exile / guild ban)
        val ban = isBannedInHierarchy(playerUuid, primary, snapshot, now)
        if (ban != null) {
            return EntryDecision.DenyBanned(primary, ban.reason.ifBlank { "출입이 금지된 구역입니다." })
        }

        val state = effectiveOperationalState(primary, snapshot, now)

        // 2. PvP combat-tag safezone flee prevention (border entry ONLY — never evicts defenders or players already inside!)
        if (isPvpCombatTagged &&
            !alreadyInsideSameDome &&
            state != ZoneOperationalState.BREACHED &&
            state != ZoneOperationalState.DUEL_COMBAT &&
            state != ZoneOperationalState.SHIELD_ENGAGED
        ) {
            if (!resolveFlag(primary, ZoneFlag.PVP_DAMAGE, snapshot)) {
                return EntryDecision.DenyCombatTag(primary)
            }
        }

        // 3. BREACHED guild zones allow attacker entry
        if (state == ZoneOperationalState.BREACHED && primary.zoneType.isGuildOwned()) {
            return EntryDecision.Allow(primary)
        }

        // 4. SHIELD_ENGAGED Protoss plasma barrier:
        //    - Unauthorized enemies attempting to cross FROM outside are blocked at the dome.
        //    - Enemies already inside when the shield rebooted remain inside for lock-in CQB!
        if (state == ZoneOperationalState.SHIELD_ENGAGED) {
            val authorized = hasZonePermission(playerUuid, primary, ZonePermission.ENTRY, null, snapshot, now) ||
                findPersonalGraceLease(primary, playerUuid, ZonePermission.ENTRY, snapshot, now) != null ||
                findPersonalGraceLease(primary, playerUuid, ZonePermission.CONTAINER, snapshot, now) != null ||
                hasActiveOrGraceChildLease(primary, playerUuid, snapshot, now)
            if (!authorized && !alreadyInsideSameDome) {
                return EntryDecision.DenyUnauthorized(primary)
            }
            return EntryDecision.Allow(primary)
        }

        // 5. Entry authorization check (RESTRICTED state or ENTRY=DENY flag)
        val entryRestricted = (state == ZoneOperationalState.RESTRICTED) || !resolveFlag(primary, ZoneFlag.ENTRY, snapshot)
        if (entryRestricted) {
            val authorized = hasZonePermission(playerUuid, primary, ZonePermission.ENTRY, null, snapshot, now) ||
                findPersonalGraceLease(primary, playerUuid, ZonePermission.ENTRY, snapshot, now) != null ||
                findPersonalGraceLease(primary, playerUuid, ZonePermission.CONTAINER, snapshot, now) != null ||
                hasActiveOrGraceChildLease(primary, playerUuid, snapshot, now)
            if (!authorized) {
                return EntryDecision.DenyUnauthorized(primary)
            }
        }

        return EntryDecision.Allow(primary)
    }

    /**
     * Evaluates Suit & Armory operational policies at a position (`ADR-016` Graceful Disarm + `ARMORY_STATION`).
     */
    fun evaluateSuitPolicy(
        playerUuid: UUID,
        dimensionId: String,
        x: Double,
        y: Double,
        z: Double,
        isAdminBypass: Boolean = false,
        now: Instant = Instant.now()
    ): SuitZonePolicy {
        val snapshot = snapshotCache.snapshot()
        val primary = snapshot.primaryZoneAt(dimensionId, x, y, z, snapshotCache.currentVirtualMothership())
        return evaluateSuitPolicyForZone(playerUuid, primary, snapshot, isAdminBypass, now)
    }

    /**
     * Evaluates Suit & Armory policies directly for an already-resolved [primary] zone (`O-08`),
     * avoiding a second chunk-index + geometry lookup during the 2-tick player checkpoint loop.
     */
    fun evaluateSuitPolicyForZone(
        playerUuid: UUID,
        primary: ZoneRecord?,
        snapshot: ZoneSnapshot = snapshotCache.snapshot(),
        isAdminBypass: Boolean = false,
        now: Instant = Instant.now()
    ): SuitZonePolicy {
        if (primary == null) {
            return WILDERNESS_SUIT_POLICY
        }

        if (isAdminBypass) {
            return SuitZonePolicy(
                flightAllowed = true,
                combatModeAllowed = true,
                armoryStationAllowed = true,
                primaryZone = primary
            )
        }

        val state = effectiveOperationalState(primary, snapshot, now)
        val combatBypass = hasZonePermission(playerUuid, primary, ZonePermission.COMBAT_BYPASS, null, snapshot, now)
        val flightAllowed = resolveFlag(primary, ZoneFlag.SUIT_FLIGHT, snapshot)
        val combatModeAllowed = state == ZoneOperationalState.BREACHED ||
            state == ZoneOperationalState.SHIELD_ENGAGED ||
            state == ZoneOperationalState.DUEL_COMBAT ||
            combatBypass ||
            resolveFlag(primary, ZoneFlag.SUIT_COMBAT_MODE, snapshot)
        val armoryStationAllowed = resolveFlag(primary, ZoneFlag.ARMORY_STATION, snapshot) ||
            hasZonePermission(playerUuid, primary, ZonePermission.ARMORY, GuildPermission.ZONE_BUILD, snapshot, now)

        return SuitZonePolicy(
            flightAllowed = flightAllowed,
            combatModeAllowed = combatModeAllowed,
            armoryStationAllowed = armoryStationAllowed,
            primaryZone = primary
        )
    }

    /**
     * Evaluates cross-boundary physical interactions (pistons, fluids, fire, explosions, hoppers, projectiles,
     * teleports, dispensers) (`C-2`, `H-10`, `C-06`, `C-11`, `H-18`, `INV-ZONE-001`, `INV-ZONE-005`).
     */
    fun evaluateBoundaryCross(
        dimensionId: String,
        fromX: Double,
        fromY: Double,
        fromZ: Double,
        toX: Double,
        toY: Double,
        toZ: Double,
        kind: BoundaryActionKind,
        now: Instant = Instant.now()
    ): ZoneDecision {
        val snapshot = snapshotCache.snapshot()
        val virtualFallback = snapshotCache.currentVirtualMothership()
        val fromPrimary = snapshot.primaryZoneAt(dimensionId, fromX, fromY, fromZ, virtualFallback)
        val toPrimary = snapshot.primaryZoneAt(dimensionId, toX, toY, toZ, virtualFallback)

        if (toPrimary == null && fromPrimary == null) return ZoneDecision(true)
        val crossesDifferentZones = fromPrimary?.zoneId != toPrimary?.zoneId
        val sameDome = fromPrimary != null && toPrimary != null &&
            rootZoneIdOf(fromPrimary, snapshot) == rootZoneIdOf(toPrimary, snapshot)

        // Audit C-06 / C-11: Active or EVICTION_GRACE exclusive leases (CABIN_LEASE / DOCK_LEASE) are immune to
        // environmental/mechanical rugpull (explosions, same-zone pistons, dispensers, fire, fluid, hoppers) unless truly siege-BREACHED.
        val toHasProtectedExclusiveLease = toPrimary != null &&
            !isTrueSiegeBreached(toPrimary, snapshot, now) &&
            findAnyExclusiveActiveOrGraceLease(toPrimary, snapshot, now) != null
        val fromHasProtectedExclusiveLease = fromPrimary != null &&
            !isTrueSiegeBreached(fromPrimary, snapshot, now) &&
            findAnyExclusiveActiveOrGraceLease(fromPrimary, snapshot, now) != null

        return when (kind) {
            BoundaryActionKind.PISTON -> {
                if (toHasProtectedExclusiveLease) {
                    ZoneDecision(false, "단독 임대 또는 반출 유예 중인 구획에서는 피스톤 작동이 차단됩니다.", toPrimary)
                } else if (fromHasProtectedExclusiveLease) {
                    ZoneDecision(false, "단독 임대 또는 반출 유예 중인 구획에서는 피스톤 작동이 차단됩니다.", fromPrimary)
                } else if (toPrimary != null && !resolveFlag(toPrimary, ZoneFlag.PISTON_CROSS_BOUNDARY, snapshot) && crossesDifferentZones) {
                    ZoneDecision(false, "구역 경계를 넘는 피스톤 작동이 차단됩니다.", toPrimary)
                } else if (fromPrimary != null && !resolveFlag(fromPrimary, ZoneFlag.PISTON_CROSS_BOUNDARY, snapshot) && crossesDifferentZones) {
                    ZoneDecision(false, "구역 경계를 넘는 피스톤 작동이 차단됩니다.", fromPrimary)
                } else {
                    ZoneDecision(true)
                }
            }
            BoundaryActionKind.DISPENSER -> {
                if (toHasProtectedExclusiveLease || fromHasProtectedExclusiveLease) {
                    ZoneDecision(false, "단독 임대 또는 반출 유예 중인 구획에서는 디스펜서/공급기 작동이 차단됩니다.", toPrimary ?: fromPrimary)
                } else if (toPrimary != null && crossesDifferentZones &&
                    (!resolveFlag(toPrimary, ZoneFlag.BLOCK_PLACE, snapshot) || !resolveFlag(toPrimary, ZoneFlag.PISTON_CROSS_BOUNDARY, snapshot))
                ) {
                    ZoneDecision(false, "구역 경계로의 디스펜서 발사가 차단됩니다.", toPrimary)
                } else {
                    ZoneDecision(true)
                }
            }
            BoundaryActionKind.FLUID_FLOW -> {
                if (toHasProtectedExclusiveLease) {
                    ZoneDecision(false, "단독 임대 또는 반출 유예 중인 구획으로의 유체 유입이 차단됩니다.", toPrimary)
                } else if (toPrimary != null && crossesDifferentZones && !resolveFlag(toPrimary, ZoneFlag.FLUID_FLOW, snapshot)) {
                    ZoneDecision(false, "구역 경계로의 유체 유입이 차단됩니다.", toPrimary)
                } else {
                    ZoneDecision(true)
                }
            }
            BoundaryActionKind.FIRE_SPREAD -> {
                if (toHasProtectedExclusiveLease) {
                    ZoneDecision(false, "단독 임대 또는 반출 유예 중인 구획에서는 화재 확산이 차단됩니다.", toPrimary)
                } else if (toPrimary != null && !resolveFlag(toPrimary, ZoneFlag.FIRE_SPREAD, snapshot)) {
                    ZoneDecision(false, "구역 내 화재 확산이 차단됩니다.", toPrimary)
                } else {
                    ZoneDecision(true)
                }
            }
            BoundaryActionKind.EXPLOSION_BLOCK -> {
                if (toHasProtectedExclusiveLease) {
                    val target = checkNotNull(toPrimary)
                    val state = effectiveOperationalState(target, snapshot, now)
                    val reason = if (state == ZoneOperationalState.SHIELD_ENGAGED && !sameDome) {
                        "shield_absorbed"
                    } else {
                        "단독 임대 또는 반출 유예 중인 구획에서는 폭발 블록 피해가 차단됩니다."
                    }
                    ZoneDecision(false, reason, target)
                } else if (toPrimary != null && !resolveFlag(toPrimary, ZoneFlag.EXPLOSION_BLOCK_DAMAGE, snapshot)) {
                    val state = effectiveOperationalState(toPrimary, snapshot, now)
                    // Audit H-18: Only exterior explosions (!sameDome) drain the Protoss Plasma Shield!
                    val reason = if (state == ZoneOperationalState.SHIELD_ENGAGED && !sameDome) {
                        "shield_absorbed"
                    } else {
                        "구역 내 폭발 블록 피해가 차단됩니다."
                    }
                    ZoneDecision(false, reason, toPrimary)
                } else {
                    ZoneDecision(true)
                }
            }
            BoundaryActionKind.EXPLOSION_ENTITY -> {
                if (toHasProtectedExclusiveLease) {
                    val target = checkNotNull(toPrimary)
                    val state = effectiveOperationalState(target, snapshot, now)
                    val reason = if (state == ZoneOperationalState.SHIELD_ENGAGED && !sameDome) {
                        "shield_absorbed"
                    } else {
                        "단독 임대 또는 반출 유예 중인 구획에서는 폭발 엔티티 피해가 차단됩니다."
                    }
                    ZoneDecision(false, reason, target)
                } else if (toPrimary != null && !resolveFlag(toPrimary, ZoneFlag.EXPLOSION_ENTITY_DAMAGE, snapshot)) {
                    val state = effectiveOperationalState(toPrimary, snapshot, now)
                    // Audit H-18: Only exterior explosions (!sameDome) drain the Protoss Plasma Shield!
                    val reason = if (state == ZoneOperationalState.SHIELD_ENGAGED && !sameDome) {
                        "shield_absorbed"
                    } else {
                        "구역 내 폭발 엔티티 피해가 차단됩니다."
                    }
                    ZoneDecision(false, reason, toPrimary)
                } else {
                    ZoneDecision(true)
                }
            }
            BoundaryActionKind.HOPPER_TRANSFER -> {
                // Block cross-zone hopper siphoning/injection AND any hopper touching a zone with an ACTIVE or EVICTION_GRACE exclusive lease!
                if (toHasProtectedExclusiveLease) {
                    return ZoneDecision(false, "단독 임대 또는 반출 유예 중인 구획의 컨테이너 호퍼 이동이 차단됩니다.", toPrimary)
                }
                if (fromHasProtectedExclusiveLease) {
                    return ZoneDecision(false, "단독 임대 또는 반출 유예 중인 구획의 컨테이너 호퍼 추출이 차단됩니다.", fromPrimary)
                }
                if (crossesDifferentZones) {
                    if (fromPrimary != null && !resolveFlag(fromPrimary, ZoneFlag.CONTAINER_ACCESS, snapshot)) {
                        return ZoneDecision(false, "구역 경계를 넘는 호퍼 추출이 차단됩니다.", fromPrimary)
                    }
                    if (toPrimary != null && !resolveFlag(toPrimary, ZoneFlag.CONTAINER_ACCESS, snapshot)) {
                        return ZoneDecision(false, "구역 경계를 넘는 호퍼 투입이 차단됩니다.", toPrimary)
                    }
                }
                ZoneDecision(true)
            }
            BoundaryActionKind.PROJECTILE_ENTRY -> {
                if (toPrimary != null && !resolveFlag(toPrimary, ZoneFlag.PROJECTILE_ENTRY, snapshot)) {
                    val state = effectiveOperationalState(toPrimary, snapshot, now)
                    if (state == ZoneOperationalState.SHIELD_ENGAGED) {
                        if (!sameDome) {
                            return ZoneDecision(false, "shield_absorbed", toPrimary)
                        }
                    } else if (state != ZoneOperationalState.BREACHED && state != ZoneOperationalState.DUEL_COMBAT) {
                        return ZoneDecision(false, "안전구역으로의 투사체 진입이 차단됩니다.", toPrimary)
                    }
                }
                if (fromPrimary != null && crossesDifferentZones && !resolveFlag(fromPrimary, ZoneFlag.PROJECTILE_ENTRY, snapshot)) {
                    val state = effectiveOperationalState(fromPrimary, snapshot, now)
                    if (state != ZoneOperationalState.BREACHED &&
                        state != ZoneOperationalState.DUEL_COMBAT &&
                        state != ZoneOperationalState.SHIELD_ENGAGED
                    ) {
                        return ZoneDecision(false, "안전구역에서 외부로의 투사체 발사가 차단됩니다.", fromPrimary)
                    }
                }
                ZoneDecision(true)
            }
            BoundaryActionKind.CHORUS_PEARL_TELEPORT -> {
                if (toPrimary != null && !resolveFlag(toPrimary, ZoneFlag.CHORUS_PEARL_TELEPORT, snapshot)) {
                    return ZoneDecision(false, "이 구역으로는 엔더진주/후렴과 텔레포트가 차단됩니다.", toPrimary)
                }
                ZoneDecision(true)
            }
        }
    }

    fun isFriendlyToShieldRoot(
        actorUuid: UUID,
        targetZone: ZoneRecord,
        now: Instant = Instant.now()
    ): Boolean = isFriendlyToShieldRoot(actorUuid, targetZone, snapshotCache.snapshot(), now)

    private fun isFriendlyToShieldRoot(
        actorUuid: UUID,
        targetZone: ZoneRecord,
        snapshot: ZoneSnapshot,
        now: Instant
    ): Boolean {
        val rootId = rootZoneIdOf(targetZone, snapshot)
        val root = snapshot.zonesById[rootId] ?: targetZone
        if (root.ownerUserUuid == actorUuid) return true
        val ownerGuildId = root.ownerGuildId ?: targetZone.ownerGuildId ?: return false
        return iffResolver.isFriendlyToGuild(actorUuid, ownerGuildId, now)
    }

    fun isZoneProtectedAgainstTeleport(
        playerUuid: UUID,
        dimensionId: String,
        toX: Double,
        toY: Double,
        toZ: Double,
        isPvpCombatTagged: Boolean,
        isAdminBypass: Boolean = false,
        now: Instant = Instant.now()
    ): ZoneDecision {
        if (isAdminBypass) return ZoneDecision(true)
        // Teleports always evaluate as fresh exterior border entries (wasAlreadyInsideZoneId = null)
        val entry = evaluateEntry(playerUuid, dimensionId, toX, toY, toZ, isPvpCombatTagged, false, now, wasAlreadyInsideZoneId = null)
        when (entry) {
            is EntryDecision.DenyCombatTag -> return ZoneDecision(false, "전투 태그 활성 중에는 안전구역으로 텔레포트할 수 없습니다.", entry.zone)
            is EntryDecision.DenyBanned -> return ZoneDecision(false, entry.reason, entry.zone)
            is EntryDecision.DenyUnauthorized -> return ZoneDecision(false, "출입 권한이 없는 구역으로 텔레포트할 수 없습니다.", entry.zone)
            is EntryDecision.Allow -> Unit
        }
        val boundary = evaluateBoundaryCross(
            dimensionId, toX, toY, toZ, toX, toY, toZ, BoundaryActionKind.CHORUS_PEARL_TELEPORT, now
        )
        if (!boundary.allowed) {
            val primary = boundary.zone
            val hasBypass = primary != null &&
                hasZonePermission(playerUuid, primary, ZonePermission.ENTRY, GuildPermission.ZONE_BUILD, snapshotCache.snapshot(), now)
            if (!hasBypass) return boundary
        }
        return ZoneDecision(true)
    }

    /**
     * Evaluates `ZoneFlag.ITEM_PICKUP_DROP` at `(x, y, z)` (`M-15`, `AUD-12`).
     */
    fun evaluateItemPickupDrop(
        actorUuid: UUID,
        dimensionId: String,
        x: Double,
        y: Double,
        z: Double,
        isAdminBypass: Boolean = false,
        now: Instant = Instant.now()
    ): ZoneDecision {
        if (isAdminBypass) return ZoneDecision(true)
        val snapshot = snapshotCache.snapshot()
        val primary = snapshot.primaryZoneAt(dimensionId, x, y, z, snapshotCache.currentVirtualMothership())
            ?: return ZoneDecision(true)

        if (isBannedInHierarchy(actorUuid, primary, snapshot, now) != null) {
            return ZoneDecision(false, "이 구역에서 추방된 상태입니다.", primary)
        }
        if (isTrueSiegeBreached(primary, snapshot, now) && primary.zoneType.isGuildOwned()) {
            return ZoneDecision(true, "breached_item_pickup_drop_allowed", primary)
        }
        if (findPersonalGraceLease(primary, actorUuid, ZonePermission.CONTAINER, snapshot, now) != null ||
            findPersonalGraceLease(primary, actorUuid, ZonePermission.INTERACT, snapshot, now) != null
        ) {
            return ZoneDecision(true, "grace_item_pickup_drop_allowed", primary)
        }
        val exclusiveLease = findAnyExclusiveActiveOrGraceLease(primary, snapshot, now)
        if (exclusiveLease != null && exclusiveLease.tenantUuid != actorUuid) {
            return ZoneDecision(false, "단독 임대 또는 반출 유예 중인 구획은 세입자 외 아이템 줍기/버리기가 차단됩니다 (INV-ZONE-005).", primary)
        }
        if (hasZonePermission(actorUuid, primary, ZonePermission.INTERACT, GuildPermission.ZONE_CONTAINER, snapshot, now) ||
            hasZonePermission(actorUuid, primary, ZonePermission.BUILD, GuildPermission.ZONE_BUILD, snapshot, now)
        ) {
            return ZoneDecision(true, "authorized_item_pickup_drop", primary)
        }
        return if (resolveFlag(primary, ZoneFlag.ITEM_PICKUP_DROP, snapshot)) {
            ZoneDecision(true, "flag_allow", primary)
        } else {
            ZoneDecision(false, "[${primary.displayName}] 구역에서는 아이템 줍기/버리기가 제한됩니다.", primary)
        }
    }

    /**
     * Guards autonomous environmental/mob block modification such as Wither block breaking or FallingBlock landing (`M-15`, `AUD-15`).
     */
    fun evaluateEnvironmentBlockModify(
        dimensionId: String,
        x: Double,
        y: Double,
        z: Double,
        now: Instant = Instant.now()
    ): ZoneDecision {
        val snapshot = snapshotCache.snapshot()
        val primary = snapshot.primaryZoneAt(dimensionId, x, y, z, snapshotCache.currentVirtualMothership())
            ?: return ZoneDecision(true)

        // Audit AUD-15 / ADR-016 Hull Preservation: only guild MODULE_BAY subzones permit env/mob block destruction during genuine siege BREACHED.
        if (isTrueSiegeBreached(primary, snapshot, now) &&
            primary.zoneType.isGuildOwned() &&
            primary.subzoneRole == SubzoneRole.MODULE_BAY
        ) {
            return ZoneDecision(true, "breached_module_bay_env_modify_allowed", primary)
        }
        if (findAnyExclusiveActiveOrGraceLease(primary, snapshot, now) != null) {
            return ZoneDecision(false, "단독 임대 또는 반출 유예 중인 구획에서는 환경/몹 블록 변형이 차단됩니다.", primary)
        }
        if (!resolveFlag(primary, ZoneFlag.BLOCK_BREAK, snapshot) ||
            !resolveFlag(primary, ZoneFlag.BLOCK_PLACE, snapshot)
        ) {
            return ZoneDecision(false, "[${primary.displayName}] 구역에서는 환경/몹 블록 변형이 차단됩니다.", primary)
        }
        return ZoneDecision(true)
    }

    /**
     * Evaluates all 8 AABB corners + center of a `MinecartHopper`'s suck region so rail-mounted or boundary-straddling
     * hopper minecarts cannot siphon items from protected zones or active/grace exclusive leases (`H-15`).
     */
    fun evaluateHopperMinecartSuck(
        dimensionId: String,
        minX: Double,
        minY: Double,
        minZ: Double,
        maxX: Double,
        maxY: Double,
        maxZ: Double,
        hopperX: Double,
        hopperY: Double,
        hopperZ: Double,
        now: Instant = Instant.now()
    ): ZoneDecision {
        val snapshot = snapshotCache.snapshot()
        val virtualFallback = snapshotCache.currentVirtualMothership()
        val toPrimary = snapshot.primaryZoneAt(dimensionId, hopperX, hopperY, hopperZ, virtualFallback)
        if (toPrimary != null) {
            if (!isTrueSiegeBreached(toPrimary, snapshot, now) &&
                findAnyExclusiveActiveOrGraceLease(toPrimary, snapshot, now) != null
            ) {
                return ZoneDecision(false, "단독 임대 또는 반출 유예 중인 구획의 컨테이너 호퍼 이동이 차단됩니다.", toPrimary)
            }
        }
        val toDeniesContainer = toPrimary != null && !resolveFlag(toPrimary, ZoneFlag.CONTAINER_ACCESS, snapshot)
        val toZoneId = toPrimary?.zoneId

        val xs = doubleArrayOf(minX, (minX + maxX) * 0.5, maxX)
        val ys = doubleArrayOf(minY, maxY)
        val zs = doubleArrayOf(minZ, (minZ + maxZ) * 0.5, maxZ)

        for (px in xs) {
            for (py in ys) {
                for (pz in zs) {
                    val primary = snapshot.primaryZoneAt(dimensionId, px, py, pz, virtualFallback)
                    if (primary != null) {
                        if (!isTrueSiegeBreached(primary, snapshot, now)) {
                            if (findAnyExclusiveActiveOrGraceLease(primary, snapshot, now) != null) {
                                return ZoneDecision(false, "단독 임대 또는 반출 유예 중인 구획의 호퍼 마인카트 추출이 차단됩니다.", primary)
                            }
                            if (!resolveFlag(primary, ZoneFlag.CONTAINER_ACCESS, snapshot)) {
                                return ZoneDecision(false, "보호 구역의 호퍼 마인카트 추출이 차단됩니다.", primary)
                            }
                        } else if (primary.zoneId != toZoneId && !resolveFlag(primary, ZoneFlag.CONTAINER_ACCESS, snapshot)) {
                            return ZoneDecision(false, "구역 경계를 넘는 호퍼 추출이 차단됩니다.", primary)
                        }
                    }
                    if (toDeniesContainer && primary?.zoneId != toZoneId) {
                        return ZoneDecision(false, "구역 경계를 넘는 호퍼 투입이 차단됩니다.", toPrimary)
                    }
                }
            }
        }
        return ZoneDecision(true)
    }

    // -------------------------------------------------------------------------
    // Internal Authorization & Inheritance Helpers
    // -------------------------------------------------------------------------

    private fun rootZoneIdOf(zone: ZoneRecord, snapshot: ZoneSnapshot): UUID {
        var cur = zone
        val firstParentId = cur.parentZoneId ?: return cur.zoneId
        var parent = snapshot.zonesById[firstParentId] ?: return cur.zoneId
        if (parent.zoneId == cur.zoneId) return cur.zoneId
        cur = parent
        if (cur.parentZoneId == null) return cur.zoneId

        val visited = HashSet<UUID>(4)
        visited.add(zone.zoneId)
        visited.add(cur.zoneId)
        while (cur.parentZoneId != null) {
            parent = snapshot.zonesById[cur.parentZoneId] ?: break
            if (!visited.add(parent.zoneId)) break
            cur = parent
        }
        return cur.zoneId
    }

    private fun isPvpAllowedInZone(
        zone: ZoneRecord,
        attackerUuid: UUID,
        victimTrespassZoneId: UUID?,
        snapshot: ZoneSnapshot,
        now: Instant
    ): Boolean {
        val state = effectiveOperationalState(zone, snapshot, now)
        if (state == ZoneOperationalState.BREACHED || state == ZoneOperationalState.DUEL_COMBAT) {
            return true
        }
        if (victimTrespassZoneId != null &&
            victimTrespassZoneId == zone.zoneId &&
            zone.trespassPolicy == TrespassPolicy.MARK_TRESPASSER
        ) {
            // Zone defenders may engage marked trespassers inside the exact zone they are trespassing in
            if (hasZonePermission(attackerUuid, zone, ZonePermission.ENTRY, null, snapshot, now)) {
                return true
            }
        }
        return resolveFlag(zone, ZoneFlag.PVP_DAMAGE, snapshot)
    }

    internal fun isBannedInHierarchy(
        userUuid: UUID,
        zone: ZoneRecord,
        snapshot: ZoneSnapshot,
        now: Instant
    ): ZoneBanRecord? {
        if (snapshot.bansByZoneAndUser.isEmpty()) return null
        var cur: ZoneRecord? = zone
        var visited: HashSet<UUID>? = null
        var steps = 0
        while (cur != null) {
            if (steps >= 2) {
                val set = visited ?: HashSet<UUID>(4).also {
                    it.add(zone.zoneId)
                    zone.parentZoneId?.let { pid -> it.add(pid) }
                    visited = it
                }
                if (!set.add(cur.zoneId)) break
            } else if (steps == 1 && cur.zoneId == zone.zoneId) {
                break
            }
            val ban = snapshot.activeBan(cur.zoneId, userUuid, now)
            if (ban != null) return ban
            val parentId = cur.parentZoneId ?: break
            cur = snapshot.zonesById[parentId]
            steps++
        }
        return null
    }

    private fun findAnyExclusiveGraceLease(zone: ZoneRecord, snapshot: ZoneSnapshot, now: Instant): ZoneLeaseRecord? {
        for (lease in snapshot.leasesForZone(zone.zoneId)) {
            if (lease.leaseType.isExclusiveSubzoneLease() && lease.phaseAt(now) == LeasePhase.EVICTION_GRACE) {
                return lease
            }
        }
        return null
    }

    private fun findAnyExclusiveActiveLease(zone: ZoneRecord, snapshot: ZoneSnapshot, now: Instant): ZoneLeaseRecord? {
        for (lease in snapshot.leasesForZone(zone.zoneId)) {
            if (lease.leaseType.isExclusiveSubzoneLease() && lease.phaseAt(now) == LeasePhase.ACTIVE) {
                return lease
            }
        }
        return null
    }

    private fun findAnyExclusiveActiveOrGraceLease(zone: ZoneRecord, snapshot: ZoneSnapshot, now: Instant): ZoneLeaseRecord? {
        for (lease in snapshot.leasesForZone(zone.zoneId)) {
            if (lease.leaseType.isExclusiveSubzoneLease()) {
                val phase = lease.phaseAt(now)
                if (phase == LeasePhase.ACTIVE || phase == LeasePhase.EVICTION_GRACE) {
                    return lease
                }
            }
        }
        return null
    }

    /**
     * Allows a tenant holding an `ACTIVE` or `EVICTION_GRACE` lease on a child subzone (e.g., CABIN/DOCK)
     * to transit through a `RESTRICTED` parent ship zone to reach their leased space.
     */
    private fun hasActiveOrGraceChildLease(
        parentZone: ZoneRecord,
        userUuid: UUID,
        snapshot: ZoneSnapshot,
        now: Instant
    ): Boolean {
        val children = snapshot.childZoneIdsByParent[parentZone.zoneId] ?: return false
        for (childId in children) {
            for (lease in snapshot.leasesForZone(childId)) {
                if (lease.tenantUuid == userUuid) {
                    val phase = lease.phaseAt(now)
                    if (phase == LeasePhase.ACTIVE || phase == LeasePhase.EVICTION_GRACE) {
                        return true
                    }
                }
            }
        }
        return false
    }

    private fun findActiveLease(
        zone: ZoneRecord,
        userUuid: UUID,
        permission: ZonePermission,
        snapshot: ZoneSnapshot,
        now: Instant
    ): ZoneLeaseRecord? {
        if (snapshot.leasesByZone.isEmpty()) return null
        var cur: ZoneRecord? = zone
        var visited: HashSet<UUID>? = null
        var steps = 0
        while (cur != null) {
            if (steps >= 2) {
                val set = visited ?: HashSet<UUID>(4).also {
                    it.add(zone.zoneId)
                    zone.parentZoneId?.let { pid -> it.add(pid) }
                    visited = it
                }
                if (!set.add(cur.zoneId)) break
            } else if (steps == 1 && cur.zoneId == zone.zoneId) {
                break
            }
            for (lease in snapshot.leasesForZone(cur.zoneId)) {
                if (lease.tenantUuid == userUuid &&
                    lease.phaseAt(now) == LeasePhase.ACTIVE &&
                    ZonePermission.hasPermission(lease.permissionsMask, permission)
                ) {
                    return lease
                }
            }
            val parentId = cur.parentZoneId ?: break
            cur = snapshot.zonesById[parentId]
            steps++
        }
        return null
    }

    private fun findPersonalGraceLease(
        zone: ZoneRecord,
        userUuid: UUID,
        permission: ZonePermission,
        snapshot: ZoneSnapshot,
        now: Instant
    ): ZoneLeaseRecord? {
        if (snapshot.leasesByZone.isEmpty()) return null
        var cur: ZoneRecord? = zone
        var visited: HashSet<UUID>? = null
        var steps = 0
        while (cur != null) {
            if (steps >= 2) {
                val set = visited ?: HashSet<UUID>(4).also {
                    it.add(zone.zoneId)
                    zone.parentZoneId?.let { pid -> it.add(pid) }
                    visited = it
                }
                if (!set.add(cur.zoneId)) break
            } else if (steps == 1 && cur.zoneId == zone.zoneId) {
                break
            }
            for (lease in snapshot.leasesForZone(cur.zoneId)) {
                if (lease.tenantUuid == userUuid &&
                    lease.phaseAt(now) == LeasePhase.EVICTION_GRACE &&
                    ZonePermission.hasPermission(lease.permissionsMask, permission)
                ) {
                    return lease
                }
            }
            val parentId = cur.parentZoneId ?: break
            cur = snapshot.zonesById[parentId]
            steps++
        }
        return null
    }

    /**
     * Checks Active Exclusive Lease > Explicit ACL DENY > Active Non-Exclusive Lease > ACL ALLOW > Guild Ownership/RBAC
     * along the zone hierarchy (`C-06`: landlords cannot use `ACL DENY` to lock out an active paying exclusive tenant).
     * Note: Friends (`IffRelation.FRIEND`) NEVER bypass zone protection (`ADR-014` §3.2).
     */
    fun hasZonePermission(
        actorUuid: UUID,
        zone: ZoneRecord,
        permission: ZonePermission,
        requiredGuildPermission: GuildPermission?,
        snapshot: ZoneSnapshot,
        now: Instant
    ): Boolean {
        // 0. Audit C-06: Active exclusive lease (CABIN_LEASE / DOCK_LEASE) takes precedence over ACL DENY
        //    so a landlord cannot lock an active paying tenant out of their leased cabin/dock.
        val activeLease = findActiveLease(zone, actorUuid, permission, snapshot, now)
        if (activeLease != null && activeLease.leaseType.isExclusiveSubzoneLease()) {
            return true
        }

        // 1. Explicit ACL DENY on zone or ancestors
        if (matchesAcl(actorUuid, zone, permission, AclEffect.DENY, snapshot, now)) {
            return false
        }

        // 2. Active non-exclusive lease (query-time INV-ZONE-002 check)
        if (activeLease != null) {
            return true
        }

        // 3. Explicit ACL ALLOW on zone or ancestors
        if (matchesAcl(actorUuid, zone, permission, AclEffect.ALLOW, snapshot, now)) {
            return true
        }

        // 4. Direct zone user owner
        if (zone.ownerUserUuid == actorUuid) {
            return true
        }

        // 5. Owning guild membership + RBAC (or active mercenary for ENTRY/INTERACT/ARMORY)
        val ownerGuildId = zone.ownerGuildId
        if (ownerGuildId != null) {
            if (requiredGuildPermission == null) {
                if (iffResolver.isInGuildOrActiveMercenary(actorUuid, ownerGuildId, now)) {
                    return true
                }
            } else {
                if (iffResolver.hasGuildPermission(actorUuid, ownerGuildId, requiredGuildPermission)) {
                    return true
                }
                // Active mercenaries may interact/armory/enter but NOT ZONE_MANAGE or arbitrary BUILD unless ACL grants it
                if (permission == ZonePermission.ENTRY || permission == ZonePermission.INTERACT || permission == ZonePermission.ARMORY) {
                    if (iffResolver.isInGuildOrActiveMercenary(actorUuid, ownerGuildId, now)) {
                        return true
                    }
                }
            }
        }

        return false
    }

    private fun matchesAcl(
        actorUuid: UUID,
        zone: ZoneRecord,
        permission: ZonePermission,
        effect: AclEffect,
        snapshot: ZoneSnapshot,
        now: Instant
    ): Boolean {
        if (snapshot.aclsByZone.isEmpty()) return false
        val actorGuildId = iffResolver.guildIdOf(actorUuid)
        val actorParty = iffResolver.partyOf(actorUuid)
        var cur: ZoneRecord? = zone
        var visited: HashSet<UUID>? = null
        var steps = 0
        while (cur != null) {
            if (steps >= 2) {
                val set = visited ?: HashSet<UUID>(4).also {
                    it.add(zone.zoneId)
                    zone.parentZoneId?.let { pid -> it.add(pid) }
                    visited = it
                }
                if (!set.add(cur.zoneId)) break
            } else if (steps == 1 && cur.zoneId == zone.zoneId) {
                break
            }
            val acls = snapshot.aclsByZone[cur.zoneId]
            if (acls != null) {
                for (acl in acls) {
                    if (acl.effect != effect) continue
                    if (!ZonePermission.hasPermission(acl.permissionsMask, permission)) continue
                    val subjectMatched = when (acl.subjectType) {
                        ZoneAclSubjectType.EVERYONE -> true
                        ZoneAclSubjectType.PLAYER -> acl.subjectId == actorUuid
                        ZoneAclSubjectType.GUILD -> acl.subjectId != null &&
                            iffResolver.isInGuildOrActiveMercenary(actorUuid, acl.subjectId, now)
                        ZoneAclSubjectType.GUILD_ROLE -> {
                            acl.subjectId != null && acl.subjectSubId != null &&
                                actorGuildId == acl.subjectId &&
                                matchesGuildRole(actorUuid, acl.subjectId, acl.subjectSubId)
                        }
                        ZoneAclSubjectType.PARTY_OF -> acl.subjectId != null &&
                            actorParty != null && actorParty.members.contains(acl.subjectId)
                        ZoneAclSubjectType.ALLIED_GUILDS -> acl.subjectId != null && actorGuildId != null &&
                            (actorGuildId == acl.subjectId || iffResolver.diplomacyBetween(actorGuildId, acl.subjectId) == DiplomacyStatus.ALLY)
                    }
                    if (subjectMatched) return true
                }
            }
            val parentId = cur.parentZoneId ?: break
            cur = snapshot.zonesById[parentId]
            steps++
        }
        return false
    }

    internal fun isZoneOwner(userUuid: UUID, zone: ZoneRecord): Boolean =
        zone.ownerUserUuid == userUuid ||
            (zone.ownerGuildId != null && iffResolver.hasGuildPermission(userUuid, zone.ownerGuildId, GuildPermission.ZONE_MANAGE))

    private fun matchesGuildRole(actorUuid: UUID, guildId: UUID, roleId: UUID): Boolean =
        iffResolver.hasGuildRole(actorUuid, guildId, roleId)

    companion object {
        private val WILDERNESS_SUIT_POLICY = SuitZonePolicy(
            flightAllowed = true,
            combatModeAllowed = true,
            armoryStationAllowed = false,
            primaryZone = null
        )

        fun defaultFlagForZoneType(zoneType: ZoneType, flag: ZoneFlag): Boolean = when (zoneType) {
            ZoneType.DIMENSION -> when (flag) {
                ZoneFlag.NON_HOSTILE_ENTITY_PROTECT -> false
                ZoneFlag.ARMORY_STATION -> false
                else -> true
            }
            ZoneType.MOTHERSHIP, ZoneType.ADMIN_PUBLIC -> when (flag) {
                ZoneFlag.ENTRY,
                ZoneFlag.INTERACT,
                ZoneFlag.ITEM_PICKUP_DROP,
                ZoneFlag.SUIT_FLIGHT,
                ZoneFlag.ARMORY_STATION -> true
                ZoneFlag.NON_HOSTILE_ENTITY_PROTECT -> true
                ZoneFlag.BLOCK_BREAK,
                ZoneFlag.BLOCK_PLACE,
                ZoneFlag.CONTAINER_ACCESS,
                ZoneFlag.PVP_DAMAGE,
                ZoneFlag.PVE_DAMAGE,
                ZoneFlag.EXPLOSION_BLOCK_DAMAGE,
                ZoneFlag.EXPLOSION_ENTITY_DAMAGE,
                ZoneFlag.FIRE_SPREAD,
                ZoneFlag.FLUID_FLOW,
                ZoneFlag.PISTON_CROSS_BOUNDARY,
                ZoneFlag.PROJECTILE_ENTRY,
                ZoneFlag.CHORUS_PEARL_TELEPORT,
                ZoneFlag.SUIT_COMBAT_MODE -> false
            }
            ZoneType.GUILD_SHIP, ZoneType.GUILD_OUTPOST, ZoneType.GUILD_SUBZONE -> when (flag) {
                ZoneFlag.ENTRY,
                ZoneFlag.ITEM_PICKUP_DROP,
                ZoneFlag.SUIT_FLIGHT,
                ZoneFlag.SUIT_COMBAT_MODE,
                ZoneFlag.ARMORY_STATION -> true
                ZoneFlag.NON_HOSTILE_ENTITY_PROTECT -> true
                ZoneFlag.BLOCK_BREAK,
                ZoneFlag.BLOCK_PLACE,
                ZoneFlag.CONTAINER_ACCESS,
                ZoneFlag.INTERACT,
                ZoneFlag.PVP_DAMAGE,
                ZoneFlag.PVE_DAMAGE,
                ZoneFlag.EXPLOSION_BLOCK_DAMAGE,
                ZoneFlag.EXPLOSION_ENTITY_DAMAGE,
                ZoneFlag.FIRE_SPREAD,
                ZoneFlag.FLUID_FLOW,
                ZoneFlag.PISTON_CROSS_BOUNDARY,
                ZoneFlag.PROJECTILE_ENTRY,
                ZoneFlag.CHORUS_PEARL_TELEPORT -> false
            }
        }
    }
}
