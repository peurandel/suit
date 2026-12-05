package prd.minecraft.suit.zone.world

import net.minecraft.ChatFormatting
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.Container
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.animal.equine.AbstractChestedHorse
import net.minecraft.world.entity.animal.equine.AbstractHorse
import net.minecraft.world.entity.player.Inventory
import net.minecraft.world.entity.projectile.Projectile
import net.minecraft.world.entity.projectile.hurtingprojectile.AbstractHurtingProjectile
import net.minecraft.world.entity.projectile.throwableitemprojectile.AbstractThrownPotion
import net.minecraft.world.entity.vehicle.ContainerEntity
import net.minecraft.world.entity.vehicle.minecart.MinecartHopper
import net.minecraft.world.inventory.AbstractContainerMenu
import net.minecraft.world.inventory.ContainerInput
import net.minecraft.world.level.ClipContext
import net.minecraft.world.level.Level
import net.minecraft.world.level.LevelAccessor
import net.minecraft.world.level.block.ChestBlock
import net.minecraft.world.level.block.entity.Hopper
import net.minecraft.world.level.block.state.properties.ChestType
import net.minecraft.world.phys.BlockHitResult
import net.minecraft.world.phys.EntityHitResult
import net.minecraft.world.phys.HitResult
import net.minecraft.world.phys.Vec3
import prd.minecraft.suit.core.combat.CombatTagTracker
import prd.minecraft.suit.zone.BoundaryActionKind
import prd.minecraft.suit.zone.ContainerAccessDecision
import prd.minecraft.suit.zone.ZoneRuntime
import prd.minecraft.suit.zone.ZoneShieldDamageKind
import java.time.Instant
import java.util.UUID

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
}

/**
 * Static Mixin bridge for `:zone-protection` physical boundary & container guards (`INV-ZONE-001`, `INV-ZONE-005`).
 */
object ZoneBoundaryGuard {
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
        val dimId = level.dimension().identifier().toString()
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
        val dimId = level.dimension().identifier().toString()
        return ZoneRuntime.policyEvaluator.evaluateBoundaryCross(
            dimId,
            dispenserPos.x + 0.5, dispenserPos.y + 0.5, dispenserPos.z + 0.5,
            targetPos.x + 0.5, targetPos.y + 0.5, targetPos.z + 0.5,
            BoundaryActionKind.DISPENSER
        ).allowed
    }

    fun allowExplosionBlock(
        level: ServerLevel,
        center: Vec3,
        blockPos: BlockPos,
        radius: Double = 4.0,
        shieldedZonesHit: MutableSet<UUID> = HashSet()
    ): Boolean {
        val dimId = level.dimension().identifier().toString()
        val decision = ZoneRuntime.policyEvaluator.evaluateBoundaryCross(
            dimId,
            center.x, center.y, center.z,
            blockPos.x + 0.5, blockPos.y + 0.5, blockPos.z + 0.5,
            BoundaryActionKind.EXPLOSION_BLOCK
        )
        if (!decision.allowed && decision.reason == "shield_absorbed" && decision.zone != null) {
            val snapshot = ZoneRuntime.snapshotCache.snapshot()
            val rootId = ZoneRuntime.shieldCombatEngine.resolveShieldRoot(decision.zone, snapshot).zoneId
            if (shieldedZonesHit.add(rootId)) {
                ZoneEnforcementController.handleShieldImpact(
                    level = level,
                    targetZone = decision.zone,
                    impactPos = Vec3(blockPos.x + 0.5, blockPos.y + 0.5, blockPos.z + 0.5),
                    rawDamage = radius.coerceAtLeast(1.0) * 12.0,
                    kind = ZoneShieldDamageKind.SIEGE_EXPLOSION,
                    attacker = null
                )
            }
        }
        return decision.allowed
    }

    fun allowExplosionEntity(
        level: ServerLevel,
        center: Vec3,
        entity: Entity,
        radius: Double = 4.0,
        shieldedZonesHit: MutableSet<UUID> = HashSet()
    ): Boolean {
        val dimId = level.dimension().identifier().toString()
        val decision = ZoneRuntime.policyEvaluator.evaluateBoundaryCross(
            dimId,
            center.x, center.y, center.z,
            entity.x, entity.y, entity.z,
            BoundaryActionKind.EXPLOSION_ENTITY
        )
        if (!decision.allowed && decision.reason == "shield_absorbed" && decision.zone != null) {
            val snapshot = ZoneRuntime.snapshotCache.snapshot()
            val rootId = ZoneRuntime.shieldCombatEngine.resolveShieldRoot(decision.zone, snapshot).zoneId
            if (shieldedZonesHit.add(rootId)) {
                ZoneEnforcementController.handleShieldImpact(
                    level = level,
                    targetZone = decision.zone,
                    impactPos = entity.boundingBox.center,
                    rawDamage = radius.coerceAtLeast(1.0) * 12.0,
                    kind = ZoneShieldDamageKind.SIEGE_EXPLOSION,
                    attacker = null
                )
            }
        }
        return decision.allowed
    }

    fun allowFireAt(level: Level, pos: BlockPos): Boolean {
        if (level.isClientSide) return true
        val dimId = level.dimension().identifier().toString()
        return ZoneRuntime.policyEvaluator.evaluateBoundaryCross(
            dimId,
            pos.x + 0.5, pos.y + 0.5, pos.z + 0.5,
            pos.x + 0.5, pos.y + 0.5, pos.z + 0.5,
            BoundaryActionKind.FIRE_SPREAD
        ).allowed
    }

    fun allowFluidFlow(levelAccessor: LevelAccessor, fromPos: BlockPos, toPos: BlockPos): Boolean {
        val level = levelAccessor as? Level ?: return true
        if (level.isClientSide) return true
        val dimId = level.dimension().identifier().toString()
        return ZoneRuntime.policyEvaluator.evaluateBoundaryCross(
            dimId,
            fromPos.x + 0.5, fromPos.y + 0.5, fromPos.z + 0.5,
            toPos.x + 0.5, toPos.y + 0.5, toPos.z + 0.5,
            BoundaryActionKind.FLUID_FLOW
        ).allowed
    }

    fun allowSpongeAbsorb(level: Level, spongePos: BlockPos): Boolean {
        if (level.isClientSide) return true
        val dimId = level.dimension().identifier().toString()
        val sx = spongePos.x + 0.5
        val sy = spongePos.y + 0.5
        val sz = spongePos.z + 0.5
        val r = 6.0
        val offsets = doubleArrayOf(-r, 0.0, r)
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

    fun allowMobGriefBlock(level: Level, pos: BlockPos): Boolean {
        if (level.isClientSide) return true
        val dimId = level.dimension().identifier().toString()
        return ZoneRuntime.policyEvaluator.evaluateEnvironmentBlockModify(
            dimId,
            pos.x + 0.5, pos.y + 0.5, pos.z + 0.5
        ).allowed
    }

    fun allowHopperTransfer(level: Level, fromPos: BlockPos, toPos: BlockPos): Boolean {
        if (level.isClientSide) return true
        val dimId = level.dimension().identifier().toString()
        val snapshot = ZoneRuntime.snapshotCache.snapshot()
        val virtualFallback = ZoneRuntime.snapshotCache.currentVirtualMothership()
        // O-08: Fast-path wilderness hoppers before calling level.getBlockState() for double-chest partners!
        // Check a 1-block margin (in case a connected double-chest half crosses a chunk border).
        val fromNearZone = snapshot.hasPotentialZoneAt(dimId, fromPos.x, fromPos.z, virtualFallback) ||
            snapshot.hasPotentialZoneAt(dimId, fromPos.x + 1, fromPos.z, virtualFallback) ||
            snapshot.hasPotentialZoneAt(dimId, fromPos.x - 1, fromPos.z, virtualFallback) ||
            snapshot.hasPotentialZoneAt(dimId, fromPos.x, fromPos.z + 1, virtualFallback) ||
            snapshot.hasPotentialZoneAt(dimId, fromPos.x, fromPos.z - 1, virtualFallback)
        val toNearZone = snapshot.hasPotentialZoneAt(dimId, toPos.x, toPos.z, virtualFallback) ||
            snapshot.hasPotentialZoneAt(dimId, toPos.x + 1, toPos.z, virtualFallback) ||
            snapshot.hasPotentialZoneAt(dimId, toPos.x - 1, toPos.z, virtualFallback) ||
            snapshot.hasPotentialZoneAt(dimId, toPos.x, toPos.z + 1, virtualFallback) ||
            snapshot.hasPotentialZoneAt(dimId, toPos.x, toPos.z - 1, virtualFallback)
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
        if (hopper is MinecartHopper) {
            val dimId = level.dimension().identifier().toString()
            val hx = hopper.levelX
            val hy = hopper.levelY
            val hz = hopper.levelZ
            return ZoneRuntime.policyEvaluator.evaluateHopperMinecartSuck(
                dimensionId = dimId,
                minX = hx - 0.5,
                minY = hy,
                minZ = hz - 0.5,
                maxX = hx + 0.5,
                maxY = hy + 1.5,
                maxZ = hz + 0.5,
                hopperX = hx,
                hopperY = hy,
                hopperZ = hz
            ).allowed
        }
        val hopperPos = BlockPos.containing(hopper.levelX, hopper.levelY, hopper.levelZ)
        val sourcePos = hopperPos.above()
        return allowHopperTransfer(level, sourcePos, hopperPos)
    }

    fun allowProjectileImpact(projectile: Projectile, hitResult: HitResult): Boolean {
        val level = projectile.level()
        if (level.isClientSide) return true
        val dimId = level.dimension().identifier().toString()
        val owner = projectile.owner as? ServerPlayer
        if (owner != null && ZoneEnforcementController.isZoneAdmin(owner)) return true

        // Audit H-11: Use recorded launch origin when owner == null (dispenser/mob/offline shooter) so exterior
        // shots never masquerade as interior sameDome shots against SHIELD_ENGAGED.
        val originDuck = (projectile as? SuitProjectileOriginDuck)?.takeIf { it.suitHasOrigin() }
        val fromX = owner?.x ?: originDuck?.suitOriginX() ?: projectile.x
        val fromY = owner?.y ?: originDuck?.suitOriginY() ?: projectile.y
        val fromZ = owner?.z ?: originDuck?.suitOriginZ() ?: projectile.z
        val isSiegeProjectile = projectile is AbstractHurtingProjectile

        return when (hitResult) {
            is EntityHitResult -> {
                val target = hitResult.entity
                val boundary = ZoneRuntime.policyEvaluator.evaluateBoundaryCross(
                    dimId,
                    fromX, fromY, fromZ,
                    target.x, target.y, target.z,
                    BoundaryActionKind.PROJECTILE_ENTRY
                )
                if (!boundary.allowed) {
                    if (boundary.reason == "shield_absorbed" && boundary.zone != null && level is ServerLevel) {
                        ZoneEnforcementController.handleShieldImpact(
                            level = level,
                            targetZone = boundary.zone,
                            impactPos = hitResult.location,
                            rawDamage = if (isSiegeProjectile) 14.0 else 6.0,
                            kind = if (isSiegeProjectile) ZoneShieldDamageKind.SIEGE_EXPLOSION else ZoneShieldDamageKind.VANILLA_PROJECTILE,
                            attacker = owner
                        )
                    }
                    return false
                }

                val damageDecision = ZoneRuntime.policyEvaluator.evaluateEntityDamage(
                    attackerUuid = owner?.uuid,
                    victimUuid = (target as? ServerPlayer)?.uuid,
                    attackerDim = owner?.level()?.dimension()?.identifier()?.toString() ?: dimId,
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
                if (!damageDecision.allowed && damageDecision.reason == "shield_absorbed" && damageDecision.zone != null && level is ServerLevel) {
                    ZoneEnforcementController.handleShieldImpact(
                        level = level,
                        targetZone = damageDecision.zone,
                        impactPos = hitResult.location,
                        rawDamage = if (isSiegeProjectile) 14.0 else 6.0,
                        kind = if (isSiegeProjectile) ZoneShieldDamageKind.SIEGE_EXPLOSION else ZoneShieldDamageKind.VANILLA_PROJECTILE,
                        attacker = owner
                    )
                }
                damageDecision.allowed
            }
            is BlockHitResult -> {
                val hitPos = hitResult.blockPos
                val boundary = ZoneRuntime.policyEvaluator.evaluateBoundaryCross(
                    dimId,
                    fromX, fromY, fromZ,
                    hitPos.x + 0.5, hitPos.y + 0.5, hitPos.z + 0.5,
                    BoundaryActionKind.PROJECTILE_ENTRY
                )
                if (!boundary.allowed) {
                    if (boundary.reason == "shield_absorbed" && boundary.zone != null && level is ServerLevel) {
                        ZoneEnforcementController.handleShieldImpact(
                            level = level,
                            targetZone = boundary.zone,
                            impactPos = hitResult.location,
                            rawDamage = if (isSiegeProjectile) 14.0 else 6.0,
                            kind = if (isSiegeProjectile) ZoneShieldDamageKind.SIEGE_EXPLOSION else ZoneShieldDamageKind.VANILLA_PROJECTILE,
                            attacker = owner
                        )
                    }
                    // Audit H-11: Reject ALL denied projectile block impacts (arrows on buttons/targets/TNT/campfires/chorus flowers).
                    return false
                }
                true
            }
            else -> true
        }
    }

    fun allowEnderPearlTeleport(
        player: ServerPlayer,
        targetPos: Vec3,
        targetDimensionId: String = player.level().dimension().identifier().toString()
    ): Boolean {
        if (ZoneEnforcementController.isZoneAdmin(player)) return true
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
            player.sendOverlayMessage(Component.literal("[Zone] ${decision.reason}").withStyle(ChatFormatting.YELLOW))
        }
        return decision.allowed
    }

    fun allowChorusTeleport(player: ServerPlayer, diameter: Float): Boolean {
        if (ZoneEnforcementController.isZoneAdmin(player)) return true
        val dimId = player.level().dimension().identifier().toString()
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
                player.sendOverlayMessage(Component.literal("[Zone] ${check.reason}").withStyle(ChatFormatting.YELLOW))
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
        if (ZoneEnforcementController.isZoneAdmin(player)) return true
        val dimId = player.level().dimension().identifier().toString()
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
            player.sendOverlayMessage(Component.literal("[Zone] ${decision.reason}").withStyle(ChatFormatting.YELLOW))
        }
        return decision.allowed
    }

    /**
     * Enforces container access & `WITHDRAW_ONLY` session activation when opening a mounted horse/donkey/mule/llama
     * inventory directly via `ServerPlayer.openHorseInventory` (`H-13`).
     */
    fun allowHorseInventoryOpen(player: ServerPlayer, horse: AbstractHorse): Boolean {
        if (horse !is AbstractChestedHorse) return true
        val isAdmin = ZoneEnforcementController.isZoneAdmin(player)
        if (isAdmin) return true
        val dimId = horse.level().dimension().identifier().toString()
        return when (val decision = ZoneRuntime.policyEvaluator.evaluateContainerAccess(
            actorUuid = player.uuid,
            dimensionId = dimId,
            bx = horse.blockX,
            by = horse.blockY,
            bz = horse.blockZ,
            isAdminBypass = false
        )) {
            is ContainerAccessDecision.AllowFull -> {
                ZoneEnforcementController.clearWithdrawOnlySession(player.uuid)
                true
            }
            is ContainerAccessDecision.AllowWithdrawOnly -> {
                ZoneEnforcementController.activateWithdrawOnlySession(
                    player.uuid,
                    ZoneEnforcementController.WithdrawOnlySession(
                        zoneId = decision.zone.zoneId,
                        leaseId = decision.leaseId,
                        graceEndsAt = decision.graceEndsAt
                    )
                )
                player.sendOverlayMessage(
                    Component.literal("[Zone] 반출 유예 모드(WITHDRAW_ONLY): 컨테이너에서 물품 회수만 가능합니다.")
                        .withStyle(ChatFormatting.GOLD)
                )
                true
            }
            is ContainerAccessDecision.Deny -> {
                player.sendOverlayMessage(Component.literal("[Zone] ${decision.reason}").withStyle(ChatFormatting.YELLOW))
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
            dimensionId = player.level().dimension().identifier().toString(),
            x = x,
            y = y,
            z = z,
            isAdminBypass = ZoneEnforcementController.isZoneAdmin(player)
        )
        if (!decision.allowed && notify) {
            player.sendOverlayMessage(Component.literal("[Zone] ${decision.reason}").withStyle(ChatFormatting.YELLOW))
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
        val session = ZoneEnforcementController.activeWithdrawOnlySession(player.uuid) ?: return true
        // If player closed the grace container (back on inventoryMenu), auto-clear session
        if (menu === player.inventoryMenu) {
            ZoneEnforcementController.clearWithdrawOnlySession(player.uuid)
            return true
        }
        // Immediately terminate open WITHDRAW_ONLY container when grace period elapses (INV-ZONE-002)
        if (!ZoneWithdrawOnlyGuard.isSessionActive(session.graceEndsAt, Instant.now())) {
            ZoneEnforcementController.clearWithdrawOnlySession(player.uuid)
            player.closeContainer()
            player.sendOverlayMessage(
                Component.literal("[Zone] 반출 유예 기간이 만료되어 컨테이너가 닫혔습니다.")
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
            player.sendOverlayMessage(
                Component.literal("[Zone] 반출 유예(WITHDRAW_ONLY) 기간에는 컨테이너에서 꺼내기만 가능합니다.")
                    .withStyle(ChatFormatting.YELLOW)
            )
        }
        return allowed
    }
}
