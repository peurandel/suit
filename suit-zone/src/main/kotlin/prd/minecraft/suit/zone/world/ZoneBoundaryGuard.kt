package prd.minecraft.suit.zone.world

import net.minecraft.ChatFormatting
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.network.chat.Component
import net.minecraft.resources.ResourceKey
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.util.Prediction
import net.minecraft.world.Container
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.animal.equine.AbstractChestedHorse
import net.minecraft.world.entity.animal.equine.AbstractHorse
import net.minecraft.world.entity.player.Inventory
import net.minecraft.world.entity.projectile.Projectile
import net.minecraft.world.entity.projectile.arrow.AbstractArrow
import net.minecraft.world.entity.projectile.arrow.ThrownTrident
import net.minecraft.world.entity.projectile.hurtingprojectile.LargeFireball
import net.minecraft.world.entity.projectile.hurtingprojectile.WitherSkull
import net.minecraft.world.entity.projectile.throwableitemprojectile.AbstractThrownPotion
import net.minecraft.world.entity.vehicle.ContainerEntity
import net.minecraft.world.entity.vehicle.minecart.MinecartHopper
import net.minecraft.world.inventory.AbstractContainerMenu
import net.minecraft.world.inventory.ContainerInput
import net.minecraft.world.level.ClipContext
import net.minecraft.world.level.Level
import net.minecraft.world.level.LevelAccessor
import net.minecraft.world.level.ServerExplosion
import net.minecraft.world.level.block.ChestBlock
import net.minecraft.world.level.block.entity.Hopper
import net.minecraft.world.level.block.state.properties.ChestType
import net.minecraft.world.phys.BlockHitResult
import net.minecraft.world.phys.EntityHitResult
import net.minecraft.world.phys.HitResult
import net.minecraft.world.phys.Vec3
import prd.minecraft.suit.core.combat.CombatTagTracker
import prd.minecraft.suit.core.gui.SuitTelemetryApi
import prd.minecraft.suit.zone.BoundaryActionKind
import prd.minecraft.suit.zone.ContainerAccessDecision
import prd.minecraft.suit.zone.ZoneBounds
import prd.minecraft.suit.zone.ZonePolicyEvaluator
import prd.minecraft.suit.zone.ZoneRecord
import prd.minecraft.suit.zone.ZoneRuntime
import prd.minecraft.suit.zone.ZoneShieldDamageKind
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Translates internal policy reason codes into user-friendly Korean strings strictly at the UI/ActionBar layer.
 */
internal fun localizeZoneReason(raw: String): String {
    val trimmed = raw.trim()
    return when {
        trimmed == "shield_absorbed" -> "플라즈마 방어막이 피해를 흡수했습니다."
        trimmed.startsWith("WITHDRAW_ONLY") -> "임대 만료 유예 기간 중입니다. 물품 회수만 가능합니다."
        trimmed.contains("TRESPASSER", ignoreCase = true) -> trimmed.replace("TRESPASSER", "무단 침입")
        else -> trimmed.removePrefix("[Zone]").trim()
    }
}

/**
 * Pure deterministic click & expiry filter enforcing `WITHDRAW_ONLY` container access during
 * `LeasePhase.EVICTION_GRACE` (`INV-ZONE-002`, `INV-ZONE-005`, `ADR-016`).
 */
object ZoneWithdrawOnlyGuard {
    /**
     * Returns `true` ONLY while the eviction-grace session has not yet reached [graceEndsAt] (`INV-ZONE-002`).
     */
    fun isSessionActive(graceEndsAt: Instant, now: Instant): Boolean = now.isBefore(graceEndsAt)

    /**
     * Exact vanilla Minecraft sneak-bypass rule for block interactions:
     * Sneaking only suppresses `BlockState.useWithoutItem` when at least one hand holds a non-empty item.
     * Sneaking with BOTH hands empty STILL opens containers (`ServerPlayerGameMode.useItemOn`).
     */
    fun shouldSkipBlockUseWhenSneaking(
        isSecondaryUseActive: Boolean,
        isMainHandEmpty: Boolean,
        isOffHandEmpty: Boolean
    ): Boolean = isSecondaryUseActive && (!isMainHandEmpty || !isOffHandEmpty)

    /**
     * Returns `true` ONLY when a container click cannot deposit/insert/swap items INTO a container slot.
     *
     * @param inputType MC 26.3 [ContainerInput] action
     * @param isContainerSlot `true` if the targeted slot belongs to the remote container (not player [Inventory])
     * @param isCarriedNonEmpty `true` if the player's cursor currently holds an item stack
     */
    fun isClickAllowed(
        inputType: ContainerInput,
        isContainerSlot: Boolean,
        isCarriedNonEmpty: Boolean
    ): Boolean = when (inputType) {
        ContainerInput.PICKUP -> {
            // Player may pick items OUT of container only with an empty cursor; free inside own inventory.
            if (isContainerSlot) !isCarriedNonEmpty else true
        }
        ContainerInput.QUICK_MOVE -> {
            // Shift-click FROM container -> player inventory is allowed; player inventory -> container is DENIED.
            isContainerSlot
        }
        ContainerInput.SWAP -> {
            // Hotbar/offhand swap targeting a container slot could push items into the container -> DENIED.
            !isContainerSlot
        }
        ContainerInput.QUICK_CRAFT -> {
            // Block drag-splitting entirely during WITHDRAW_ONLY to prevent multi-slot insertion into container.
            false
        }
        ContainerInput.THROW -> true
        ContainerInput.CLONE -> !isContainerSlot
        ContainerInput.PICKUP_ALL -> !isContainerSlot
    }

    fun isPoweredShelfBlockedInWithdrawOnly(isShelfBlock: Boolean, isPowered: Boolean): Boolean =
        isShelfBlock && isPowered

    fun collectContainerPositions(
        primary: BlockPos,
        partner: BlockPos?,
        sideChainConnected: Collection<BlockPos>
    ): List<BlockPos> {
        val unique = LinkedHashSet<BlockPos>(1 + (if (partner != null) 1 else 0) + sideChainConnected.size)
        unique.add(primary)
        if (partner != null) unique.add(partner)
        unique.addAll(sideChainConnected)
        return unique.toList()
    }
}

/**
 * Static Mixin bridge for `:suit-zone` physical boundary & container guards (`INV-ZONE-001`, `INV-ZONE-005`).
 */
object ZoneBoundaryGuard {
    private val dimIdCache = ConcurrentHashMap<ResourceKey<Level>, String>()

    internal fun dimId(level: Level): String =
        dimIdCache.computeIfAbsent(level.dimension()) { it.identifier().toString() }

    fun connectedDoubleChestPartner(level: Level, pos: BlockPos): BlockPos? {
        val state = level.getBlockState(pos)
        if (state.hasProperty(ChestBlock.TYPE) && state.getValue(ChestBlock.TYPE) != ChestType.SINGLE) {
            return pos.relative(ChestBlock.getConnectedDirection(state))
        }
        return null
    }

    fun allowPistonMove(
        level: Level,
        pistonPos: BlockPos,
        pistonDir: Direction,
        pushDir: Direction,
        toPush: List<BlockPos>,
        toDestroy: List<BlockPos>
    ): Boolean {
        if (level.isClientSide) return true
        val dimId = dimId(level)
        val evaluator = ZoneRuntime.policyEvaluator
        val px = pistonPos.x + 0.5
        val py = pistonPos.y + 0.5
        val pz = pistonPos.z + 0.5

        // Always guard piston head position along pistonDir (NOT pushDir, which flips opposite on retract!)
        val headDest = pistonPos.relative(pistonDir)
        if (!evaluator.evaluateBoundaryCross(dimId, px, py, pz, headDest.x + 0.5, headDest.y + 0.5, headDest.z + 0.5, BoundaryActionKind.PISTON).allowed) {
            return false
        }

        for (pos in toPush) {
            val dest = pos.relative(pushDir)
            if (!evaluator.evaluateBoundaryCross(dimId, px, py, pz, pos.x + 0.5, pos.y + 0.5, pos.z + 0.5, BoundaryActionKind.PISTON).allowed) {
                return false
            }
            if (!evaluator.evaluateBoundaryCross(dimId, pos.x + 0.5, pos.y + 0.5, pos.z + 0.5, dest.x + 0.5, dest.y + 0.5, dest.z + 0.5, BoundaryActionKind.PISTON).allowed) {
                return false
            }
        }
        for (pos in toDestroy) {
            if (!evaluator.evaluateBoundaryCross(dimId, px, py, pz, pos.x + 0.5, pos.y + 0.5, pos.z + 0.5, BoundaryActionKind.PISTON).allowed) {
                return false
            }
        }
        return true
    }

    fun allowDispenser(level: Level, dispenserPos: BlockPos, targetPos: BlockPos): Boolean {
        if (level.isClientSide) return true
        val dimId = dimId(level)
        val evaluator = ZoneRuntime.policyEvaluator
        if (!evaluator.evaluateBoundaryCross(
                dimId,
                dispenserPos.x + 0.5, dispenserPos.y + 0.5, dispenserPos.z + 0.5,
                targetPos.x + 0.5, targetPos.y + 0.5, targetPos.z + 0.5,
                BoundaryActionKind.DISPENSER
            ).allowed
        ) {
            return false
        }
        // Audit AUD-12: Check double-chest partner so Droppers/Crafters cannot inject into the straddling half.
        val partner = connectedDoubleChestPartner(level, targetPos)
        if (partner != null && !evaluator.evaluateBoundaryCross(
                dimId,
                dispenserPos.x + 0.5, dispenserPos.y + 0.5, dispenserPos.z + 0.5,
                partner.x + 0.5, partner.y + 0.5, partner.z + 0.5,
                BoundaryActionKind.DISPENSER
            ).allowed
        ) {
            return false
        }
        return true
    }

    internal fun isExplosionShieldImpactBlockedBySafezone(
        evaluator: ZonePolicyEvaluator,
        explosionDim: String,
        explosionX: Double,
        explosionY: Double,
        explosionZ: Double,
        launchDim: String? = null,
        launchX: Double = 0.0,
        launchY: Double = 0.0,
        launchZ: Double = 0.0,
        causerDim: String? = null,
        causerX: Double = 0.0,
        causerY: Double = 0.0,
        causerZ: Double = 0.0,
        isCauserAdmin: Boolean = false
    ): Boolean {
        if (isCauserAdmin) return false
        if (evaluator.isOriginInProtectedSafezone(explosionDim, explosionX, explosionY, explosionZ)) return true
        if (launchDim != null && evaluator.isOriginInProtectedSafezone(launchDim, launchX, launchY, launchZ)) return true
        if (causerDim != null && evaluator.isOriginInProtectedSafezone(causerDim, causerX, causerY, causerZ)) return true
        return false
    }

    fun allowExplosionBlock(
        level: ServerLevel,
        center: Vec3,
        blockPos: BlockPos,
        radius: Double = 4.0,
        shieldedZonesHit: MutableSet<UUID> = HashSet(),
        causer: ServerPlayer? = null,
        canDamageShield: Boolean = true,
        directSourceEntity: Entity? = null
    ): Boolean {
        val dimId = dimId(level)
        val decision = ZoneRuntime.policyEvaluator.evaluateBoundaryCross(
            dimId,
            center.x, center.y, center.z,
            blockPos.x + 0.5, blockPos.y + 0.5, blockPos.z + 0.5,
            BoundaryActionKind.EXPLOSION_BLOCK
        )
        if (canDamageShield && !decision.allowed && decision.reason == "shield_absorbed" && decision.zone != null) {
            val evaluator = ZoneRuntime.policyEvaluator
            val originDuck = (directSourceEntity as? SuitProjectileOriginDuck)?.takeIf { it.suitHasOrigin() }
            val safezoneBlocked = isExplosionShieldImpactBlockedBySafezone(
                evaluator = evaluator,
                explosionDim = dimId,
                explosionX = center.x,
                explosionY = center.y,
                explosionZ = center.z,
                launchDim = if (originDuck != null) (originDuck.suitOriginDimension() ?: dimId) else null,
                launchX = originDuck?.suitOriginX() ?: 0.0,
                launchY = originDuck?.suitOriginY() ?: 0.0,
                launchZ = originDuck?.suitOriginZ() ?: 0.0,
                causerDim = causer?.let { dimId(it.level()) },
                causerX = causer?.x ?: 0.0,
                causerY = causer?.y ?: 0.0,
                causerZ = causer?.z ?: 0.0,
                isCauserAdmin = causer != null && ZoneEnforcementController.isZoneAdmin(causer)
            )
            val friendly = causer != null && evaluator.isFriendlyToShieldRoot(causer.uuid, decision.zone)
            if (!safezoneBlocked && !friendly) {
                val snapshot = ZoneRuntime.snapshotCache.snapshot()
                val rootId = ZoneRuntime.shieldCombatEngine.resolveShieldRoot(decision.zone, snapshot).zoneId
                if (shieldedZonesHit.add(rootId)) {
                    ZoneEnforcementController.handleShieldImpact(
                        level = level,
                        targetZone = decision.zone,
                        impactPos = Vec3(blockPos.x + 0.5, blockPos.y + 0.5, blockPos.z + 0.5),
                        rawDamage = radius.coerceAtLeast(1.0) * 12.0,
                        kind = ZoneShieldDamageKind.SIEGE_EXPLOSION,
                        attacker = causer
                    )
                }
            }
        }
        return decision.allowed
    }

    fun allowExplosionEntity(
        level: ServerLevel,
        center: Vec3,
        entity: Entity,
        radius: Double = 4.0,
        shieldedZonesHit: MutableSet<UUID> = HashSet(),
        inBlastRange: Boolean = true,
        causer: ServerPlayer? = null,
        canDamageShield: Boolean = true,
        directSourceEntity: Entity? = null
    ): Boolean {
        val dimId = dimId(level)
        val decision = ZoneRuntime.policyEvaluator.evaluateBoundaryCross(
            dimId,
            center.x, center.y, center.z,
            entity.x, entity.y, entity.z,
            BoundaryActionKind.EXPLOSION_ENTITY
        )
        if (canDamageShield && inBlastRange && !decision.allowed && decision.reason == "shield_absorbed" && decision.zone != null) {
            val evaluator = ZoneRuntime.policyEvaluator
            val originDuck = (directSourceEntity as? SuitProjectileOriginDuck)?.takeIf { it.suitHasOrigin() }
            val safezoneBlocked = isExplosionShieldImpactBlockedBySafezone(
                evaluator = evaluator,
                explosionDim = dimId,
                explosionX = center.x,
                explosionY = center.y,
                explosionZ = center.z,
                launchDim = if (originDuck != null) (originDuck.suitOriginDimension() ?: dimId) else null,
                launchX = originDuck?.suitOriginX() ?: 0.0,
                launchY = originDuck?.suitOriginY() ?: 0.0,
                launchZ = originDuck?.suitOriginZ() ?: 0.0,
                causerDim = causer?.let { dimId(it.level()) },
                causerX = causer?.x ?: 0.0,
                causerY = causer?.y ?: 0.0,
                causerZ = causer?.z ?: 0.0,
                isCauserAdmin = causer != null && ZoneEnforcementController.isZoneAdmin(causer)
            )
            val friendly = causer != null && evaluator.isFriendlyToShieldRoot(causer.uuid, decision.zone)
            if (!safezoneBlocked && !friendly) {
                val snapshot = ZoneRuntime.snapshotCache.snapshot()
                val rootId = ZoneRuntime.shieldCombatEngine.resolveShieldRoot(decision.zone, snapshot).zoneId
                if (shieldedZonesHit.add(rootId)) {
                    ZoneEnforcementController.handleShieldImpact(
                        level = level,
                        targetZone = decision.zone,
                        impactPos = entity.boundingBox.center,
                        rawDamage = radius.coerceAtLeast(1.0) * 12.0,
                        kind = ZoneShieldDamageKind.SIEGE_EXPLOSION,
                        attacker = causer
                    )
                }
            }
        }
        return decision.allowed
    }

    internal fun effectiveExplosionRadius(rawRadius: Float): Double =
        rawRadius.toDouble().coerceAtLeast(1.0)

    internal fun explosionMaxBlastDistanceSq(rawRadius: Float): Double {
        val diameter = effectiveExplosionRadius(rawRadius) * 2.0
        return diameter * diameter
    }

    internal inline fun <T> filterExplosionCandidates(
        candidates: List<T>,
        rawRadius: Float,
        ignoresExplosion: (T) -> Boolean,
        distanceSq: (T) -> Double,
        allow: (candidate: T, radius: Double, inBlastRange: Boolean) -> Boolean
    ): List<T> {
        if (candidates.isEmpty()) return candidates
        val radius = effectiveExplosionRadius(rawRadius)
        val maxDistSq = (radius * 2.0) * (radius * 2.0)
        val filtered = ArrayList<T>(candidates.size)
        for (candidate in candidates) {
            val inBlastRange = !ignoresExplosion(candidate) && distanceSq(candidate) <= maxDistSq
            if (allow(candidate, radius, inBlastRange)) {
                filtered.add(candidate)
            }
        }
        return filtered
    }

    internal inline fun filterBlockPositions(
        blocks: MutableList<BlockPos>,
        crossinline allow: (BlockPos) -> Boolean
    ) {
        if (blocks.isEmpty()) return
        blocks.removeIf { pos -> !allow(pos) }
    }

    @JvmStatic
    fun filterExplosionEntities(
        explosion: ServerExplosion,
        candidates: List<Entity>,
        shieldedZonesHit: MutableSet<UUID>
    ): List<Entity> {
        if (candidates.isEmpty()) return candidates
        val level = explosion.level()
        val center = explosion.center()
        val causer = explosion.indirectSourceEntity as? ServerPlayer
        val directSource = explosion.directSourceEntity
        val canDamageShield = explosion.blockInteraction != net.minecraft.world.level.Explosion.BlockInteraction.TRIGGER_BLOCK
        return filterExplosionCandidates(
            candidates = candidates,
            rawRadius = explosion.radius(),
            ignoresExplosion = { it.ignoreExplosion(explosion) },
            distanceSq = { it.distanceToSqr(center) },
            allow = { entity, radius, inBlastRange ->
                allowExplosionEntity(level, center, entity, radius, shieldedZonesHit, inBlastRange, causer, canDamageShield, directSource)
            }
        )
    }

    @JvmStatic
    fun filterExplosionBlocks(
        explosion: ServerExplosion,
        blocks: MutableList<BlockPos>,
        shieldedZonesHit: MutableSet<UUID>
    ) {
        val level = explosion.level()
        val center = explosion.center()
        val radius = effectiveExplosionRadius(explosion.radius())
        val causer = explosion.indirectSourceEntity as? ServerPlayer
        val directSource = explosion.directSourceEntity
        val canDamageShield = explosion.blockInteraction != net.minecraft.world.level.Explosion.BlockInteraction.TRIGGER_BLOCK
        filterBlockPositions(blocks) { pos ->
            allowExplosionBlock(level, center, pos, radius, shieldedZonesHit, causer, canDamageShield, directSource)
        }
    }

    @JvmStatic
    fun filterExplosionFire(explosion: ServerExplosion, blocks: MutableList<BlockPos>) {
        val level = explosion.level()
        filterBlockPositions(blocks) { pos -> allowFireAt(level, pos) }
    }

    @JvmStatic
    fun allowFireAt(level: Level, pos: BlockPos): Boolean {
        if (level.isClientSide) return true
        val dimId = dimId(level)
        return ZoneRuntime.policyEvaluator.evaluateBoundaryCross(
            dimId,
            pos.x + 0.5, pos.y + 0.5, pos.z + 0.5,
            pos.x + 0.5, pos.y + 0.5, pos.z + 0.5,
            BoundaryActionKind.FIRE_SPREAD
        ).allowed
    }

    @JvmStatic
    fun allowFluidFlow(levelAccessor: LevelAccessor, fromPos: BlockPos, toPos: BlockPos): Boolean {
        val level = levelAccessor as? Level ?: return true
        if (level.isClientSide) return true
        val dimId = dimId(level)
        return ZoneRuntime.policyEvaluator.evaluateBoundaryCross(
            dimId,
            fromPos.x + 0.5, fromPos.y + 0.5, fromPos.z + 0.5,
            toPos.x + 0.5, toPos.y + 0.5, toPos.z + 0.5,
            BoundaryActionKind.FLUID_FLOW
        ).allowed
    }

    internal fun findSpongeCandidateZones(
        snapshot: prd.minecraft.suit.zone.ZoneSnapshot,
        dimId: String,
        minBx: Int,
        maxBx: Int,
        minBz: Int,
        maxBz: Int
    ): Collection<ZoneRecord> {
        val candidates = LinkedHashMap<UUID, ZoneRecord>()
        snapshot.dimensionZonesByDim[dimId]?.forEach { candidates[it.zoneId] = it }
        val chunkIndex = snapshot.chunkIndexByDim[dimId]
        if (chunkIndex != null) {
            val minCx = ZoneBounds.chunkCoord(minBx.toDouble())
            val maxCx = ZoneBounds.chunkCoord(maxBx.toDouble())
            val minCz = ZoneBounds.chunkCoord(minBz.toDouble())
            val maxCz = ZoneBounds.chunkCoord(maxBz.toDouble())
            for (cx in minCx..maxCx) {
                for (cz in minCz..maxCz) {
                    val arr = chunkIndex.get(ZoneBounds.packChunkKey(cx, cz)) ?: continue
                    for (zone in arr) {
                        candidates[zone.zoneId] = zone
                    }
                }
            }
        }
        return candidates.values
    }

    fun allowSpongeAbsorb(level: Level, spongePos: BlockPos): Boolean {
        if (level.isClientSide) return true
        val dimId = dimId(level)
        val sx = spongePos.x + 0.5
        val sy = spongePos.y + 0.5
        val sz = spongePos.z + 0.5
        val r = 6
        val minBx = spongePos.x - r
        val maxBx = spongePos.x + r
        val minBy = spongePos.y - r
        val maxBy = spongePos.y + r
        val minBz = spongePos.z - r
        val maxBz = spongePos.z + r
        val snapshot = ZoneRuntime.snapshotCache.snapshot()
        for (zone in findSpongeCandidateZones(snapshot, dimId, minBx, maxBx, minBz, maxBz)) {
            val b = zone.bounds
            if (b.maxBlockX < minBx || b.minBlockX > maxBx ||
                b.maxBlockY < minBy || b.minBlockY > maxBy ||
                b.maxBlockZ < minBz || b.minBlockZ > maxBz
            ) {
                continue
            }
            val cx = sx.coerceIn(b.minBlockX + 0.5, b.maxBlockX + 0.5)
            val cy = sy.coerceIn(b.minBlockY + 0.5, b.maxBlockY + 0.5)
            val cz = sz.coerceIn(b.minBlockZ + 0.5, b.maxBlockZ + 0.5)
            if (!ZoneRuntime.policyEvaluator.evaluateBoundaryCross(
                    dimId,
                    sx, sy, sz,
                    cx, cy, cz,
                    BoundaryActionKind.FLUID_FLOW
                ).allowed
            ) {
                return false
            }
        }
        val offsets = doubleArrayOf(-r.toDouble(), 0.0, r.toDouble())
        for (dx in offsets) {
            for (dy in offsets) {
                for (dz in offsets) {
                    if (dx == 0.0 && dy == 0.0 && dz == 0.0) continue
                    val ok = ZoneRuntime.policyEvaluator.evaluateBoundaryCross(
                        dimId,
                        sx, sy, sz,
                        sx + dx, sy + dy, sz + dz,
                        BoundaryActionKind.FLUID_FLOW
                    ).allowed
                    if (!ok) return false
                }
            }
        }
        return true
    }

    @JvmStatic
    fun allowMobGriefBlock(level: Level, pos: BlockPos): Boolean {
        if (level.isClientSide) return true
        val dimId = dimId(level)
        return ZoneRuntime.policyEvaluator.evaluateEnvironmentBlockModify(
            dimId,
            pos.x + 0.5, pos.y + 0.5, pos.z + 0.5
        ).allowed
    }

    fun allowHopperTransfer(level: Level, fromPos: BlockPos, toPos: BlockPos): Boolean {
        if (level.isClientSide) return true
        val dimId = dimId(level)
        val snapshot = ZoneRuntime.snapshotCache.snapshot()
        val virtualFallback = ZoneRuntime.snapshotCache.currentVirtualMothership()
        // O-08: Fast-path wilderness hoppers before calling level.getBlockState() for double-chest partners!
        // Check a 1-block margin (in case a connected double-chest half crosses a chunk border).
        val fromNearZone = snapshot.hasPotentialHopperZoneAt(dimId, fromPos.x, fromPos.z, virtualFallback) ||
            snapshot.hasPotentialHopperZoneAt(dimId, fromPos.x + 1, fromPos.z, virtualFallback) ||
            snapshot.hasPotentialHopperZoneAt(dimId, fromPos.x - 1, fromPos.z, virtualFallback) ||
            snapshot.hasPotentialHopperZoneAt(dimId, fromPos.x, fromPos.z + 1, virtualFallback) ||
            snapshot.hasPotentialHopperZoneAt(dimId, fromPos.x, fromPos.z - 1, virtualFallback)
        val toNearZone = snapshot.hasPotentialHopperZoneAt(dimId, toPos.x, toPos.z, virtualFallback) ||
            snapshot.hasPotentialHopperZoneAt(dimId, toPos.x + 1, toPos.z, virtualFallback) ||
            snapshot.hasPotentialHopperZoneAt(dimId, toPos.x - 1, toPos.z, virtualFallback) ||
            snapshot.hasPotentialHopperZoneAt(dimId, toPos.x, toPos.z + 1, virtualFallback) ||
            snapshot.hasPotentialHopperZoneAt(dimId, toPos.x, toPos.z - 1, virtualFallback)
        if (!fromNearZone && !toNearZone) {
            return true
        }
        val fromPartner = connectedDoubleChestPartner(level, fromPos)
        val toPartner = connectedDoubleChestPartner(level, toPos)
        val evaluator = ZoneRuntime.policyEvaluator
        if (!evaluator.evaluateBoundaryCross(dimId, fromPos.x + 0.5, fromPos.y + 0.5, fromPos.z + 0.5, toPos.x + 0.5, toPos.y + 0.5, toPos.z + 0.5, BoundaryActionKind.HOPPER_TRANSFER).allowed) {
            return false
        }
        if (fromPartner != null && !evaluator.evaluateBoundaryCross(dimId, fromPartner.x + 0.5, fromPartner.y + 0.5, fromPartner.z + 0.5, toPos.x + 0.5, toPos.y + 0.5, toPos.z + 0.5, BoundaryActionKind.HOPPER_TRANSFER).allowed) {
            return false
        }
        if (toPartner != null && !evaluator.evaluateBoundaryCross(dimId, fromPos.x + 0.5, fromPos.y + 0.5, fromPos.z + 0.5, toPartner.x + 0.5, toPartner.y + 0.5, toPartner.z + 0.5, BoundaryActionKind.HOPPER_TRANSFER).allowed) {
            return false
        }
        if (fromPartner != null && toPartner != null && !evaluator.evaluateBoundaryCross(dimId, fromPartner.x + 0.5, fromPartner.y + 0.5, fromPartner.z + 0.5, toPartner.x + 0.5, toPartner.y + 0.5, toPartner.z + 0.5, BoundaryActionKind.HOPPER_TRANSFER).allowed) {
            return false
        }
        return true
    }

    fun allowHopperSuck(level: Level, hopper: Hopper): Boolean {
        if (level.isClientSide) return true
        val dimId = dimId(level)
        if (hopper is MinecartHopper) {
            val hx = hopper.levelX
            val hy = hopper.levelY
            val hz = hopper.levelZ
            // Audit AUD-66: Fast-path wilderness hopper minecarts before 18-point boundary sweep.
            val snapshot = ZoneRuntime.snapshotCache.snapshot()
            val virtualFallback = ZoneRuntime.snapshotCache.currentVirtualMothership()
            val bx = kotlin.math.floor(hx).toInt()
            val bz = kotlin.math.floor(hz).toInt()
            val nearZone = snapshot.hasPotentialZoneAt(dimId, bx, bz, virtualFallback) ||
                snapshot.hasPotentialZoneAt(dimId, bx + 1, bz, virtualFallback) ||
                snapshot.hasPotentialZoneAt(dimId, bx - 1, bz, virtualFallback) ||
                snapshot.hasPotentialZoneAt(dimId, bx, bz + 1, virtualFallback) ||
                snapshot.hasPotentialZoneAt(dimId, bx, bz - 1, virtualFallback)
            if (!nearZone) return true
            // Audit AUD-11: Cover MinecartHopper's inflated ground-item suction box (+/-0.75 horizontal).
            return ZoneRuntime.policyEvaluator.evaluateHopperMinecartSuck(
                dimensionId = dimId,
                minX = hx - 0.75,
                minY = hy,
                minZ = hz - 0.75,
                maxX = hx + 0.75,
                maxY = hy + 1.5,
                maxZ = hz + 0.75,
                hopperX = hx,
                hopperY = hy,
                hopperZ = hz
            ).allowed
        }
        val hopperPos = BlockPos.containing(hopper.levelX, hopper.levelY, hopper.levelZ)
        val sourcePos = hopperPos.above()
        return allowHopperTransfer(level, sourcePos, hopperPos)
    }

    @JvmStatic
    fun allowProjectileImpact(projectile: Projectile, hitResult: HitResult): Boolean {
        val level = projectile.level()
        if (level.isClientSide) return true
        val dimId = dimId(level)
        val owner = projectile.owner as? ServerPlayer

        // Audit H-11 / AUD-16: Always prefer recorded launch origin & dimension over live owner position
        // to block safezone border-stepping and cross-dimension coordinate spoofing.
        val originDuck = (projectile as? SuitProjectileOriginDuck)?.takeIf { it.suitHasOrigin() }
        val fromX = originDuck?.suitOriginX() ?: owner?.x ?: projectile.x
        val fromY = originDuck?.suitOriginY() ?: owner?.y ?: projectile.y
        val fromZ = originDuck?.suitOriginZ() ?: owner?.z ?: projectile.z
        val fromDim = originDuck?.suitOriginDimension() ?: owner?.let { dimId(it.level()) } ?: dimId

        // Audit AUD-17: Only genuine siege projectiles count as SIEGE_EXPLOSION; exclude 0-damage snowballs/eggs/
        // wind-charges/ownerless non-siege dispenser spam and friendly guild owners from draining shields.
        val isSiegeProjectile = projectile is LargeFireball || projectile is WitherSkull
        val canDamageShield = isSiegeProjectile ||
            (owner != null && (projectile is AbstractArrow || projectile is ThrownTrident))

        fun isOwnerAdmin(): Boolean = owner != null && ZoneEnforcementController.isZoneAdmin(owner)

        fun maybeApplyProjectileShieldImpact(targetZone: prd.minecraft.suit.zone.ZoneRecord) {
            if (!canDamageShield || level !is ServerLevel) return
            if (owner != null && ZoneRuntime.policyEvaluator.isFriendlyToShieldRoot(owner.uuid, targetZone)) return
            if (ZoneRuntime.policyEvaluator.isOriginInProtectedSafezone(fromDim, fromX, fromY, fromZ)) return
            ZoneEnforcementController.handleShieldImpact(
                level = level,
                targetZone = targetZone,
                impactPos = hitResult.location,
                rawDamage = if (isSiegeProjectile) 14.0 else 6.0,
                kind = if (isSiegeProjectile) ZoneShieldDamageKind.SIEGE_EXPLOSION else ZoneShieldDamageKind.VANILLA_PROJECTILE,
                attacker = owner
            )
        }

        return when (hitResult) {
            is EntityHitResult -> {
                val target = hitResult.entity
                val boundary = if (fromDim == dimId) {
                    ZoneRuntime.policyEvaluator.evaluateBoundaryCross(
                        dimId,
                        fromX, fromY, fromZ,
                        target.x, target.y, target.z,
                        BoundaryActionKind.PROJECTILE_ENTRY
                    )
                } else {
                    ZoneRuntime.policyEvaluator.evaluateBoundaryCross(
                        dimId,
                        target.x + 1_000_000.0, target.y, target.z,
                        target.x, target.y, target.z,
                        BoundaryActionKind.PROJECTILE_ENTRY
                    )
                }
                if (!boundary.allowed) {
                    if (isOwnerAdmin()) return true
                    if (boundary.reason == "shield_absorbed" && boundary.zone != null) {
                        maybeApplyProjectileShieldImpact(boundary.zone)
                    }
                    return false
                }

                val damageDecision = ZoneRuntime.policyEvaluator.evaluateEntityDamage(
                    attackerUuid = owner?.uuid,
                    victimUuid = (target as? ServerPlayer)?.uuid,
                    attackerDim = fromDim,
                    attackerX = fromX,
                    attackerY = fromY,
                    attackerZ = fromZ,
                    victimDim = dimId,
                    victimX = target.x,
                    victimY = target.y,
                    victimZ = target.z,
                    isVictimPlayer = target is ServerPlayer,
                    isVictimNonHostile = ZoneEnforcementController.isNonHostileProtectedEntity(target),
                    victimTrespassZoneId = (target as? ServerPlayer)?.let { ZoneEnforcementController.trespassZoneIdOf(it.uuid) }
                )
                if (!damageDecision.allowed) {
                    if (isOwnerAdmin()) return true
                    if (damageDecision.reason == "shield_absorbed" && damageDecision.zone != null) {
                        maybeApplyProjectileShieldImpact(damageDecision.zone)
                    }
                    return false
                }
                true
            }
            is BlockHitResult -> {
                val hitPos = hitResult.blockPos
                val boundary = if (fromDim == dimId) {
                    ZoneRuntime.policyEvaluator.evaluateBoundaryCross(
                        dimId,
                        fromX, fromY, fromZ,
                        hitPos.x + 0.5, hitPos.y + 0.5, hitPos.z + 0.5,
                        BoundaryActionKind.PROJECTILE_ENTRY
                    )
                } else {
                    ZoneRuntime.policyEvaluator.evaluateBoundaryCross(
                        dimId,
                        hitPos.x + 1_000_000.5, hitPos.y + 0.5, hitPos.z + 0.5,
                        hitPos.x + 0.5, hitPos.y + 0.5, hitPos.z + 0.5,
                        BoundaryActionKind.PROJECTILE_ENTRY
                    )
                }
                if (!boundary.allowed) {
                    if (isOwnerAdmin()) return true
                    if (boundary.reason == "shield_absorbed" && boundary.zone != null) {
                        maybeApplyProjectileShieldImpact(boundary.zone)
                    }
                    // Audit H-11: Reject ALL denied projectile block impacts (arrows on buttons/targets/TNT/campfires/chorus flowers).
                    return false
                }
                true
            }
            else -> true
        }
    }

    /**
     * Recovers an allowed-pickup [ThrownTrident] into the thrower's inventory (falling back to a
     * `SERVER_ONLY` ground drop when full), marks pickup `DISALLOWED`, and discards the blocked projectile.
     */
    @JvmStatic
    fun handleBlockedProjectileHit(projectile: Projectile) {
        if (projectile is ThrownTrident && projectile.pickup == AbstractArrow.Pickup.ALLOWED) {
            val owner = projectile.owner as? ServerPlayer
            val stack = projectile.pickupItemStackOrigin
            if (owner != null && owner.isAlive && !stack.isEmpty) {
                val copy = stack.copy()
                if (!owner.inventory.add(copy)) {
                    owner.drop(copy, false, Prediction.SERVER_ONLY)
                }
                projectile.pickup = AbstractArrow.Pickup.DISALLOWED
            }
        }
        projectile.discard()
    }

    fun allowEnderPearlTeleport(
        player: ServerPlayer,
        targetPos: Vec3,
        targetDimensionId: String = dimId(player.level())
    ): Boolean {
        val combatTagged = CombatTagTracker.isPvpCombatTagged(player.uuid)
        val decision = ZoneRuntime.policyEvaluator.isZoneProtectedAgainstTeleport(
            playerUuid = player.uuid,
            dimensionId = targetDimensionId,
            toX = targetPos.x,
            toY = targetPos.y,
            toZ = targetPos.z,
            isPvpCombatTagged = combatTagged,
            isAdminBypass = false
        )
        if (!decision.allowed) {
            if (ZoneEnforcementController.isZoneAdmin(player)) return true
            SuitTelemetryApi.publishActionBar(
                player,
                SuitTelemetryApi.HudChannelPriority.CRITICAL_ALERT,
                2_000L,
                Component.literal(localizeZoneReason(decision.reason)).withStyle(ChatFormatting.YELLOW)
            )
        }
        return decision.allowed
    }

    fun allowChorusTeleport(player: ServerPlayer, diameter: Float): Boolean {
        val dimId = dimId(player.level())
        val combatTagged = CombatTagTracker.isPvpCombatTagged(player.uuid)
        // Check current point and 8 compass perimeter points at radius so chorus fruit cannot clip into protected/restricted zones.
        val radius = (diameter / 2.0).coerceAtLeast(1.0)
        val samples = listOf(
            0.0 to 0.0,
            radius to 0.0, -radius to 0.0, 0.0 to radius, 0.0 to -radius,
            radius * 0.7 to radius * 0.7, -radius * 0.7 to radius * 0.7,
            radius * 0.7 to -radius * 0.7, -radius * 0.7 to -radius * 0.7
        )
        for ((dx, dz) in samples) {
            val check = ZoneRuntime.policyEvaluator.isZoneProtectedAgainstTeleport(
                playerUuid = player.uuid,
                dimensionId = dimId,
                toX = player.x + dx,
                toY = player.y,
                toZ = player.z + dz,
                isPvpCombatTagged = combatTagged,
                isAdminBypass = false
            )
            if (!check.allowed) {
                if (ZoneEnforcementController.isZoneAdmin(player)) return true
                SuitTelemetryApi.publishActionBar(
                    player,
                    SuitTelemetryApi.HudChannelPriority.CRITICAL_ALERT,
                    2_000L,
                    Component.literal(localizeZoneReason(check.reason)).withStyle(ChatFormatting.YELLOW)
                )
                return false
            }
        }
        return true
    }

    /**
     * Exact 3D landing validation for `LivingEntity.checkPositionAndTeleport` (`H-12`), preventing vertical Y-drift
     * or arbitrary-diameter chorus/random teleports from landing inside protected or combat-locked zones.
     */
    fun allowExactRandomTeleport(player: ServerPlayer, toX: Double, toY: Double, toZ: Double): Boolean {
        val dimId = dimId(player.level())
        val combatTagged = CombatTagTracker.isPvpCombatTagged(player.uuid)
        val decision = ZoneRuntime.policyEvaluator.isZoneProtectedAgainstTeleport(
            playerUuid = player.uuid,
            dimensionId = dimId,
            toX = toX,
            toY = toY,
            toZ = toZ,
            isPvpCombatTagged = combatTagged,
            isAdminBypass = false
        )
        if (!decision.allowed) {
            if (ZoneEnforcementController.isZoneAdmin(player)) return true
            SuitTelemetryApi.publishActionBar(
                player,
                SuitTelemetryApi.HudChannelPriority.CRITICAL_ALERT,
                2_000L,
                Component.literal(localizeZoneReason(decision.reason)).withStyle(ChatFormatting.YELLOW)
            )
        }
        return decision.allowed
    }

    /**
     * Enforces container access & `WITHDRAW_ONLY` session activation when opening ANY mounted AbstractHorse
     * inventory (including non-chested Horse saddle/armor — `H-13`, `AUD-13`, `AUD-14`).
     */
    fun allowHorseInventoryOpen(player: ServerPlayer, horse: AbstractHorse): Boolean {
        val dimId = dimId(horse.level())
        val pos = horse.blockPosition()
        return when (val decision = ZoneRuntime.policyEvaluator.evaluateContainerAccess(
            actorUuid = player.uuid,
            dimensionId = dimId,
            bx = pos.x,
            by = pos.y,
            bz = pos.z,
            isAdminBypass = false
        )) {
            is ContainerAccessDecision.AllowFull -> {
                ZoneEnforcementController.clearWithdrawOnlySession(player.uuid)
                ZoneEnforcementController.trackOpenContainerSession(player.uuid, dimId, listOf(pos))
                true
            }
            is ContainerAccessDecision.AllowWithdrawOnly -> {
                ZoneEnforcementController.trackOpenContainerSession(player.uuid, dimId, listOf(pos))
                if (ZoneEnforcementController.isZoneAdmin(player)) {
                    ZoneEnforcementController.clearWithdrawOnlySession(player.uuid)
                    return true
                }
                ZoneEnforcementController.activateWithdrawOnlySession(
                    player.uuid,
                    ZoneEnforcementController.WithdrawOnlySession(
                        zoneId = decision.zone.zoneId,
                        leaseId = decision.leaseId,
                        graceEndsAt = decision.graceEndsAt
                    )
                )
                SuitTelemetryApi.publishActionBar(
                    player,
                    SuitTelemetryApi.HudChannelPriority.SHIELD_COMBAT,
                    2_000L,
                    Component.literal("임대 만료 유예 중입니다. 컨테이너에서 물품 회수만 가능합니다.")
                        .withStyle(ChatFormatting.GOLD)
                )
                true
            }
            is ContainerAccessDecision.Deny -> {
                if (ZoneEnforcementController.isZoneAdmin(player)) {
                    ZoneEnforcementController.clearWithdrawOnlySession(player.uuid)
                    ZoneEnforcementController.trackOpenContainerSession(player.uuid, dimId, listOf(pos))
                    return true
                }
                SuitTelemetryApi.publishActionBar(
                    player,
                    SuitTelemetryApi.HudChannelPriority.CRITICAL_ALERT,
                    2_000L,
                    Component.literal(localizeZoneReason(decision.reason)).withStyle(ChatFormatting.YELLOW)
                )
                false
            }
        }
    }

    /**
     * Enforces `ZoneFlag.ITEM_PICKUP_DROP` for ground pickup and player drops (`M-15`).
     */
    fun allowItemPickupDrop(player: ServerPlayer, x: Double, y: Double, z: Double, notify: Boolean = true): Boolean {
        val decision = ZoneRuntime.policyEvaluator.evaluateItemPickupDrop(
            actorUuid = player.uuid,
            dimensionId = dimId(player.level()),
            x = x,
            y = y,
            z = z,
            isAdminBypass = false
        )
        if (!decision.allowed) {
            if (ZoneEnforcementController.isZoneAdmin(player)) return true
            if (notify) {
                SuitTelemetryApi.publishActionBar(
                    player,
                    SuitTelemetryApi.HudChannelPriority.CRITICAL_ALERT,
                    2_000L,
                    Component.literal(localizeZoneReason(decision.reason)).withStyle(ChatFormatting.YELLOW)
                )
            }
        }
        return decision.allowed
    }

    fun isContainerClickAllowed(
        menu: AbstractContainerMenu,
        slotIndex: Int,
        inputType: ContainerInput,
        player: ServerPlayer
    ): Boolean {
        // Audit M-15: Enforce ITEM_PICKUP_DROP on inventory screen throws (Q / click outside container with carried item).
        if (inputType == ContainerInput.THROW || (slotIndex == -999 && !menu.carried.isEmpty)) {
            if (!allowItemPickupDrop(player, player.x, player.y, player.z, notify = true)) {
                return false
            }
        }
        // If player closed the container (back on inventoryMenu), auto-clear tracked sessions.
        if (menu === player.inventoryMenu) {
            ZoneEnforcementController.clearOpenContainerSessions(player.uuid)
            return true
        }
        val now = Instant.now()
        // Audit AUD-14 / INV-ZONE-002: Live re-evaluation of open container sessions catches ACTIVE -> EVICTION_GRACE/EXPIRED
        // transitions, immediate lease revocations, bans, or zone deletions while the GUI remains open.
        val tracked = ZoneEnforcementController.activeOpenContainerSession(player.uuid)
        if (tracked != null) {
            val reevaluated = ZoneEnforcementController.reevaluateOpenContainerSession(player, tracked, now)
            if (reevaluated == ZoneEnforcementController.OpenContainerVerdict.DENY_CLOSED) {
                return false
            }
        }
        val session = ZoneEnforcementController.activeWithdrawOnlySession(player.uuid) ?: return true
        // Immediately terminate open WITHDRAW_ONLY container when grace period elapses (INV-ZONE-002)
        if (!ZoneWithdrawOnlyGuard.isSessionActive(session.graceEndsAt, now)) {
            ZoneEnforcementController.clearOpenContainerSessions(player.uuid)
            player.closeContainer()
            SuitTelemetryApi.publishActionBar(
                player,
                SuitTelemetryApi.HudChannelPriority.CRITICAL_ALERT,
                3_000L,
                Component.literal("반출 유예 기간이 만료되어 컨테이너가 닫혔습니다.")
                    .withStyle(ChatFormatting.RED)
            )
            return false
        }
        val slot = menu.slots.getOrNull(slotIndex)
        val isContainerSlot = slot != null && slot.container !is Inventory
        val isCarriedNonEmpty = !menu.carried.isEmpty
        val allowed = ZoneWithdrawOnlyGuard.isClickAllowed(
            inputType = inputType,
            isContainerSlot = isContainerSlot,
            isCarriedNonEmpty = isCarriedNonEmpty
        )
        if (!allowed) {
            SuitTelemetryApi.publishActionBar(
                player,
                SuitTelemetryApi.HudChannelPriority.CRITICAL_ALERT,
                2_000L,
                Component.literal("임대 만료 유예 기간에는 컨테이너에서 꺼내기만 가능합니다.")
                    .withStyle(ChatFormatting.YELLOW)
            )
        }
        return allowed
    }
}
