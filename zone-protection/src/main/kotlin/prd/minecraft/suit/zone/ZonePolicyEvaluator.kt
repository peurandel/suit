package prd.minecraft.suit.zone

import prd.minecraft.suit.social.DiplomacyStatus
import prd.minecraft.suit.social.GuildPermission
import prd.minecraft.suit.social.SocialIffResolver
import java.time.Instant
import java.util.UUID

data class ZoneDecision(
    val allowed: Boolean,
    val reason: String = "",
    val zone: ZoneRecord? = null
)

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
    CHORUS_PEARL_TELEPORT
}

/**
 * Pure O(1) lock-free zone policy evaluator (`INV-ZONE-001 ~ 005`, `INV-THR-001`).
 *
 * Reads ONLY from [ZoneSnapshotCache] and [SocialIffResolver] (zero DB I/O on server thread).
 * Enforces:
 * - Hierarchical flag inheritance (`zone -> parent -> ... -> dimension -> type default`)
 * - Hull-preserving siege rules (`DUEL_COMBAT` -> `MODULE_BAY` only; `BREACHED` -> containers/interact/breachables/`MODULE_BAY`, hull preserved)
 * - Exact query-time lease phase evaluation (`ACTIVE` -> `EVICTION_GRACE` [`WITHDRAW_ONLY` + landlord blocked] -> `EXPIRED`)
 * - Bidirectional PvP/projectile defense, non-hostile NPC protection, and Suit policy flags.
 */
class ZonePolicyEvaluator(
    private val snapshotCache: ZoneSnapshotCache,
    private val iffResolver: SocialIffResolver
) {
    fun primaryZoneAt(dimensionId: String, x: Double, y: Double, z: Double): ZoneRecord? =
        snapshotCache.snapshot()
            .zonesAt(dimensionId, x, y, z, snapshotCache.currentVirtualMothership())
            .firstOrNull()

    fun zonesAt(dimensionId: String, x: Double, y: Double, z: Double): List<ZoneRecord> =
        snapshotCache.snapshot()
            .zonesAt(dimensionId, x, y, z, snapshotCache.currentVirtualMothership())

    fun effectiveOperationalState(zone: ZoneRecord, snapshot: ZoneSnapshot, now: Instant): ZoneOperationalState {
        // Check zone's own operational state (expiring states revert to SAFE_HARBOR immediately at query time)
        val ownState = if (zone.stateExpiresAt != null && !now.isBefore(zone.stateExpiresAt)) {
            ZoneOperationalState.SAFE_HARBOR
        } else {
            zone.operationalState
        }

        // Subzones inherit parent's active combat/siege state (BREACHED / DUEL_COMBAT / RESTRICTED)
        val parentId = zone.parentZoneId ?: return ownState
        val parent = snapshot.zonesById[parentId] ?: return ownState
        val parentState = effectiveOperationalState(parent, snapshot, now)
        return when {
            ownState == ZoneOperationalState.BREACHED || parentState == ZoneOperationalState.BREACHED -> ZoneOperationalState.BREACHED
            ownState == ZoneOperationalState.DUEL_COMBAT || parentState == ZoneOperationalState.DUEL_COMBAT -> ZoneOperationalState.DUEL_COMBAT
            ownState == ZoneOperationalState.RESTRICTED || parentState == ZoneOperationalState.RESTRICTED -> ZoneOperationalState.RESTRICTED
            else -> ZoneOperationalState.SAFE_HARBOR
        }
    }

    fun resolveFlag(zone: ZoneRecord, flag: ZoneFlag, snapshot: ZoneSnapshot): Boolean {
        val virtualFallback = snapshotCache.currentVirtualMothership()
        var current: ZoneRecord? = zone
        val visited = HashSet<UUID>()
        while (current != null && visited.add(current.zoneId)) {
            when (snapshot.flagOf(current, flag, virtualFallback)) {
                FlagValue.ALLOW -> return true
                FlagValue.DENY -> return false
                FlagValue.INHERIT -> current = current.parentZoneId?.let { snapshot.zonesById[it] }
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
        now: Instant = Instant.now()
    ): ZoneDecision {
        if (isAdminBypass) return ZoneDecision(true)
        val snapshot = snapshotCache.snapshot()
        val zones = snapshot.zonesAt(dimensionId, bx + 0.5, by + 0.5, bz + 0.5, snapshotCache.currentVirtualMothership())
        val primary = zones.firstOrNull() ?: return ZoneDecision(true)

        if (isBannedInHierarchy(actorUuid, primary, snapshot, now) != null) {
            return ZoneDecision(false, "이 구역에서 추방된 상태입니다.", primary)
        }

        val state = effectiveOperationalState(primary, snapshot, now)

        // Check exclusive EVICTION_GRACE protection: neither tenant nor landlord may destroy blocks in a grace cabin/dock
        val graceLease = findAnyExclusiveGraceLease(primary, snapshot, now)
        if (graceLease != null) {
            return if (graceLease.tenantUuid == actorUuid) {
                ZoneDecision(false, "반출 유예 기간 중에는 블록을 파괴할 수 없습니다. 컨테이너에서 물품만 회수하세요.", primary)
            } else {
                ZoneDecision(false, "세입자 반출 유예 기간 중에는 해당 구획의 블록을 파괴할 수 없습니다.", primary)
            }
        }

        // Siege / Duel hull-preserving rules (ADR-016)
        if (state == ZoneOperationalState.BREACHED && primary.zoneType.isGuildOwned()) {
            if (primary.subzoneRole == SubzoneRole.MODULE_BAY || isBreachableBlock) {
                return ZoneDecision(true, "breached_target_allowed", primary)
            }
            if (!hasZonePermission(actorUuid, primary, ZonePermission.BUILD, GuildPermission.ZONE_BUILD, snapshot, now)) {
                return ZoneDecision(false, "강습(BREACHED) 중에도 함선/거점의 기본 선체 구조는 파괴할 수 없습니다.", primary)
            }
        } else if (state == ZoneOperationalState.DUEL_COMBAT && primary.zoneType.isGuildOwned()) {
            if (primary.subzoneRole == SubzoneRole.MODULE_BAY) {
                return ZoneDecision(true, "duel_module_bay_allowed", primary)
            }
            if (!hasZonePermission(actorUuid, primary, ZonePermission.BUILD, GuildPermission.ZONE_BUILD, snapshot, now)) {
                return ZoneDecision(false, "결투(DUEL_COMBAT) 중에는 지정된 모듈 구획(MODULE_BAY)만 파손할 수 있습니다.", primary)
            }
        }

        if (hasZonePermission(actorUuid, primary, ZonePermission.BUILD, GuildPermission.ZONE_BUILD, snapshot, now)) {
            return ZoneDecision(true, "authorized_build", primary)
        }
        val flagAllowed = resolveFlag(primary, ZoneFlag.BLOCK_BREAK, snapshot)
        return if (flagAllowed) {
            ZoneDecision(true, "flag_allow", primary)
        } else {
            ZoneDecision(false, "[${primary.displayName}] 구역에서는 블록을 파괴할 수 없습니다.", primary)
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
        if (isAdminBypass) return ZoneDecision(true)
        val snapshot = snapshotCache.snapshot()
        val zones = snapshot.zonesAt(dimensionId, bx + 0.5, by + 0.5, bz + 0.5, snapshotCache.currentVirtualMothership())
        val primary = zones.firstOrNull() ?: return ZoneDecision(true)

        if (isBannedInHierarchy(actorUuid, primary, snapshot, now) != null) {
            return ZoneDecision(false, "이 구역에서 추방된 상태입니다.", primary)
        }

        // Strict WITHDRAW_ONLY during EVICTION_GRACE: no block placement by anyone
        val graceLease = findAnyExclusiveGraceLease(primary, snapshot, now)
        if (graceLease != null) {
            return ZoneDecision(false, "반출 유예 기간 중에는 블록을 설치할 수 없습니다.", primary)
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
     * during [LeasePhase.EVICTION_GRACE] (`INV-ZONE-002`, `INV-ZONE-005`, `ADR-016`), and full looting during `BREACHED`.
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
        val zones = snapshot.zonesAt(dimensionId, bx + 0.5, by + 0.5, bz + 0.5, snapshotCache.currentVirtualMothership())
        val primary = zones.firstOrNull() ?: return ContainerAccessDecision.AllowFull(null)

        if (isBannedInHierarchy(actorUuid, primary, snapshot, now) != null) {
            return ContainerAccessDecision.Deny("이 구역에서 추방되어 컨테이너에 접근할 수 없습니다.", primary)
        }

        val state = effectiveOperationalState(primary, snapshot, now)

        // BREACHED guild zones open containers for raiding/looting (ADR-016)
        if (state == ZoneOperationalState.BREACHED && primary.zoneType.isGuildOwned()) {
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

        // Active exclusive cabin/dock lease: tenant gets full access; check normal permissions otherwise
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
        if (isAdminBypass) return ZoneDecision(true)
        val snapshot = snapshotCache.snapshot()
        val primary = snapshot.zonesAt(dimensionId, bx + 0.5, by + 0.5, bz + 0.5, snapshotCache.currentVirtualMothership())
            .firstOrNull() ?: return ZoneDecision(true)

        if (isBannedInHierarchy(actorUuid, primary, snapshot, now) != null) {
            return ZoneDecision(false, "이 구역에서 추방된 상태입니다.", primary)
        }

        val state = effectiveOperationalState(primary, snapshot, now)
        if (state == ZoneOperationalState.BREACHED && primary.zoneType.isGuildOwned()) {
            return ZoneDecision(true, "breached_interact_allowed", primary)
        }

        // Tenant in EVICTION_GRACE may still open doors/hatches to reach containers and withdraw items
        if (findPersonalGraceLease(primary, actorUuid, ZonePermission.INTERACT, snapshot, now) != null ||
            findPersonalGraceLease(primary, actorUuid, ZonePermission.CONTAINER, snapshot, now) != null
        ) {
            return ZoneDecision(true, "grace_interact_allowed", primary)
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
     * Bidirectional PvP & non-hostile entity protection (`C-2`, `H-10`, `INV-ZONE-001`):
     * Blocks attacks if EITHER attacker OR victim is inside a PvP-protected zone (eliminates border camping),
     * unless the victim is a marked `TRESPASSER` attacked by a zone defender or the zone is in `BREACHED`/`DUEL_COMBAT`.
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
        isVictimActiveTrespasser: Boolean = false,
        isAdminBypass: Boolean = false,
        now: Instant = Instant.now()
    ): ZoneDecision {
        if (isAdminBypass) return ZoneDecision(true)
        if (attackerUuid != null && victimUuid != null && attackerUuid == victimUuid) {
            return ZoneDecision(true, "self_damage")
        }

        val snapshot = snapshotCache.snapshot()
        val virtualFallback = snapshotCache.currentVirtualMothership()
        val victimPrimary = snapshot.zonesAt(victimDim, victimX, victimY, victimZ, virtualFallback).firstOrNull()
        val attackerPrimary = if (attackerDim != null && attackerX != null && attackerY != null && attackerZ != null) {
            snapshot.zonesAt(attackerDim, attackerX, attackerY, attackerZ, virtualFallback).firstOrNull()
        } else {
            null
        }

        // 1. Non-hostile entity protection (villagers, pets, iron golems, armor stands, item frames — H-10)
        if (!isVictimPlayer && isVictimNonHostile && victimPrimary != null) {
            val state = effectiveOperationalState(victimPrimary, snapshot, now)
            val protectNonHostile = resolveFlag(victimPrimary, ZoneFlag.NON_HOSTILE_ENTITY_PROTECT, snapshot)
            if (protectNonHostile && state != ZoneOperationalState.BREACHED) {
                val allowedByOwner = attackerUuid != null &&
                    hasZonePermission(attackerUuid, victimPrimary, ZonePermission.BUILD, GuildPermission.ZONE_BUILD, snapshot, now)
                if (!allowedByOwner) {
                    return ZoneDecision(false, "[${victimPrimary.displayName}] 구역의 비적대 엔티티는 보호됩니다.", victimPrimary)
                }
            }
        }

        // 2. Player-vs-Player bidirectional safezone check (C-2 / H-10)
        if (isVictimPlayer && attackerUuid != null) {
            // Check victim zone
            if (victimPrimary != null && !isPvpAllowedInZone(victimPrimary, attackerUuid, isVictimActiveTrespasser, snapshot, now)) {
                return ZoneDecision(false, "[${victimPrimary.displayName}] 안전구역 내에서는 PvP 공격이 차단됩니다.", victimPrimary)
            }
            // Check attacker zone (out-from-safezone camping blocked!)
            if (attackerPrimary != null && !isPvpAllowedInZone(attackerPrimary, attackerUuid, isVictimActiveTrespasser, snapshot, now)) {
                return ZoneDecision(false, "[${attackerPrimary.displayName}] 안전구역 경계 안에서 외부로 공격할 수 없습니다.", attackerPrimary)
            }
        } else if (isVictimPlayer && attackerUuid == null) {
            // PvE / mob / environmental attacker damaging a player inside safezone
            if (victimPrimary != null) {
                val state = effectiveOperationalState(victimPrimary, snapshot, now)
                if (state != ZoneOperationalState.BREACHED && !resolveFlag(victimPrimary, ZoneFlag.PVE_DAMAGE, snapshot)) {
                    return ZoneDecision(false, "[${victimPrimary.displayName}] 안전구역 내에서는 PvE 피해가 차단됩니다.", victimPrimary)
                }
            }
        }

        return ZoneDecision(true)
    }

    /**
     * Checkpoint & border entry evaluation (`ADR-016`, `INV-ZONE-001`):
     * - Combat-tagged players cannot flee into a PvP-protected safezone.
     * - Banned players are blocked at the border.
     * - Restricted zones (`RESTRICTED` or `ENTRY=DENY`) require guild membership, ACL `ENTRY`, or active/grace lease.
     */
    fun evaluateEntry(
        playerUuid: UUID,
        dimensionId: String,
        x: Double,
        y: Double,
        z: Double,
        isCombatTagged: Boolean,
        isAdminBypass: Boolean = false,
        now: Instant = Instant.now()
    ): EntryDecision {
        val snapshot = snapshotCache.snapshot()
        val primary = snapshot.zonesAt(dimensionId, x, y, z, snapshotCache.currentVirtualMothership())
            .firstOrNull() ?: return EntryDecision.Allow(null)

        if (isAdminBypass) return EntryDecision.Allow(primary)

        // 1. Explicit zone ban (Mothership exile / guild ban)
        val ban = isBannedInHierarchy(playerUuid, primary, snapshot, now)
        if (ban != null) {
            return EntryDecision.DenyBanned(primary, ban.reason.ifBlank { "출입이 금지된 구역입니다." })
        }

        val state = effectiveOperationalState(primary, snapshot, now)

        // 2. Combat-tag safezone flee prevention (C-2 / H-10)
        if (isCombatTagged && state != ZoneOperationalState.BREACHED && state != ZoneOperationalState.DUEL_COMBAT) {
            if (!resolveFlag(primary, ZoneFlag.PVP_DAMAGE, snapshot)) {
                return EntryDecision.DenyCombatTag(primary)
            }
        }

        // 3. BREACHED guild zones allow attacker entry
        if (state == ZoneOperationalState.BREACHED && primary.zoneType.isGuildOwned()) {
            return EntryDecision.Allow(primary)
        }

        // 4. Entry authorization check (RESTRICTED state or ENTRY=DENY flag)
        val entryRestricted = (state == ZoneOperationalState.RESTRICTED) || !resolveFlag(primary, ZoneFlag.ENTRY, snapshot)
        if (entryRestricted) {
            val authorized = hasZonePermission(playerUuid, primary, ZonePermission.ENTRY, null, snapshot, now) ||
                findPersonalGraceLease(primary, playerUuid, ZonePermission.ENTRY, snapshot, now) != null ||
                findPersonalGraceLease(primary, playerUuid, ZonePermission.CONTAINER, snapshot, now) != null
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
        val primary = snapshot.zonesAt(dimensionId, x, y, z, snapshotCache.currentVirtualMothership())
            .firstOrNull() ?: return SuitZonePolicy(
            flightAllowed = true,
            combatModeAllowed = true,
            armoryStationAllowed = false,
            primaryZone = null
        )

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
     * Evaluates cross-boundary physical interactions (pistons, fluids, fire, explosions, hoppers, projectiles, teleports)
     * (`C-2`, `H-10`, `INV-ZONE-001`, `INV-ZONE-005`).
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
        val fromPrimary = snapshot.zonesAt(dimensionId, fromX, fromY, fromZ, virtualFallback).firstOrNull()
        val toPrimary = snapshot.zonesAt(dimensionId, toX, toY, toZ, virtualFallback).firstOrNull()

        val targetZone = toPrimary ?: fromPrimary ?: return ZoneDecision(true)
        val crossesDifferentZones = fromPrimary?.zoneId != toPrimary?.zoneId

        return when (kind) {
            BoundaryActionKind.PISTON -> {
                if (toPrimary != null && !resolveFlag(toPrimary, ZoneFlag.PISTON_CROSS_BOUNDARY, snapshot) && crossesDifferentZones) {
                    ZoneDecision(false, "구역 경계를 넘는 피스톤 작동이 차단됩니다.", toPrimary)
                } else if (fromPrimary != null && !resolveFlag(fromPrimary, ZoneFlag.PISTON_CROSS_BOUNDARY, snapshot) && crossesDifferentZones) {
                    ZoneDecision(false, "구역 경계를 넘는 피스톤 작동이 차단됩니다.", fromPrimary)
                } else {
                    ZoneDecision(true)
                }
            }
            BoundaryActionKind.FLUID_FLOW -> {
                if (toPrimary != null && crossesDifferentZones && !resolveFlag(toPrimary, ZoneFlag.FLUID_FLOW, snapshot)) {
                    ZoneDecision(false, "구역 경계로의 유체 유입이 차단됩니다.", toPrimary)
                } else {
                    ZoneDecision(true)
                }
            }
            BoundaryActionKind.FIRE_SPREAD -> {
                if (toPrimary != null && !resolveFlag(toPrimary, ZoneFlag.FIRE_SPREAD, snapshot)) {
                    ZoneDecision(false, "구역 내 화재 확산이 차단됩니다.", toPrimary)
                } else {
                    ZoneDecision(true)
                }
            }
            BoundaryActionKind.EXPLOSION_BLOCK -> {
                if (toPrimary != null && !resolveFlag(toPrimary, ZoneFlag.EXPLOSION_BLOCK_DAMAGE, snapshot)) {
                    ZoneDecision(false, "구역 내 폭발 블록 피해가 차단됩니다.", toPrimary)
                } else {
                    ZoneDecision(true)
                }
            }
            BoundaryActionKind.EXPLOSION_ENTITY -> {
                if (toPrimary != null && !resolveFlag(toPrimary, ZoneFlag.EXPLOSION_ENTITY_DAMAGE, snapshot)) {
                    ZoneDecision(false, "구역 내 폭발 엔티티 피해가 차단됩니다.", toPrimary)
                } else {
                    ZoneDecision(true)
                }
            }
            BoundaryActionKind.HOPPER_TRANSFER -> {
                // Block cross-zone hopper siphoning/injection AND any hopper touching a zone with an active EVICTION_GRACE lease!
                if (toPrimary != null && findAnyExclusiveGraceLease(toPrimary, snapshot, now) != null) {
                    return ZoneDecision(false, "반출 유예 중인 구역의 컨테이너 호퍼 이동이 차단됩니다.", toPrimary)
                }
                if (fromPrimary != null && findAnyExclusiveGraceLease(fromPrimary, snapshot, now) != null) {
                    return ZoneDecision(false, "반출 유예 중인 구역의 컨테이너 호퍼 추출이 차단됩니다.", fromPrimary)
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
                    if (state != ZoneOperationalState.BREACHED && state != ZoneOperationalState.DUEL_COMBAT) {
                        return ZoneDecision(false, "안전구역으로의 투사체 진입이 차단됩니다.", toPrimary)
                    }
                }
                if (fromPrimary != null && crossesDifferentZones && !resolveFlag(fromPrimary, ZoneFlag.PROJECTILE_ENTRY, snapshot)) {
                    val state = effectiveOperationalState(fromPrimary, snapshot, now)
                    if (state != ZoneOperationalState.BREACHED && state != ZoneOperationalState.DUEL_COMBAT) {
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

    fun isZoneProtectedAgainstTeleport(
        playerUuid: UUID,
        dimensionId: String,
        toX: Double,
        toY: Double,
        toZ: Double,
        isCombatTagged: Boolean,
        isAdminBypass: Boolean = false,
        now: Instant = Instant.now()
    ): ZoneDecision {
        if (isAdminBypass) return ZoneDecision(true)
        val entry = evaluateEntry(playerUuid, dimensionId, toX, toY, toZ, isCombatTagged, false, now)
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

    // -------------------------------------------------------------------------
    // Internal Authorization & Inheritance Helpers
    // -------------------------------------------------------------------------

    private fun isPvpAllowedInZone(
        zone: ZoneRecord,
        attackerUuid: UUID,
        isVictimActiveTrespasser: Boolean,
        snapshot: ZoneSnapshot,
        now: Instant
    ): Boolean {
        val state = effectiveOperationalState(zone, snapshot, now)
        if (state == ZoneOperationalState.BREACHED || state == ZoneOperationalState.DUEL_COMBAT) {
            return true
        }
        if (isVictimActiveTrespasser && zone.trespassPolicy == TrespassPolicy.MARK_TRESPASSER) {
            // Zone defenders may engage marked trespassers inside their guild zone
            if (hasZonePermission(attackerUuid, zone, ZonePermission.ENTRY, null, snapshot, now)) {
                return true
            }
        }
        return resolveFlag(zone, ZoneFlag.PVP_DAMAGE, snapshot)
    }

    private fun isBannedInHierarchy(
        userUuid: UUID,
        zone: ZoneRecord,
        snapshot: ZoneSnapshot,
        now: Instant
    ): ZoneBanRecord? {
        var cur: ZoneRecord? = zone
        val visited = HashSet<UUID>()
        while (cur != null && visited.add(cur.zoneId)) {
            val ban = snapshot.activeBan(cur.zoneId, userUuid, now)
            if (ban != null) return ban
            cur = cur.parentZoneId?.let { snapshot.zonesById[it] }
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

    private fun findActiveLease(
        zone: ZoneRecord,
        userUuid: UUID,
        permission: ZonePermission,
        snapshot: ZoneSnapshot,
        now: Instant
    ): ZoneLeaseRecord? {
        var cur: ZoneRecord? = zone
        val visited = HashSet<UUID>()
        while (cur != null && visited.add(cur.zoneId)) {
            for (lease in snapshot.leasesForZone(cur.zoneId)) {
                if (lease.tenantUuid == userUuid &&
                    lease.phaseAt(now) == LeasePhase.ACTIVE &&
                    ZonePermission.hasPermission(lease.permissionsMask, permission)
                ) {
                    return lease
                }
            }
            cur = cur.parentZoneId?.let { snapshot.zonesById[it] }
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
        var cur: ZoneRecord? = zone
        val visited = HashSet<UUID>()
        while (cur != null && visited.add(cur.zoneId)) {
            for (lease in snapshot.leasesForZone(cur.zoneId)) {
                if (lease.tenantUuid == userUuid &&
                    lease.phaseAt(now) == LeasePhase.EVICTION_GRACE &&
                    ZonePermission.hasPermission(lease.permissionsMask, permission)
                ) {
                    return lease
                }
            }
            cur = cur.parentZoneId?.let { snapshot.zonesById[it] }
        }
        return null
    }

    /**
     * Checks explicit ACL DENY > ACL ALLOW > Active Lease > Guild Ownership/RBAC along the zone hierarchy.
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
        // 1. Explicit ACL DENY on zone or ancestors takes highest precedence
        if (matchesAcl(actorUuid, zone, permission, AclEffect.DENY, snapshot, now)) {
            return false
        }

        // 2. Active non-expired lease (query-time INV-ZONE-002 check)
        if (findActiveLease(zone, actorUuid, permission, snapshot, now) != null) {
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
        val actorGuildId = iffResolver.guildIdOf(actorUuid)
        val actorParty = iffResolver.partyOf(actorUuid)
        var cur: ZoneRecord? = zone
        val visited = HashSet<UUID>()
        while (cur != null && visited.add(cur.zoneId)) {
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
            cur = cur.parentZoneId?.let { snapshot.zonesById[it] }
        }
        return false
    }

    private fun matchesGuildRole(actorUuid: UUID, guildId: UUID, roleId: UUID): Boolean =
        iffResolver.hasGuildRole(actorUuid, guildId, roleId)

    companion object {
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
