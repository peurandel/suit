package prd.minecraft.suit.zone.world

import kotlinx.coroutines.launch
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents
import net.fabricmc.fabric.api.event.player.AttackEntityCallback
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents
import net.fabricmc.fabric.api.event.player.UseBlockCallback
import net.fabricmc.fabric.api.event.player.UseEntityCallback
import net.fabricmc.fabric.api.event.player.UseItemCallback
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents
import net.minecraft.ChatFormatting
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.particles.ParticleTypes
import net.minecraft.core.registries.Registries
import net.minecraft.network.chat.Component
import net.minecraft.resources.Identifier
import net.minecraft.resources.ResourceKey
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerBossEvent
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.server.permissions.Permissions
import net.minecraft.sounds.SoundEvents
import net.minecraft.sounds.SoundSource
import net.minecraft.tags.BlockTags
import net.minecraft.tags.DamageTypeTags
import net.minecraft.tags.ItemTags
import net.minecraft.world.BossEvent
import net.minecraft.world.Container
import net.minecraft.world.InteractionResult
import net.minecraft.world.MenuProvider
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.OwnableEntity
import net.minecraft.world.entity.animal.equine.AbstractChestedHorse
import net.minecraft.world.entity.animal.equine.AbstractHorse
import net.minecraft.world.entity.animal.golem.IronGolem
import net.minecraft.world.entity.decoration.ArmorStand
import net.minecraft.world.entity.decoration.ItemFrame
import net.minecraft.world.entity.monster.Enemy
import net.minecraft.world.entity.npc.villager.AbstractVillager
import net.minecraft.world.entity.player.Inventory
import net.minecraft.world.entity.projectile.Projectile
import net.minecraft.world.entity.projectile.hurtingprojectile.AbstractHurtingProjectile
import net.minecraft.world.entity.projectile.throwableitemprojectile.AbstractThrownPotion
import net.minecraft.world.entity.vehicle.ContainerEntity
import net.minecraft.world.entity.vehicle.minecart.MinecartHopper
import net.minecraft.world.inventory.AbstractContainerMenu
import net.minecraft.world.inventory.ContainerInput
import net.minecraft.world.item.ArmorStandItem
import net.minecraft.world.item.BlockItem
import net.minecraft.world.item.BoatItem
import net.minecraft.world.item.BoneMealItem
import net.minecraft.world.item.BottleItem
import net.minecraft.world.item.BrushItem
import net.minecraft.world.item.BucketItem
import net.minecraft.world.item.DyeItem
import net.minecraft.world.item.EndCrystalItem
import net.minecraft.world.item.EnderEyeItem
import net.minecraft.world.item.FireChargeItem
import net.minecraft.world.item.FireworkRocketItem
import net.minecraft.world.item.FlintAndSteelItem
import net.minecraft.world.item.GlowInkSacItem
import net.minecraft.world.item.HangingEntityItem
import net.minecraft.world.item.HoneycombItem
import net.minecraft.world.item.InkSacItem
import net.minecraft.world.item.ItemFrameItem
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.LeadItem
import net.minecraft.world.item.MinecartItem
import net.minecraft.world.item.MobBucketItem
import net.minecraft.world.item.NameTagItem
import net.minecraft.world.item.PlaceOnWaterBlockItem
import net.minecraft.world.item.PotionItem
import net.minecraft.world.item.ShearsItem
import net.minecraft.world.item.SolidBucketItem
import net.minecraft.world.item.SpawnEggItem
import net.minecraft.world.item.WindChargeItem
import net.minecraft.world.level.ClipContext
import net.minecraft.world.level.Level
import net.minecraft.world.level.LevelAccessor
import net.minecraft.world.level.block.entity.Hopper
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.ChestBlock
import net.minecraft.world.level.block.DoorBlock
import net.minecraft.world.level.block.FenceGateBlock
import net.minecraft.world.level.block.StainedGlassBlock
import net.minecraft.world.level.block.StainedGlassPaneBlock
import net.minecraft.world.level.block.TrapDoorBlock
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.block.state.properties.ChestType
import net.minecraft.world.phys.BlockHitResult
import net.minecraft.world.phys.EntityHitResult
import net.minecraft.world.phys.HitResult
import net.minecraft.world.phys.Vec3
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.combat.CombatTagTracker
import prd.minecraft.suit.core.module.getCapability
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.zone.ZoneSuitEnforcementHook
import prd.minecraft.suit.social.SocialRuntime
import prd.minecraft.suit.zone.BoundaryActionKind
import prd.minecraft.suit.zone.ContainerAccessDecision
import prd.minecraft.suit.zone.EntryDecision
import prd.minecraft.suit.zone.ShieldBatteryCostProvider
import prd.minecraft.suit.zone.TrespassPolicy
import prd.minecraft.suit.zone.VirtualMothershipFallback
import prd.minecraft.suit.zone.ZoneOperationalState
import prd.minecraft.suit.zone.ZoneRecord
import prd.minecraft.suit.zone.ZoneRuntime
import prd.minecraft.suit.zone.ZoneShieldDamageKind
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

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

/**
 * Server-thread runtime enforcement controller for `:zone-protection` (`ADR-016`, `C-2`, `H-10`).
 */
object ZoneEnforcementController {
    data class WithdrawOnlySession(
        val zoneId: UUID,
        val leaseId: UUID,
        val graceEndsAt: Instant
    )

    private data class SafePos(val dimId: String, val x: Double, val y: Double, val z: Double)
    private data class TrespassTracker(val zoneId: UUID, val deadlineMs: Long)

    private const val FLIGHT_DISARM_FALL_GRACE_MS: Long = 5_000L
    private const val ACTIONBAR_WARN_COOLDOWN_MS: Long = 1_500L
    private const val SHIELD_BOSSBAR_RANGE_BLOCKS: Double = 64.0

    private val lastSafePos = ConcurrentHashMap<UUID, SafePos>()
    private val lastPrimaryZoneId = ConcurrentHashMap<UUID, UUID>()
    private val trespassTrackers = ConcurrentHashMap<UUID, TrespassTracker>()
    private val markedTrespassers = ConcurrentHashMap<UUID, UUID>() // playerUuid -> zoneId
    private val withdrawOnlySessions = ConcurrentHashMap<UUID, WithdrawOnlySession>()
    private val flightDisarmFallGraceUntilMs = ConcurrentHashMap<UUID, Long>()
    private val activeVisualizersUntilMs = ConcurrentHashMap<UUID, Long>()
    private val lastWarnMs = ConcurrentHashMap<UUID, Long>()
    private val shieldBossBars = ConcurrentHashMap<UUID, ServerBossEvent>() // rootZoneId -> BossBar

    fun isZoneAdmin(player: ServerPlayer): Boolean {
        val perms = player.permissions()
        return perms.hasPermission(Permissions.COMMANDS_GAMEMASTER) ||
            perms.hasPermission(Permissions.COMMANDS_ADMIN)
    }

    fun isNonHostileProtectedEntity(entity: Entity): Boolean {
        if (entity is ServerPlayer) return false
        if (entity is AbstractVillager || entity is IronGolem || entity is ArmorStand || entity is ItemFrame || entity is OwnableEntity) {
            return true
        }
        return entity !is Enemy
    }

    /**
     * Hull-preserving siege breachable block classification (`ADR-016`):
     * Glass, panes, doors, trapdoors, fences, wooden planks/gates are breachable during `BREACHED`;
     * structural hull blocks (stone, iron, obsidian, deepslate, concrete, copper, etc.) remain protected.
     */
    fun isBreachableBlock(state: BlockState): Boolean {
        val block = state.block
        if (block == Blocks.GLASS || block == Blocks.TINTED_GLASS || block == Blocks.GLASS_PANE ||
            block is StainedGlassBlock || block is StainedGlassPaneBlock ||
            block is DoorBlock || block is TrapDoorBlock || block is FenceGateBlock
        ) {
            return true
        }
        return state.`is`(BlockTags.PLANKS) ||
            state.`is`(BlockTags.WOODEN_DOORS) ||
            state.`is`(BlockTags.WOODEN_TRAPDOORS) ||
            state.`is`(BlockTags.WOODEN_FENCES) ||
            state.`is`(BlockTags.FENCE_GATES)
    }

    fun isMarkedTrespasser(playerUuid: UUID): Boolean = markedTrespassers.containsKey(playerUuid)

    fun trespassZoneIdOf(playerUuid: UUID): UUID? = markedTrespassers[playerUuid]

    fun activeWithdrawOnlySession(playerUuid: UUID): WithdrawOnlySession? = withdrawOnlySessions[playerUuid]

    fun clearWithdrawOnlySession(playerUuid: UUID) {
        withdrawOnlySessions.remove(playerUuid)
    }

    fun activateWithdrawOnlySession(playerUuid: UUID, session: WithdrawOnlySession) {
        withdrawOnlySessions[playerUuid] = session
    }

    fun enableBoundaryView(playerUuid: UUID, durationSeconds: Int = 30) {
        val clamped = durationSeconds.coerceIn(5, 120)
        activeVisualizersUntilMs[playerUuid] = System.currentTimeMillis() + clamped * 1_000L
    }

    fun disableBoundaryView(playerUuid: UUID) {
        activeVisualizersUntilMs.remove(playerUuid)
    }

    fun isBoundaryViewActive(playerUuid: UUID): Boolean {
        val until = activeVisualizersUntilMs[playerUuid] ?: return false
        return System.currentTimeMillis() < until
    }

    /**
     * Resets all in-memory enforcement trackers and BossBars on server shutdown (`H-10`, lifecycle hygiene).
     */
    fun clearAllState() {
        lastSafePos.clear()
        lastPrimaryZoneId.clear()
        trespassTrackers.clear()
        markedTrespassers.clear()
        withdrawOnlySessions.clear()
        flightDisarmFallGraceUntilMs.clear()
        activeVisualizersUntilMs.clear()
        lastWarnMs.clear()
        for (bar in shieldBossBars.values) {
            bar.removeAllPlayers()
        }
        shieldBossBars.clear()
    }

    /**
     * Channels an absorbed hostile strike into a zone's Protoss Plasma Shield (`ADR-016`):
     * - Deducts live Shield HP lock-free on the server thread with SF weapon-tier multipliers.
     * - Emits plasma ripple particles, audio feedback, and ActionBar HP gauge to the attacker.
     * - On exact `> 0 -> 0` collapse, broadcasts collapse warning and triggers async DB `BREACHED` transition.
     */
    fun handleShieldImpact(
        level: ServerLevel,
        targetZone: ZoneRecord,
        impactPos: Vec3,
        rawDamage: Double,
        kind: ZoneShieldDamageKind,
        attacker: ServerPlayer?
    ) {
        val impact = ZoneRuntime.shieldCombatEngine.absorbHostileHit(
            targetZone = targetZone,
            rawDamage = rawDamage,
            kind = kind,
            evaluator = ZoneRuntime.policyEvaluator
        )
        if (!impact.absorbed || impact.zone == null) return
        val root = impact.zone

        level.sendParticles(ParticleTypes.ELECTRIC_SPARK, impactPos.x, impactPos.y, impactPos.z, 12, 0.35, 0.35, 0.35, 0.08)
        level.sendParticles(ParticleTypes.SOUL_FIRE_FLAME, impactPos.x, impactPos.y, impactPos.z, 5, 0.25, 0.25, 0.25, 0.02)

        if (impact.collapsedToBreached) {
            level.playSound(null, impactPos.x, impactPos.y, impactPos.z, SoundEvents.BEACON_DEACTIVATE, SoundSource.BLOCKS, 1.5f, 0.6f)
            level.playSound(null, impactPos.x, impactPos.y, impactPos.z, SoundEvents.GLASS_BREAK, SoundSource.BLOCKS, 1.5f, 0.7f)
            val collapseMsg = Component.literal(
                "[SHIELD COLLAPSE] [${root.displayName}] 프로토스 방어막이 붕괴되었습니다! (BREACHED — 30초 재가동 락아웃)"
            ).withStyle(ChatFormatting.RED)
            for (nearby in level.players()) {
                if (nearby.distanceToSqr(impactPos) <= 96.0 * 96.0) {
                    nearby.sendSystemMessage(collapseMsg)
                    nearby.sendOverlayMessage(collapseMsg)
                }
            }
            val handle = DatabaseManager.handleOrNull()
            if (handle == null || SuitCoreRuntime.isShuttingDown) {
                ZoneRuntime.shieldCombatEngine.markCollapseFailed(root.zoneId)
            } else {
                SuitCoreRuntime.ioScope.launch {
                    val persisted = runCatching {
                        ZoneRuntime.createService(handle).collapseShieldToBreached(root.zoneId).success
                    }.onFailure { ex ->
                        SuitCoreRuntime.logger.error("Failed to persist shield collapse for zone {}", root.zoneKey, ex)
                    }.getOrDefault(false)
                    if (!persisted) {
                        ZoneRuntime.shieldCombatEngine.markCollapseFailed(root.zoneId)
                    }
                }
            }
        } else {
            level.playSound(null, impactPos.x, impactPos.y, impactPos.z, SoundEvents.RESPAWN_ANCHOR_CHARGE, SoundSource.BLOCKS, 0.65f, 1.6f)
            if (attacker != null) {
                val pct = if (impact.maxHp > 0L) (impact.remainingHp * 100L / impact.maxHp) else 0L
                val msg = if (impact.damageDealt == 0L && impact.maxHp > 0L) {
                    "[SHIELD] ${root.displayName}: 과충전 무적 방어막 (${impact.remainingHp}/${impact.maxHp})"
                } else {
                    "[SHIELD] ${root.displayName}: ${impact.remainingHp}/${impact.maxHp} HP (${pct}%) [-${impact.damageDealt}]"
                }
                attacker.sendOverlayMessage(Component.literal(msg).withStyle(ChatFormatting.AQUA))
            }
        }
    }

    fun bindMothershipFallbackBridge() {
        ZoneRuntime.snapshotCache.setVirtualMothershipProvider {
            val params = DynamicParameterRegistry.snapshot()
            val cfg = params.safezone
            VirtualMothershipFallback(
                enabled = cfg.enabled,
                dimensionId = cfg.dimensionId,
                centerX = cfg.centerX,
                centerZ = cfg.centerZ,
                radius = cfg.radius,
                protectBlocks = params.safezoneProtectBlocks
            )
        }
        ZoneRuntime.shieldBatteryCostProvider = ShieldBatteryCostProvider { _, hp ->
            val perHp = DynamicParameterRegistry.snapshot().shieldCoinPerHp.coerceAtLeast(0L)
            Math.multiplyExact(hp, perHp)
        }
    }

    fun register() {
        bindMothershipFallbackBridge()

        // 1. Block break protection (hull preservation, EVICTION_GRACE, RBAC/ACL, Protoss Shield absorption)
        PlayerBlockBreakEvents.BEFORE.register { level, player, pos, state, _ ->
            if (player !is ServerPlayer) return@register true
            val dimId = level.dimension().identifier().toString()
            val decision = ZoneRuntime.policyEvaluator.evaluateBlockBreak(
                actorUuid = player.uuid,
                dimensionId = dimId,
                bx = pos.x,
                by = pos.y,
                bz = pos.z,
                isBreachableBlock = isBreachableBlock(state),
                isAdminBypass = isZoneAdmin(player)
            )
            if (!decision.allowed) {
                if (decision.reason == "shield_absorbed" && decision.zone != null && level is ServerLevel) {
                    handleShieldImpact(
                        level = level,
                        targetZone = decision.zone,
                        impactPos = Vec3(pos.x + 0.5, pos.y + 0.5, pos.z + 0.5),
                        rawDamage = 4.0,
                        kind = ZoneShieldDamageKind.MELEE_OR_BLOCK,
                        attacker = player
                    )
                } else {
                    warnPlayer(player, decision.reason)
                }
                return@register false
            }
            true
        }

        // 2. Container access (WITHDRAW_ONLY + mutual landlord guard + double-chest boundary checks), world modification & interaction
        UseBlockCallback.EVENT.register { player, level, hand, hitResult ->
            if (level.isClientSide || player !is ServerPlayer) return@register InteractionResult.PASS
            val pos = hitResult.blockPos
            val dimId = level.dimension().identifier().toString()
            val isAdmin = isZoneAdmin(player)
            val blockEntity = level.getBlockEntity(pos)
            val state = level.getBlockState(pos)

            // Personal Ender Chest is player-private (not lootable guild storage); still subject to INTERACT below.
            val isContainerBlock = (blockEntity is Container || blockEntity is MenuProvider) &&
                state.block != Blocks.ENDER_CHEST

            val skipsBlockUse = ZoneWithdrawOnlyGuard.shouldSkipBlockUseWhenSneaking(
                isSecondaryUseActive = player.isSecondaryUseActive,
                isMainHandEmpty = player.mainHandItem.isEmpty,
                isOffHandEmpty = player.offhandItem.isEmpty
            )

            if (isContainerBlock && !skipsBlockUse) {
                // Inspect BOTH halves of a double chest so straddling a subzone boundary cannot bypass protection (H-8)
                val checkPositions = listOfNotNull(pos, ZoneBoundaryGuard.connectedDoubleChestPartner(level, pos))
                var strictestWithdrawOnly: ContainerAccessDecision.AllowWithdrawOnly? = null
                for (cPos in checkPositions) {
                    when (val decision = ZoneRuntime.policyEvaluator.evaluateContainerAccess(
                        actorUuid = player.uuid,
                        dimensionId = dimId,
                        bx = cPos.x,
                        by = cPos.y,
                        bz = cPos.z,
                        isAdminBypass = isAdmin
                    )) {
                        is ContainerAccessDecision.Deny -> {
                            warnPlayer(player, decision.reason)
                            return@register InteractionResult.FAIL
                        }
                        is ContainerAccessDecision.AllowWithdrawOnly -> {
                            if (strictestWithdrawOnly == null || decision.graceEndsAt.isBefore(strictestWithdrawOnly.graceEndsAt)) {
                                strictestWithdrawOnly = decision
                            }
                        }
                        is ContainerAccessDecision.AllowFull -> Unit
                    }
                }
                if (strictestWithdrawOnly != null) {
                    // Audit H-13: Non-MenuProvider containers (DecoratedPot, ChiseledBookShelf, Jukebox, etc.) accept
                    // direct right-click item insertion without opening a menu; block insertion during WITHDRAW_ONLY!
                    if (blockEntity !is MenuProvider && !player.getItemInHand(hand).isEmpty) {
                        warnPlayer(player, "[Zone] 반출 유예(WITHDRAW_ONLY) 기간에는 물품을 넣을 수 없습니다.")
                        return@register InteractionResult.FAIL
                    }
                    withdrawOnlySessions[player.uuid] = WithdrawOnlySession(
                        zoneId = strictestWithdrawOnly.zone.zoneId,
                        leaseId = strictestWithdrawOnly.leaseId,
                        graceEndsAt = strictestWithdrawOnly.graceEndsAt
                    )
                    player.sendOverlayMessage(
                        Component.literal("[Zone] 반출 유예 모드(WITHDRAW_ONLY): 컨테이너에서 물품 회수만 가능합니다.")
                            .withStyle(ChatFormatting.GOLD)
                    )
                    return@register InteractionResult.PASS
                } else {
                    withdrawOnlySessions.remove(player.uuid)
                    return@register InteractionResult.PASS
                }
            }

            // World-modifying item check (BlockItem, buckets, flint & steel, crystals, armor stands, boats, minecarts, tools, etc. — C-2)
            val heldStack = player.getItemInHand(hand)
            if (isWorldModifyingItem(heldStack)) {
                val placePos = pos.relative(hitResult.direction)
                val targetDecision = ZoneRuntime.policyEvaluator.evaluateBlockPlace(
                    actorUuid = player.uuid,
                    dimensionId = dimId,
                    bx = pos.x,
                    by = pos.y,
                    bz = pos.z,
                    isAdminBypass = isAdmin
                )
                if (!targetDecision.allowed) {
                    warnPlayer(player, targetDecision.reason)
                    return@register InteractionResult.FAIL
                }
                val placeDecision = ZoneRuntime.policyEvaluator.evaluateBlockPlace(
                    actorUuid = player.uuid,
                    dimensionId = dimId,
                    bx = placePos.x,
                    by = placePos.y,
                    bz = placePos.z,
                    isAdminBypass = isAdmin
                )
                if (!placeDecision.allowed) {
                    warnPlayer(player, placeDecision.reason)
                    return@register InteractionResult.FAIL
                }
            }

            // General block interaction (doors, levers, buttons, ender chest, etc.)
            val interactDecision = ZoneRuntime.policyEvaluator.evaluateInteract(
                actorUuid = player.uuid,
                dimensionId = dimId,
                bx = pos.x,
                by = pos.y,
                bz = pos.z,
                isAdminBypass = isAdmin
            )
            if (!interactDecision.allowed) {
                warnPlayer(player, interactDecision.reason)
                return@register InteractionResult.FAIL
            }
            InteractionResult.PASS
        }

        // 2b. Fluid / raycast world-modifying item use (BucketItem, BoatItem, PlaceOnWaterBlockItem, BottleItem — C-2, M-15)
        UseItemCallback.EVENT.register { player, level, hand ->
            if (level.isClientSide || player !is ServerPlayer) return@register InteractionResult.PASS
            val heldStack = player.getItemInHand(hand)
            if (heldStack.isEmpty) return@register InteractionResult.PASS
            val item = heldStack.item
            if (item !is BucketItem &&
                item !is MobBucketItem &&
                item !is SolidBucketItem &&
                item !is BoatItem &&
                item !is PlaceOnWaterBlockItem &&
                item !is BottleItem
            ) {
                return@register InteractionResult.PASS
            }
            val isAdmin = isZoneAdmin(player)
            if (isAdmin) return@register InteractionResult.PASS

            val reach = player.blockInteractionRange().coerceAtLeast(5.0)
            val eye = player.eyePosition
            val end = eye.add(player.lookAngle.scale(reach))
            val hit = level.clip(ClipContext(eye, end, ClipContext.Block.OUTLINE, ClipContext.Fluid.SOURCE_ONLY, player))
            if (hit.type == HitResult.Type.BLOCK) {
                val dimId = level.dimension().identifier().toString()
                val hitPos = hit.blockPos
                val adjPos = hitPos.relative(hit.direction)
                val hitDecision = ZoneRuntime.policyEvaluator.evaluateBlockPlace(
                    actorUuid = player.uuid,
                    dimensionId = dimId,
                    bx = hitPos.x,
                    by = hitPos.y,
                    bz = hitPos.z,
                    isAdminBypass = false
                )
                if (!hitDecision.allowed) {
                    warnPlayer(player, hitDecision.reason)
                    return@register InteractionResult.FAIL
                }
                val adjDecision = ZoneRuntime.policyEvaluator.evaluateBlockPlace(
                    actorUuid = player.uuid,
                    dimensionId = dimId,
                    bx = adjPos.x,
                    by = adjPos.y,
                    bz = adjPos.z,
                    isAdminBypass = false
                )
                if (!adjDecision.allowed) {
                    warnPlayer(player, adjDecision.reason)
                    return@register InteractionResult.FAIL
                }
            }
            InteractionResult.PASS
        }

        // 3. Bidirectional PvP, PvE, Explosion entity damage, Non-hostile NPC protection, Protoss Shield & Flight Disarm fall grace
        ServerLivingEntityEvents.ALLOW_DAMAGE.register { entity, damageSource, amount ->
            // Audit C-07: Never block /kill or void (BYPASSES_INVULNERABILITY) in safezones or drain shields with Float.MAX_VALUE!
            if (damageSource.`is`(DamageTypeTags.BYPASSES_INVULNERABILITY)) {
                return@register true
            }
            val nowMs = System.currentTimeMillis()
            if (entity is ServerPlayer && damageSource.`is`(DamageTypeTags.IS_FALL)) {
                val graceUntil = flightDisarmFallGraceUntilMs[entity.uuid]
                if (graceUntil != null && nowMs <= graceUntil) {
                    flightDisarmFallGraceUntilMs.remove(entity.uuid)
                    return@register false
                }
            }

            val level = entity.level()
            val dimId = level.dimension().identifier().toString()
            val rawAttacker = damageSource.entity
            val attacker = (rawAttacker as? ServerPlayer)
                ?: ((rawAttacker as? OwnableEntity)?.owner as? ServerPlayer)

            if (damageSource.`is`(DamageTypeTags.IS_EXPLOSION)) {
                // Audit H-18: Pass true explosion origin (sourcePosition) so interior explosions never trigger shield_absorbed!
                val srcPos = damageSource.sourcePosition ?: damageSource.directEntity?.position() ?: rawAttacker?.position()
                val fromX = srcPos?.x ?: entity.x
                val fromY = srcPos?.y ?: entity.y
                val fromZ = srcPos?.z ?: entity.z
                val expDecision = ZoneRuntime.policyEvaluator.evaluateBoundaryCross(
                    dimId,
                    fromX, fromY, fromZ,
                    entity.x, entity.y, entity.z,
                    BoundaryActionKind.EXPLOSION_ENTITY
                )
                if (!expDecision.allowed) {
                    if (expDecision.reason == "shield_absorbed" && expDecision.zone != null && level is ServerLevel) {
                        handleShieldImpact(
                            level = level,
                            targetZone = expDecision.zone,
                            impactPos = entity.boundingBox.center,
                            rawDamage = amount.toDouble().coerceAtLeast(6.0),
                            kind = ZoneShieldDamageKind.SIEGE_EXPLOSION,
                            attacker = attacker
                        )
                    }
                    return@register false
                }
            }

            val decision = ZoneRuntime.policyEvaluator.evaluateEntityDamage(
                attackerUuid = attacker?.uuid,
                victimUuid = (entity as? ServerPlayer)?.uuid,
                attackerDim = attacker?.level()?.dimension()?.identifier()?.toString(),
                attackerX = attacker?.x,
                attackerY = attacker?.y,
                attackerZ = attacker?.z,
                victimDim = dimId,
                victimX = entity.x,
                victimY = entity.y,
                victimZ = entity.z,
                isVictimPlayer = entity is ServerPlayer,
                isVictimNonHostile = isNonHostileProtectedEntity(entity),
                victimTrespassZoneId = (entity as? ServerPlayer)?.let { trespassZoneIdOf(it.uuid) },
                isAdminBypass = attacker != null && isZoneAdmin(attacker)
            )
            if (!decision.allowed) {
                if (decision.reason == "shield_absorbed" && decision.zone != null && level is ServerLevel) {
                    handleShieldImpact(
                        level = level,
                        targetZone = decision.zone,
                        impactPos = entity.boundingBox.center,
                        rawDamage = amount.toDouble().coerceAtLeast(1.0),
                        kind = ZoneShieldDamageKind.MELEE_OR_BLOCK,
                        attacker = attacker
                    )
                } else if (attacker != null) {
                    warnPlayer(attacker, decision.reason)
                }
                return@register false
            }
            true
        }

        // 4. Direct AttackEntity & UseEntity protection (ItemFrames, ArmorStands, ChestBoats/Minecarts, Mules, Villagers, Pets)
        AttackEntityCallback.EVENT.register { player, level, _, entity, _ ->
            if (level.isClientSide || player !is ServerPlayer) return@register InteractionResult.PASS
            val dimId = level.dimension().identifier().toString()
            val decision = ZoneRuntime.policyEvaluator.evaluateEntityDamage(
                attackerUuid = player.uuid,
                victimUuid = (entity as? ServerPlayer)?.uuid,
                attackerDim = dimId,
                attackerX = player.x,
                attackerY = player.y,
                attackerZ = player.z,
                victimDim = dimId,
                victimX = entity.x,
                victimY = entity.y,
                victimZ = entity.z,
                isVictimPlayer = entity is ServerPlayer,
                isVictimNonHostile = isNonHostileProtectedEntity(entity),
                victimTrespassZoneId = (entity as? ServerPlayer)?.let { trespassZoneIdOf(it.uuid) },
                isAdminBypass = isZoneAdmin(player)
            )
            if (!decision.allowed) {
                if (decision.reason == "shield_absorbed" && decision.zone != null && level is ServerLevel) {
                    handleShieldImpact(
                        level = level,
                        targetZone = decision.zone,
                        impactPos = entity.boundingBox.center,
                        rawDamage = 4.0,
                        kind = ZoneShieldDamageKind.MELEE_OR_BLOCK,
                        attacker = player
                    )
                } else {
                    warnPlayer(player, decision.reason)
                }
                return@register InteractionResult.FAIL
            }
            InteractionResult.PASS
        }

        UseEntityCallback.EVENT.register { player, level, _, entity, _ ->
            if (level.isClientSide || player !is ServerPlayer) return@register InteractionResult.PASS
            val dimId = level.dimension().identifier().toString()
            val isAdmin = isZoneAdmin(player)
            if (entity is ArmorStand || entity is ItemFrame) {
                // ArmorStand & ItemFrame allow removing/rotating equipped items — require BUILD, NOT INTERACT!
                val decision = ZoneRuntime.policyEvaluator.evaluateBlockPlace(
                    actorUuid = player.uuid,
                    dimensionId = dimId,
                    bx = entity.blockX,
                    by = entity.blockY,
                    bz = entity.blockZ,
                    isAdminBypass = isAdmin
                )
                if (!decision.allowed) {
                    warnPlayer(player, decision.reason)
                    return@register InteractionResult.FAIL
                }
            } else if (entity is Container || entity is MenuProvider || entity is ContainerEntity || entity is AbstractChestedHorse) {
                // Chest minecarts, hopper minecarts, chest boats, donkeys/mules/llamas require CONTAINER access!
                when (val decision = ZoneRuntime.policyEvaluator.evaluateContainerAccess(
                    actorUuid = player.uuid,
                    dimensionId = dimId,
                    bx = entity.blockX,
                    by = entity.blockY,
                    bz = entity.blockZ,
                    isAdminBypass = isAdmin
                )) {
                    is ContainerAccessDecision.AllowFull -> {
                        withdrawOnlySessions.remove(player.uuid)
                    }
                    is ContainerAccessDecision.AllowWithdrawOnly -> {
                        withdrawOnlySessions[player.uuid] = WithdrawOnlySession(
                            zoneId = decision.zone.zoneId,
                            leaseId = decision.leaseId,
                            graceEndsAt = decision.graceEndsAt
                        )
                        player.sendOverlayMessage(
                            Component.literal("[Zone] 반출 유예 모드(WITHDRAW_ONLY): 컨테이너에서 물품 회수만 가능합니다.")
                                .withStyle(ChatFormatting.GOLD)
                        )
                    }
                    is ContainerAccessDecision.Deny -> {
                        warnPlayer(player, decision.reason)
                        return@register InteractionResult.FAIL
                    }
                }
            }
            InteractionResult.PASS
        }

        // 5. Periodic server tick: checkpoints (2t), visualizers & BossBars (10t), shield DB checkpoints (100t), evictions (600t)
        var tickCounter = 0
        ServerTickEvents.END_SERVER_TICK.register { server ->
            tickCounter++
            if (tickCounter % 2 == 0) {
                tickPlayerCheckpointsAndSuitPolicies(server)
            }
            if (tickCounter % 10 == 0) {
                tickBoundaryVisualizers(server)
                tickShieldBossBars(server)
            }
            if (tickCounter % 100 == 0) {
                flushDirtyShieldCheckpoints()
                reconcileDirtySnapshots()
            }
            if (tickCounter % 600 == 0) {
                triggerAsyncLeaseEvictions()
            }
        }

        ServerPlayConnectionEvents.DISCONNECT.register { handler, _ ->
            val player = handler.player
            val uuid = player.uuid
            lastSafePos.remove(uuid)
            lastPrimaryZoneId.remove(uuid)
            trespassTrackers.remove(uuid)
            markedTrespassers.remove(uuid)
            withdrawOnlySessions.remove(uuid)
            flightDisarmFallGraceUntilMs.remove(uuid)
            activeVisualizersUntilMs.remove(uuid)
            lastWarnMs.remove(uuid)
            for (bar in shieldBossBars.values) {
                bar.removePlayer(player)
            }
        }
    }

    /**
     * Classifies items whose right-click block/fluid action mutates world blocks or spawns entities
     * (prevents non-BlockItem griefing inside zones where `INTERACT=ALLOW` — `C-2`).
     */
    fun isWorldModifyingItem(stack: ItemStack): Boolean {
        if (stack.isEmpty) return false
        if (isWorldModifyingItemClass(stack.item.javaClass)) return true
        return stack.`is`(ItemTags.AXES) || stack.`is`(ItemTags.SHOVELS) || stack.`is`(ItemTags.HOES)
    }

    fun isWorldModifyingItemClass(itemClass: Class<*>): Boolean =
        BlockItem::class.java.isAssignableFrom(itemClass) ||
            BucketItem::class.java.isAssignableFrom(itemClass) ||
            MobBucketItem::class.java.isAssignableFrom(itemClass) ||
            SolidBucketItem::class.java.isAssignableFrom(itemClass) ||
            FlintAndSteelItem::class.java.isAssignableFrom(itemClass) ||
            FireChargeItem::class.java.isAssignableFrom(itemClass) ||
            EndCrystalItem::class.java.isAssignableFrom(itemClass) ||
            ArmorStandItem::class.java.isAssignableFrom(itemClass) ||
            HangingEntityItem::class.java.isAssignableFrom(itemClass) ||
            ItemFrameItem::class.java.isAssignableFrom(itemClass) ||
            MinecartItem::class.java.isAssignableFrom(itemClass) ||
            BoatItem::class.java.isAssignableFrom(itemClass) ||
            BoneMealItem::class.java.isAssignableFrom(itemClass) ||
            SpawnEggItem::class.java.isAssignableFrom(itemClass) ||
            ShearsItem::class.java.isAssignableFrom(itemClass) ||
            BrushItem::class.java.isAssignableFrom(itemClass) ||
            HoneycombItem::class.java.isAssignableFrom(itemClass) ||
            InkSacItem::class.java.isAssignableFrom(itemClass) ||
            GlowInkSacItem::class.java.isAssignableFrom(itemClass) ||
            DyeItem::class.java.isAssignableFrom(itemClass) ||
            FireworkRocketItem::class.java.isAssignableFrom(itemClass) ||
            WindChargeItem::class.java.isAssignableFrom(itemClass) ||
            PotionItem::class.java.isAssignableFrom(itemClass) ||
            BottleItem::class.java.isAssignableFrom(itemClass) ||
            EnderEyeItem::class.java.isAssignableFrom(itemClass) ||
            LeadItem::class.java.isAssignableFrom(itemClass) ||
            NameTagItem::class.java.isAssignableFrom(itemClass)

    private fun tickPlayerCheckpointsAndSuitPolicies(server: MinecraftServer) {
        val now = Instant.now()
        val nowMs = now.toEpochMilli()
        val evaluator = ZoneRuntime.policyEvaluator
        val snapshot = ZoneRuntime.snapshotCache.snapshot()

        for (player in server.playerList.players) {
            if (!player.isAlive || player.isSpectator) continue
            val uuid = player.uuid
            val dimId = player.level().dimension().identifier().toString()
            val isAdmin = isZoneAdmin(player)
            val pvpCombatTagged = CombatTagTracker.isPvpCombatTagged(uuid, nowMs)

            // Clean up or force-close expired WITHDRAW_ONLY container sessions (INV-ZONE-002)
            val withdrawSession = withdrawOnlySessions[uuid]
            if (withdrawSession != null) {
                if (player.containerMenu === player.inventoryMenu) {
                    withdrawOnlySessions.remove(uuid)
                } else if (!ZoneWithdrawOnlyGuard.isSessionActive(withdrawSession.graceEndsAt, now)) {
                    withdrawOnlySessions.remove(uuid)
                    player.closeContainer()
                    player.sendOverlayMessage(
                        Component.literal("[Zone] 반출 유예 기간이 만료되어 컨테이너가 닫혔습니다.")
                            .withStyle(ChatFormatting.RED)
                    )
                }
            }

            val entry = evaluator.evaluateEntry(
                playerUuid = uuid,
                dimensionId = dimId,
                x = player.x,
                y = player.y,
                z = player.z,
                isPvpCombatTagged = pvpCombatTagged,
                isAdminBypass = isAdmin,
                now = now,
                wasAlreadyInsideZoneId = lastPrimaryZoneId[uuid]
            )
            when (entry) {
                is EntryDecision.Allow -> {
                    lastSafePos[uuid] = SafePos(dimId, player.x, player.y, player.z)
                    trespassTrackers.remove(uuid)
                    markedTrespassers.remove(uuid)

                    val zone = entry.primaryZone
                    val prevZoneId = lastPrimaryZoneId[uuid]
                    if (zone?.zoneId != prevZoneId) {
                        if (zone != null) {
                            lastPrimaryZoneId[uuid] = zone.zoneId
                            sendZoneTransitionBadge(player, zone, evaluator.effectiveOperationalState(zone, snapshot, now))
                        } else {
                            lastPrimaryZoneId.remove(uuid)
                            player.sendOverlayMessage(
                                Component.literal("[Wilderness] 무법지대 진입 — 보호 없음").withStyle(ChatFormatting.GRAY)
                            )
                        }
                    }
                }
                is EntryDecision.DenyCombatTag -> {
                    pushBackOrEvict(server, player, entry.zone, "전투 태그 활성 중에는 [${entry.zone.displayName}] 안전구역에 진입할 수 없습니다!")
                    continue
                }
                is EntryDecision.DenyBanned -> {
                    handleUnauthorizedPresence(server, player, entry.zone, "출입 금지: ${entry.reason}", nowMs, isBanned = true)
                    continue
                }
                is EntryDecision.DenyUnauthorized -> {
                    handleUnauthorizedPresence(server, player, entry.zone, "[${entry.zone.displayName}] 승선권/출입 권한이 없는 구역입니다.", nowMs, isBanned = false)
                    continue
                }
            }

            // Graceful Disarm Suit Policy enforcement via optional ZoneSuitEnforcementHook capability (ADR-016/017, INV-MOD-001)
            val suitHook = SuitCoreRuntime.capabilities.getCapability<ZoneSuitEnforcementHook>()
            if (suitHook != null) {
                val suitPolicy = evaluator.evaluateSuitPolicyForZone(uuid, entry.primaryZone, snapshot, isAdmin, now)
                if (!suitPolicy.combatModeAllowed && suitHook.isInCombatMode(uuid)) {
                    suitHook.exitCombatMode(player, notify = false)
                    warnPlayer(player, "[${suitPolicy.primaryZone?.displayName ?: "Zone"}] 무장 해제 구역: 전투 모드가 안전하게 종료되었습니다.")
                }
                // M-10: Only dampen active Suit propulsion / elytra gliding (never clamp normal vanilla jumps ~0.42 y-vel)
                if (!suitPolicy.flightAllowed &&
                    !player.onGround() &&
                    !player.abilities.flying &&
                    suitHook.isWearingActiveSuit(uuid) &&
                    (player.isFallFlying || player.deltaMovement.y > 0.45)
                ) {
                    val vel = player.deltaMovement
                    player.setDeltaMovement(vel.x * 0.7, vel.y.coerceAtMost(0.05), vel.z * 0.7)
                    player.needsSync = true
                    flightDisarmFallGraceUntilMs[uuid] = nowMs + FLIGHT_DISARM_FALL_GRACE_MS
                    warnPlayer(player, "[${suitPolicy.primaryZone?.displayName ?: "Zone"}] 비행 제한 구역: 추진 감속 및 안전 착륙 유도 중.")
                }
            }
        }
    }

    fun shouldSkipEvictionOnTrespassPolicy(policy: TrespassPolicy, isBanned: Boolean): Boolean =
        !isBanned && policy == TrespassPolicy.ALLOW_PASS

    private fun handleUnauthorizedPresence(
        server: MinecraftServer,
        player: ServerPlayer,
        zone: ZoneRecord,
        message: String,
        nowMs: Long,
        isBanned: Boolean = false
    ) {
        val uuid = player.uuid
        val safe = lastSafePos[uuid]
        val dimId = player.level().dimension().identifier().toString()

        // If player just crossed from a known safe position outside this zone, push back immediately at the border
        if (safe != null && safe.dimId == dimId && !zone.bounds.contains(safe.x, safe.y, safe.z)) {
            if (player.isPassenger) player.stopRiding()
            player.teleportTo(safe.x, safe.y, safe.z)
            warnPlayer(player, message)
            return
        }

        // Already inside the zone (e.g., lease expired, newly banned, or logged in inside): run grace countdown!
        // Audit M-15: NEVER skip eviction for DenyBanned even when trespassPolicy == ALLOW_PASS!
        if (shouldSkipEvictionOnTrespassPolicy(zone.trespassPolicy, isBanned)) return
        val effectivePolicy = if (isBanned && zone.trespassPolicy == TrespassPolicy.ALLOW_PASS) {
            TrespassPolicy.EVICT_TO_POINT
        } else {
            zone.trespassPolicy
        }
        val graceMs = zone.trespassGraceSeconds * 1_000L
        val tracker = trespassTrackers.compute(uuid) { _, existing ->
            if (existing != null && existing.zoneId == zone.zoneId) existing
            else TrespassTracker(zone.zoneId, nowMs + graceMs)
        }!!

        val remainingMs = tracker.deadlineMs - nowMs
        if (remainingMs > 0L) {
            val sec = ((remainingMs + 999L) / 1_000L).toInt()
            val actionText = if (effectivePolicy == TrespassPolicy.EVICT_TO_POINT) "강제 퇴거" else "적대(TRESPASSER) 전환"
            player.sendOverlayMessage(
                Component.literal("[경고] $message (${sec}초 후 $actionText)").withStyle(ChatFormatting.RED)
            )
            return
        }

        when (effectivePolicy) {
            TrespassPolicy.EVICT_TO_POINT -> {
                val target = zone.evictionPoint
                if (target != null) {
                    val targetLevel = resolveLevel(server, target.dimensionId) ?: player.level()
                    if (player.isPassenger) player.stopRiding()
                    player.teleportTo(targetLevel, target.x, target.y, target.z, emptySet(), player.yRot, player.xRot, false)
                    trespassTrackers.remove(uuid)
                    warnPlayer(player, "[${zone.displayName}] 무단 체류로 지정 퇴거 좌표로 이동되었습니다.")
                } else {
                    pushBackOrEvict(server, player, zone, message)
                }
            }
            TrespassPolicy.MARK_TRESPASSER -> {
                if (markedTrespassers.put(uuid, zone.zoneId) != zone.zoneId) {
                    player.sendSystemMessage(
                        Component.literal("[Zone] [${zone.displayName}] 무단 침입자(TRESPASSER)로 지정되었습니다! 방어측 교전이 허용됩니다.")
                            .withStyle(ChatFormatting.DARK_RED)
                    )
                }
                player.sendOverlayMessage(
                    Component.literal("[TRESPASSER] [${zone.displayName}] 방어측 교전 허용 상태").withStyle(ChatFormatting.DARK_RED)
                )
            }
            TrespassPolicy.ALLOW_PASS -> Unit
        }
    }

    private fun pushBackOrEvict(server: MinecraftServer, player: ServerPlayer, zone: ZoneRecord, reason: String) {
        val safe = lastSafePos[player.uuid]
        val dimId = player.level().dimension().identifier().toString()
        if (safe != null && safe.dimId == dimId && !zone.bounds.contains(safe.x, safe.y, safe.z)) {
            if (player.isPassenger) player.stopRiding()
            player.teleportTo(safe.x, safe.y, safe.z)
        } else {
            val evict = zone.evictionPoint
            if (evict != null) {
                val targetLevel = resolveLevel(server, evict.dimensionId) ?: player.level()
                if (player.isPassenger) player.stopRiding()
                player.teleportTo(targetLevel, evict.x, evict.y, evict.z, emptySet(), player.yRot, player.xRot, false)
            } else {
                // Radial knockback away from zone center
                val cx = (zone.bounds.minBlockX + zone.bounds.maxBlockX) * 0.5
                val cz = (zone.bounds.minBlockZ + zone.bounds.maxBlockZ) * 0.5
                val dx = (player.x - cx).let { if (kotlin.math.abs(it) < 0.01) 1.0 else it }
                val dz = (player.z - cz).let { if (kotlin.math.abs(it) < 0.01) 0.0 else it }
                val norm = kotlin.math.sqrt(dx * dx + dz * dz).coerceAtLeast(0.01)
                if (player.isPassenger) player.stopRiding()
                player.setDeltaMovement((dx / norm) * 0.8, 0.2, (dz / norm) * 0.8)
                player.needsSync = true
            }
        }
        warnPlayer(player, reason)
    }

    private fun sendZoneTransitionBadge(player: ServerPlayer, zone: ZoneRecord, state: ZoneOperationalState) {
        val (color, badge) = when (state) {
            ZoneOperationalState.SAFE_HARBOR -> ChatFormatting.AQUA to "SAFE HARBOR"
            ZoneOperationalState.RESTRICTED -> ChatFormatting.YELLOW to "RESTRICTED"
            ZoneOperationalState.SHIELD_ENGAGED -> ChatFormatting.BLUE to "SHIELD ENGAGED"
            ZoneOperationalState.DUEL_COMBAT -> ChatFormatting.GOLD to "DUEL COMBAT"
            ZoneOperationalState.BREACHED -> ChatFormatting.RED to "BREACHED"
        }
        player.sendOverlayMessage(
            Component.literal("[$badge] ${zone.displayName} (${zone.zoneKey})").withStyle(color)
        )
    }

    private fun tickBoundaryVisualizers(server: MinecraftServer) {
        if (activeVisualizersUntilMs.isEmpty()) return
        val now = Instant.now()
        val nowMs = now.toEpochMilli()
        val snapshot = ZoneRuntime.snapshotCache.snapshot()
        val virtualFallback = ZoneRuntime.snapshotCache.currentVirtualMothership()
        val evaluator = ZoneRuntime.policyEvaluator
        val maxDistSq = 64.0 * 64.0
        val maxPacketsPerViewer = 120

        val iter = activeVisualizersUntilMs.entries.iterator()
        while (iter.hasNext()) {
            val (uuid, untilMs) = iter.next()
            if (nowMs >= untilMs) {
                iter.remove()
                continue
            }
            val player = server.playerList.getPlayer(uuid)
            if (player == null || !player.isAlive) {
                iter.remove()
                continue
            }
            val level = player.level()
            val dimId = level.dimension().identifier().toString()
            val nearby = collectNearbyZones(dimId, player.x, player.z, snapshot, virtualFallback)
            var sentForViewer = 0
            for (zone in nearby.take(4)) {
                if (sentForViewer >= maxPacketsPerViewer) break
                val bounds = zone.bounds
                // O-09: Pre-cull zones whose AABB is beyond 64 blocks before sampling wireframe points.
                val bx = when {
                    player.x < bounds.minBlockX.toDouble() -> bounds.minBlockX.toDouble() - player.x
                    player.x > bounds.maxBlockX + 1.0 -> player.x - (bounds.maxBlockX + 1.0)
                    else -> 0.0
                }
                val bz = when {
                    player.z < bounds.minBlockZ.toDouble() -> bounds.minBlockZ.toDouble() - player.z
                    player.z > bounds.maxBlockZ + 1.0 -> player.z - (bounds.maxBlockZ + 1.0)
                    else -> 0.0
                }
                if (bx * bx + bz * bz > maxDistSq) continue

                val state = evaluator.effectiveOperationalState(zone, snapshot, now)
                val particle = when (state) {
                    ZoneOperationalState.BREACHED -> ParticleTypes.FLAME
                    ZoneOperationalState.SHIELD_ENGAGED -> ParticleTypes.ELECTRIC_SPARK
                    ZoneOperationalState.RESTRICTED -> ParticleTypes.SOUL_FIRE_FLAME
                    ZoneOperationalState.DUEL_COMBAT -> ParticleTypes.CRIT
                    ZoneOperationalState.SAFE_HARBOR -> ParticleTypes.END_ROD
                }
                val budget = (maxPacketsPerViewer - sentForViewer).coerceAtMost(60)
                val pts = bounds.sampleWireframePoints(player.y + 1.0, maxPoints = budget)
                for (pt in pts) {
                    if (sentForViewer >= maxPacketsPerViewer) break
                    val dx = pt.x - player.x
                    val dz = pt.z - player.z
                    if (dx * dx + dz * dz <= maxDistSq) {
                        level.sendParticles(player, particle, true, false, pt.x, pt.y, pt.z, 1, 0.0, 0.0, 0.0, 0.0)
                        sentForViewer++
                    }
                }
            }
        }
    }

    /**
     * Renders real-time Protoss Plasma Shield BossBars (`SHIELD_ENGAGED` / `BREACHED`) for players within 64 blocks (`ADR-016`, `O-09`).
     */
    private fun tickShieldBossBars(server: MinecraftServer) {
        val snapshot = ZoneRuntime.snapshotCache.snapshot()
        val shieldRoots = snapshot.shieldRootZones
        if (shieldRoots.isEmpty()) {
            if (shieldBossBars.isNotEmpty()) {
                for (bar in shieldBossBars.values) {
                    bar.removeAllPlayers()
                }
                shieldBossBars.clear()
            }
            return
        }

        val now = Instant.now()
        val evaluator = ZoneRuntime.policyEvaluator
        val engine = ZoneRuntime.shieldCombatEngine
        val activeZoneIds = HashSet<UUID>(shieldRoots.size)

        // O-09: Iterate precomputed shieldRootZones instead of full snapshot.zonesById.values scan.
        for (i in 0 until shieldRoots.size) {
            val zone = shieldRoots[i]
            val schedule = snapshot.shieldSchedulesByZone[zone.zoneId] ?: continue
            val state = evaluator.effectiveOperationalState(zone, snapshot, now)
            if (state != ZoneOperationalState.SHIELD_ENGAGED && state != ZoneOperationalState.BREACHED) continue

            activeZoneIds.add(zone.zoneId)
            val liveHp = engine.currentHp(zone.zoneId)
            val maxHp = engine.maxHp(zone.zoneId).coerceAtLeast(1L)
            val ratio = (liveHp.toFloat() / maxHp.toFloat()).coerceIn(0.0f, 1.0f)
            val pct = (liveHp * 100L / maxHp).coerceIn(0L, 100L)

            val (title, color, overlay, progress) = if (state == ZoneOperationalState.SHIELD_ENGAGED) {
                val label = if (schedule.shieldInvulnerable) {
                    Component.literal("[SHIELD] ${zone.displayName} — OVERCHARGED (INVULNERABLE)").withStyle(ChatFormatting.AQUA)
                } else {
                    Component.literal("[SHIELD] ${zone.displayName} — $liveHp / $maxHp HP ($pct%)").withStyle(ChatFormatting.AQUA)
                }
                Quadruple(label, BossEvent.BossBarColor.BLUE, BossEvent.BossBarOverlay.NOTCHED_10, if (schedule.shieldInvulnerable) 1.0f else ratio)
            } else {
                val lockedUntil = schedule.shieldRebootLockedUntil
                val statusText = if (lockedUntil != null && now.isBefore(lockedUntil)) {
                    val sec = Duration.between(now, lockedUntil).seconds.coerceAtLeast(1L)
                    "과부하 락아웃 ${sec}초"
                } else {
                    "재가동 대기 (/zone shield recharge >= 25%)"
                }
                val label = Component.literal("[BREACHED] ${zone.displayName} — $statusText").withStyle(ChatFormatting.RED)
                Quadruple(label, BossEvent.BossBarColor.RED, BossEvent.BossBarOverlay.PROGRESS, ratio)
            }

            val bar = shieldBossBars.computeIfAbsent(zone.zoneId) {
                ServerBossEvent(zone.zoneId, title, color, overlay)
            }
            bar.setName(title)
            bar.setColor(color)
            bar.setOverlay(overlay)
            bar.setProgress(progress)

            val bounds = zone.bounds
            val desired = HashSet<UUID>()
            for (player in server.playerList.players) {
                if (player.level().dimension().identifier().toString() != zone.dimensionId) continue
                val dx = when {
                    player.x < bounds.minBlockX.toDouble() -> bounds.minBlockX.toDouble() - player.x
                    player.x > bounds.maxBlockX + 1.0 -> player.x - (bounds.maxBlockX + 1.0)
                    else -> 0.0
                }
                val dz = when {
                    player.z < bounds.minBlockZ.toDouble() -> bounds.minBlockZ.toDouble() - player.z
                    player.z > bounds.maxBlockZ + 1.0 -> player.z - (bounds.maxBlockZ + 1.0)
                    else -> 0.0
                }
                if (dx * dx + dz * dz <= SHIELD_BOSSBAR_RANGE_BLOCKS * SHIELD_BOSSBAR_RANGE_BLOCKS) {
                    desired.add(player.uuid)
                    bar.addPlayer(player)
                }
            }
            for (attached in bar.players.toList()) {
                if (attached.uuid !in desired) {
                    bar.removePlayer(attached)
                }
            }
        }

        val iter = shieldBossBars.entries.iterator()
        while (iter.hasNext()) {
            val (zoneId, bar) = iter.next()
            if (zoneId !in activeZoneIds) {
                bar.removeAllPlayers()
                iter.remove()
            }
        }
    }

    private data class Quadruple<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    private fun flushDirtyShieldCheckpoints() {
        if (SuitCoreRuntime.isShuttingDown) return
        val dirty = ZoneRuntime.shieldCombatEngine.drainDirtyCheckpointsWithEpoch()
        val stuckCollapses = ZoneRuntime.shieldCombatEngine.claimStuckZeroHpCollapseZones(ZoneRuntime.policyEvaluator)
        if (dirty.isEmpty() && stuckCollapses.isEmpty()) return
        val handle = DatabaseManager.handleOrNull()
        if (handle == null) {
            stuckCollapses.forEach { ZoneRuntime.shieldCombatEngine.markCollapseFailed(it.zoneId) }
            return
        }
        SuitCoreRuntime.ioScope.launch {
            val svc = ZoneRuntime.createService(handle)
            if (dirty.isNotEmpty()) {
                try {
                    // O-09: Persist all dirty shield HP checkpoints in a single batched PostgreSQL transaction.
                    svc.persistShieldHpCheckpointsBatch(dirty)
                } catch (ex: kotlinx.coroutines.CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    SuitCoreRuntime.logger.error("Failed to batch checkpoint {} dirty shield HP rows", dirty.size, ex)
                }
            }
            for (zone in stuckCollapses) {
                val ok = try {
                    svc.collapseShieldToBreached(zone.zoneId).success
                } catch (ex: kotlinx.coroutines.CancellationException) {
                    ZoneRuntime.shieldCombatEngine.markCollapseFailed(zone.zoneId)
                    throw ex
                } catch (ex: Exception) {
                    SuitCoreRuntime.logger.error("Failed to retry stuck 0-HP shield collapse for zone {}", zone.zoneKey, ex)
                    false
                }
                if (!ok) {
                    ZoneRuntime.shieldCombatEngine.markCollapseFailed(zone.zoneId)
                }
            }
        }
    }

    private fun collectNearbyZones(
        dimId: String,
        x: Double,
        z: Double,
        snapshot: prd.minecraft.suit.zone.ZoneSnapshot,
        virtualFallback: VirtualMothershipFallback?
    ): List<ZoneRecord> {
        val result = LinkedHashMap<UUID, ZoneRecord>()
        val centerCx = prd.minecraft.suit.zone.ZoneBounds.chunkCoord(x)
        val centerCz = prd.minecraft.suit.zone.ZoneBounds.chunkCoord(z)
        val dimChunks = snapshot.chunkIndexByDim[dimId]
        if (dimChunks != null) {
            for (cx in (centerCx - 2)..(centerCx + 2)) {
                for (cz in (centerCz - 2)..(centerCz + 2)) {
                    val list = dimChunks[prd.minecraft.suit.zone.ZoneBounds.packChunkKey(cx, cz)] ?: continue
                    for (zRec in list) {
                        result.putIfAbsent(zRec.zoneId, zRec)
                    }
                }
            }
        }
        if (result.isEmpty() && virtualFallback != null && virtualFallback.enabled && virtualFallback.dimensionId == dimId &&
            !snapshot.hasExplicitMothershipByDim.contains(dimId)
        ) {
            val vz = prd.minecraft.suit.zone.ZoneSnapshot.buildVirtualMothershipZone(virtualFallback)
            result[vz.zoneId] = vz
        }
        return result.values.toList()
    }

    private val snapshotReconcileInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
    private val leaseEvictionInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun reconcileDirtySnapshots() {
        if (SuitCoreRuntime.isShuttingDown) return
        val socialDirty = SocialRuntime.snapshotCache.isDirty()
        val zoneDirty = ZoneRuntime.snapshotCache.isDirty()
        if (!socialDirty && !zoneDirty) return
        val handle = DatabaseManager.handleOrNull() ?: return
        if (!snapshotReconcileInFlight.compareAndSet(false, true)) return
        SuitCoreRuntime.ioScope.launch {
            try {
                if (socialDirty) {
                    SocialRuntime.snapshotCache.reconcileIfDirty(handle)
                }
                if (zoneDirty) {
                    ZoneRuntime.snapshotCache.reconcileIfDirty(handle)
                }
            } finally {
                snapshotReconcileInFlight.set(false)
            }
        }
    }

    private fun triggerAsyncLeaseEvictions() {
        if (SuitCoreRuntime.isShuttingDown) return
        val handle = DatabaseManager.handleOrNull() ?: return
        // O-09: Single-flight guard prevents overlapping lease eviction scans under slow DB load.
        if (!leaseEvictionInFlight.compareAndSet(false, true)) return
        SuitCoreRuntime.ioScope.launch {
            try {
                ZoneRuntime.createService(handle).dispatchExpiredLeaseEvictions(ZoneRuntime.compositeEvictionHandler)
            } catch (ex: kotlinx.coroutines.CancellationException) {
                throw ex
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to dispatch expired zone lease evictions", ex)
            } finally {
                leaseEvictionInFlight.set(false)
            }
        }
    }

    private fun resolveLevel(server: MinecraftServer, dimensionId: String): ServerLevel? {
        val id = runCatching { Identifier.parse(dimensionId) }.getOrNull() ?: return null
        return server.getLevel(ResourceKey.create(Registries.DIMENSION, id))
    }

    private fun warnPlayer(player: ServerPlayer, message: String) {
        val nowMs = System.currentTimeMillis()
        val prev = lastWarnMs[player.uuid] ?: 0L
        if (nowMs - prev >= ACTIONBAR_WARN_COOLDOWN_MS) {
            lastWarnMs[player.uuid] = nowMs
            player.sendOverlayMessage(Component.literal(message).withStyle(ChatFormatting.YELLOW))
        }
    }
}
