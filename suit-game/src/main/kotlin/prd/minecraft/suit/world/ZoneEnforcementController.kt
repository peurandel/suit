package prd.minecraft.suit.world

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
import net.minecraft.core.particles.ParticleTypes
import net.minecraft.network.chat.Component
import net.minecraft.resources.Identifier
import net.minecraft.resources.ResourceKey
import net.minecraft.core.registries.Registries
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.server.permissions.Permissions
import net.minecraft.tags.BlockTags
import net.minecraft.tags.DamageTypeTags
import net.minecraft.tags.ItemTags
import net.minecraft.world.Container
import net.minecraft.world.InteractionResult
import net.minecraft.world.MenuProvider
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.OwnableEntity
import net.minecraft.world.entity.decoration.ArmorStand
import net.minecraft.world.entity.decoration.ItemFrame
import net.minecraft.world.entity.monster.Enemy
import net.minecraft.world.entity.npc.villager.AbstractVillager
import net.minecraft.world.entity.animal.golem.IronGolem
import net.minecraft.world.entity.player.Inventory
import net.minecraft.world.entity.projectile.Projectile
import net.minecraft.world.inventory.AbstractContainerMenu
import net.minecraft.world.inventory.ContainerInput
import net.minecraft.world.item.ArmorStandItem
import net.minecraft.world.item.BlockItem
import net.minecraft.world.item.BoatItem
import net.minecraft.world.item.BoneMealItem
import net.minecraft.world.item.BrushItem
import net.minecraft.world.item.BucketItem
import net.minecraft.world.item.DyeItem
import net.minecraft.world.item.EndCrystalItem
import net.minecraft.world.item.FireChargeItem
import net.minecraft.world.item.FireworkRocketItem
import net.minecraft.world.item.FlintAndSteelItem
import net.minecraft.world.item.GlowInkSacItem
import net.minecraft.world.item.HangingEntityItem
import net.minecraft.world.item.HoneycombItem
import net.minecraft.world.item.InkSacItem
import net.minecraft.world.item.ItemFrameItem
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.MinecartItem
import net.minecraft.world.item.MobBucketItem
import net.minecraft.world.item.PlaceOnWaterBlockItem
import net.minecraft.world.item.ShearsItem
import net.minecraft.world.item.SolidBucketItem
import net.minecraft.world.item.SpawnEggItem
import net.minecraft.world.item.WindChargeItem
import net.minecraft.world.level.ClipContext
import net.minecraft.world.level.Level
import net.minecraft.world.level.LevelAccessor
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.DoorBlock
import net.minecraft.world.level.block.FenceGateBlock
import net.minecraft.world.level.block.StainedGlassBlock
import net.minecraft.world.level.block.StainedGlassPaneBlock
import net.minecraft.world.level.block.TrapDoorBlock
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.phys.HitResult
import net.minecraft.world.phys.Vec3
import prd.minecraft.suit.Suit
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.exosuit.SuitCombatModeController
import prd.minecraft.suit.exosuit.SuitFlightController
import prd.minecraft.suit.zone.BoundaryActionKind
import prd.minecraft.suit.zone.ContainerAccessDecision
import prd.minecraft.suit.zone.EntryDecision
import prd.minecraft.suit.zone.TrespassPolicy
import prd.minecraft.suit.zone.VirtualMothershipFallback
import prd.minecraft.suit.zone.ZoneOperationalState
import prd.minecraft.suit.zone.ZoneRecord
import prd.minecraft.suit.zone.ZoneRuntime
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
    fun allowPistonMove(level: Level, pistonPos: BlockPos, pushDir: net.minecraft.core.Direction, toPush: List<BlockPos>, toDestroy: List<BlockPos>): Boolean {
        if (level.isClientSide) return true
        val dimId = level.dimension().identifier().toString()
        val evaluator = ZoneRuntime.policyEvaluator
        val px = pistonPos.x + 0.5
        val py = pistonPos.y + 0.5
        val pz = pistonPos.z + 0.5

        // Always guard piston head extension into the immediate destination block (even when pushing air!)
        val headDest = pistonPos.relative(pushDir)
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

    fun allowExplosionBlock(level: ServerLevel, center: Vec3, blockPos: BlockPos): Boolean {
        val dimId = level.dimension().identifier().toString()
        return ZoneRuntime.policyEvaluator.evaluateBoundaryCross(
            dimId,
            center.x, center.y, center.z,
            blockPos.x + 0.5, blockPos.y + 0.5, blockPos.z + 0.5,
            BoundaryActionKind.EXPLOSION_BLOCK
        ).allowed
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

    fun allowHopperTransfer(level: Level, fromPos: BlockPos, toPos: BlockPos): Boolean {
        if (level.isClientSide) return true
        val dimId = level.dimension().identifier().toString()
        return ZoneRuntime.policyEvaluator.evaluateBoundaryCross(
            dimId,
            fromPos.x + 0.5, fromPos.y + 0.5, fromPos.z + 0.5,
            toPos.x + 0.5, toPos.y + 0.5, toPos.z + 0.5,
            BoundaryActionKind.HOPPER_TRANSFER
        ).allowed
    }

    fun allowProjectileHit(projectile: Projectile, target: Entity): Boolean {
        val level = projectile.level()
        if (level.isClientSide) return true
        val dimId = level.dimension().identifier().toString()
        val owner = projectile.owner as? ServerPlayer
        if (owner != null && ZoneEnforcementController.isZoneAdmin(owner)) return true

        val boundary = ZoneRuntime.policyEvaluator.evaluateBoundaryCross(
            dimId,
            owner?.x ?: projectile.x,
            owner?.y ?: projectile.y,
            owner?.z ?: projectile.z,
            target.x,
            target.y,
            target.z,
            BoundaryActionKind.PROJECTILE_ENTRY
        )
        if (!boundary.allowed) return false

        val damageDecision = ZoneRuntime.policyEvaluator.evaluateEntityDamage(
            attackerUuid = owner?.uuid,
            victimUuid = (target as? ServerPlayer)?.uuid,
            attackerDim = owner?.level()?.dimension()?.identifier()?.toString() ?: dimId,
            attackerX = owner?.x ?: projectile.x,
            attackerY = owner?.y ?: projectile.y,
            attackerZ = owner?.z ?: projectile.z,
            victimDim = dimId,
            victimX = target.x,
            victimY = target.y,
            victimZ = target.z,
            isVictimPlayer = target is ServerPlayer,
            isVictimNonHostile = ZoneEnforcementController.isNonHostileProtectedEntity(target),
            isVictimActiveTrespasser = (target as? ServerPlayer)?.let { ZoneEnforcementController.isMarkedTrespasser(it.uuid) } == true
        )
        return damageDecision.allowed
    }

    fun allowEnderPearlTeleport(player: ServerPlayer, targetPos: Vec3): Boolean {
        if (ZoneEnforcementController.isZoneAdmin(player)) return true
        val dimId = player.level().dimension().identifier().toString()
        val combatTagged = SuitFlightController.isCombatTagged(player.uuid)
        val decision = ZoneRuntime.policyEvaluator.isZoneProtectedAgainstTeleport(
            playerUuid = player.uuid,
            dimensionId = dimId,
            toX = targetPos.x,
            toY = targetPos.y,
            toZ = targetPos.z,
            isCombatTagged = combatTagged,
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
        val combatTagged = SuitFlightController.isCombatTagged(player.uuid)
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
                isCombatTagged = combatTagged,
                isAdminBypass = false
            )
            if (!check.allowed) {
                player.sendOverlayMessage(Component.literal("[Zone] ${check.reason}").withStyle(ChatFormatting.YELLOW))
                return false
            }
        }
        return true
    }

    fun isContainerClickAllowed(
        menu: AbstractContainerMenu,
        slotIndex: Int,
        inputType: ContainerInput,
        player: ServerPlayer
    ): Boolean {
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

    private val lastSafePos = ConcurrentHashMap<UUID, SafePos>()
    private val lastPrimaryZoneId = ConcurrentHashMap<UUID, UUID>()
    private val trespassTrackers = ConcurrentHashMap<UUID, TrespassTracker>()
    private val markedTrespassers = ConcurrentHashMap<UUID, UUID>() // playerUuid -> zoneId
    private val withdrawOnlySessions = ConcurrentHashMap<UUID, WithdrawOnlySession>()
    private val flightDisarmFallGraceUntilMs = ConcurrentHashMap<UUID, Long>()
    private val activeVisualizersUntilMs = ConcurrentHashMap<UUID, Long>()
    private val lastWarnMs = ConcurrentHashMap<UUID, Long>()

    fun isZoneAdmin(player: ServerPlayer): Boolean {
        val perms = player.createCommandSourceStack().permissions()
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

    fun activeWithdrawOnlySession(playerUuid: UUID): WithdrawOnlySession? = withdrawOnlySessions[playerUuid]

    fun clearWithdrawOnlySession(playerUuid: UUID) {
        withdrawOnlySessions.remove(playerUuid)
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
    }

    fun register() {
        bindMothershipFallbackBridge()

        // 1. Block break protection (hull preservation, EVICTION_GRACE, RBAC/ACL)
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
                warnPlayer(player, decision.reason)
                return@register false
            }
            true
        }

        // 2. Container access (WITHDRAW_ONLY + mutual landlord guard), block/world modification, and general interaction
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
                when (val decision = ZoneRuntime.policyEvaluator.evaluateContainerAccess(
                    actorUuid = player.uuid,
                    dimensionId = dimId,
                    bx = pos.x,
                    by = pos.y,
                    bz = pos.z,
                    isAdminBypass = isAdmin
                )) {
                    is ContainerAccessDecision.AllowFull -> {
                        withdrawOnlySessions.remove(player.uuid)
                        return@register InteractionResult.PASS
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
                        return@register InteractionResult.PASS
                    }
                    is ContainerAccessDecision.Deny -> {
                        warnPlayer(player, decision.reason)
                        return@register InteractionResult.FAIL
                    }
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

        // 2b. Fluid / raycast world-modifying item use (BucketItem, BoatItem, PlaceOnWaterBlockItem — C-2)
        UseItemCallback.EVENT.register { player, level, hand ->
            if (level.isClientSide || player !is ServerPlayer) return@register InteractionResult.PASS
            val heldStack = player.getItemInHand(hand)
            if (heldStack.isEmpty) return@register InteractionResult.PASS
            val item = heldStack.item
            if (item !is BucketItem &&
                item !is MobBucketItem &&
                item !is SolidBucketItem &&
                item !is BoatItem &&
                item !is PlaceOnWaterBlockItem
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

        // 3. Bidirectional PvP, PvE, Explosion entity damage, Non-hostile NPC protection, and Flight Disarm fall grace
        ServerLivingEntityEvents.ALLOW_DAMAGE.register { entity, damageSource, _ ->
            val nowMs = System.currentTimeMillis()
            if (entity is ServerPlayer && damageSource.`is`(DamageTypeTags.IS_FALL)) {
                val graceUntil = flightDisarmFallGraceUntilMs[entity.uuid]
                if (graceUntil != null && nowMs <= graceUntil) {
                    flightDisarmFallGraceUntilMs.remove(entity.uuid)
                    return@register false
                }
            }

            val dimId = entity.level().dimension().identifier().toString()
            if (damageSource.`is`(DamageTypeTags.IS_EXPLOSION)) {
                val expAllowed = ZoneRuntime.policyEvaluator.evaluateBoundaryCross(
                    dimId,
                    entity.x, entity.y, entity.z,
                    entity.x, entity.y, entity.z,
                    BoundaryActionKind.EXPLOSION_ENTITY
                ).allowed
                if (!expAllowed) return@register false
            }

            val attacker = damageSource.entity as? ServerPlayer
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
                isVictimActiveTrespasser = (entity as? ServerPlayer)?.let { isMarkedTrespasser(it.uuid) } == true,
                isAdminBypass = attacker != null && isZoneAdmin(attacker)
            )
            if (!decision.allowed) {
                if (attacker != null) warnPlayer(attacker, decision.reason)
                return@register false
            }
            true
        }

        // 4. Direct AttackEntity & UseEntity protection (ItemFrames, ArmorStands, Villagers, Pets — H-10)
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
                isVictimActiveTrespasser = (entity as? ServerPlayer)?.let { isMarkedTrespasser(it.uuid) } == true,
                isAdminBypass = isZoneAdmin(player)
            )
            if (!decision.allowed) {
                warnPlayer(player, decision.reason)
                return@register InteractionResult.FAIL
            }
            InteractionResult.PASS
        }

        UseEntityCallback.EVENT.register { player, level, _, entity, _ ->
            if (level.isClientSide || player !is ServerPlayer) return@register InteractionResult.PASS
            if (entity is ArmorStand || entity is ItemFrame) {
                val dimId = level.dimension().identifier().toString()
                val decision = ZoneRuntime.policyEvaluator.evaluateInteract(
                    actorUuid = player.uuid,
                    dimensionId = dimId,
                    bx = entity.blockX,
                    by = entity.blockY,
                    bz = entity.blockZ,
                    isAdminBypass = isZoneAdmin(player)
                )
                if (!decision.allowed) {
                    warnPlayer(player, decision.reason)
                    return@register InteractionResult.FAIL
                }
            }
            InteractionResult.PASS
        }

        // 5. Periodic server tick: checkpoints (2 ticks), Graceful Disarm, ActionBar badges, /zone view particles, and eviction worker
        var tickCounter = 0
        ServerTickEvents.END_SERVER_TICK.register { server ->
            tickCounter++
            if (tickCounter % 2 == 0) {
                tickPlayerCheckpointsAndSuitPolicies(server)
            }
            if (tickCounter % 10 == 0) {
                tickBoundaryVisualizers(server)
            }
            if (tickCounter % 600 == 0) {
                triggerAsyncLeaseEvictions()
            }
        }

        ServerPlayConnectionEvents.DISCONNECT.register { handler, _ ->
            val uuid = handler.player.uuid
            lastSafePos.remove(uuid)
            lastPrimaryZoneId.remove(uuid)
            trespassTrackers.remove(uuid)
            markedTrespassers.remove(uuid)
            withdrawOnlySessions.remove(uuid)
            flightDisarmFallGraceUntilMs.remove(uuid)
            activeVisualizersUntilMs.remove(uuid)
            lastWarnMs.remove(uuid)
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
            WindChargeItem::class.java.isAssignableFrom(itemClass)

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
            val combatTagged = SuitFlightController.isCombatTagged(uuid, nowMs)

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

            val entry = evaluator.evaluateEntry(uuid, dimId, player.x, player.y, player.z, combatTagged, isAdmin, now)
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
                    handleUnauthorizedPresence(server, player, entry.zone, "출입 금지: ${entry.reason}", nowMs)
                    continue
                }
                is EntryDecision.DenyUnauthorized -> {
                    handleUnauthorizedPresence(server, player, entry.zone, "[${entry.zone.displayName}] 승선권/출입 권한이 없는 구역입니다.", nowMs)
                    continue
                }
            }

            // Graceful Disarm Suit Policy enforcement (ADR-016)
            val suitPolicy = evaluator.evaluateSuitPolicy(uuid, dimId, player.x, player.y, player.z, isAdmin, now)
            if (!suitPolicy.combatModeAllowed && SuitCombatModeController.isInCombatMode(uuid)) {
                SuitCombatModeController.exitCombatMode(player, notify = false)
                warnPlayer(player, "[${suitPolicy.primaryZone?.displayName ?: "Zone"}] 무장 해제 구역: 전투 모드가 안전하게 종료되었습니다.")
            }
            if (!suitPolicy.flightAllowed && !player.onGround() && !player.abilities.flying && player.deltaMovement.y > 0.15) {
                // Graceful descent: dampen upward propulsion and grant brief fall-damage exemption
                val vel = player.deltaMovement
                player.setDeltaMovement(vel.x * 0.7, vel.y.coerceAtMost(0.05), vel.z * 0.7)
                player.needsSync = true
                flightDisarmFallGraceUntilMs[uuid] = nowMs + FLIGHT_DISARM_FALL_GRACE_MS
                warnPlayer(player, "[${suitPolicy.primaryZone?.displayName ?: "Zone"}] 비행 제한 구역: 추진 감속 및 안전 착륙 유도 중.")
            }
        }
    }

    private fun handleUnauthorizedPresence(
        server: MinecraftServer,
        player: ServerPlayer,
        zone: ZoneRecord,
        message: String,
        nowMs: Long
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
        if (zone.trespassPolicy == TrespassPolicy.ALLOW_PASS) return
        val graceMs = zone.trespassGraceSeconds * 1_000L
        val tracker = trespassTrackers.compute(uuid) { _, existing ->
            if (existing != null && existing.zoneId == zone.zoneId) existing
            else TrespassTracker(zone.zoneId, nowMs + graceMs)
        }!!

        val remainingMs = tracker.deadlineMs - nowMs
        if (remainingMs > 0L) {
            val sec = ((remainingMs + 999L) / 1_000L).toInt()
            val actionText = if (zone.trespassPolicy == TrespassPolicy.EVICT_TO_POINT) "강제 퇴거" else "적대(TRESPASSER) 전환"
            player.sendOverlayMessage(
                Component.literal("[경고] $message (${sec}초 후 $actionText)").withStyle(ChatFormatting.RED)
            )
            return
        }

        when (zone.trespassPolicy) {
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
            for (zone in nearby.take(4)) {
                val state = evaluator.effectiveOperationalState(zone, snapshot, now)
                val particle = when (state) {
                    ZoneOperationalState.BREACHED -> ParticleTypes.FLAME
                    ZoneOperationalState.RESTRICTED -> ParticleTypes.SOUL_FIRE_FLAME
                    ZoneOperationalState.DUEL_COMBAT -> ParticleTypes.CRIT
                    ZoneOperationalState.SAFE_HARBOR -> ParticleTypes.END_ROD
                }
                val pts = zone.bounds.sampleWireframePoints(player.y + 1.0, maxPoints = 120)
                for (pt in pts) {
                    val dx = pt.x - player.x
                    val dz = pt.z - player.z
                    if (dx * dx + dz * dz <= 64.0 * 64.0) {
                        level.sendParticles(player, particle, true, false, pt.x, pt.y, pt.z, 1, 0.0, 0.0, 0.0, 0.0)
                    }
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

    private fun triggerAsyncLeaseEvictions() {
        if (Suit.isShuttingDown) return
        val handle = DatabaseManager.handleOrNull() ?: return
        Suit.ioScope.launch {
            runCatching {
                ZoneRuntime.createService(handle).dispatchExpiredLeaseEvictions(ZoneRuntime.compositeEvictionHandler)
            }.onFailure { ex ->
                Suit.logger.error("Failed to dispatch expired zone lease evictions", ex)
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
