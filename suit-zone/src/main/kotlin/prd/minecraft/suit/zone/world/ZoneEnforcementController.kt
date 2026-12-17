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
import net.minecraft.network.chat.Component
import prd.minecraft.suit.core.gui.SuitTelemetryApi
import net.minecraft.server.level.ServerBossEvent
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.sounds.SoundEvents
import net.minecraft.sounds.SoundSource
import net.minecraft.tags.BlockTags
import net.minecraft.tags.DamageTypeTags
import net.minecraft.tags.ItemTags
import net.minecraft.world.Container
import net.minecraft.world.InteractionHand
import net.minecraft.world.InteractionResult
import net.minecraft.world.MenuProvider
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.OwnableEntity
import net.minecraft.world.entity.animal.equine.AbstractChestedHorse
import net.minecraft.world.entity.animal.golem.IronGolem
import net.minecraft.world.entity.decoration.ArmorStand
import net.minecraft.world.entity.decoration.ItemFrame
import net.minecraft.world.entity.monster.Enemy
import net.minecraft.world.entity.npc.villager.AbstractVillager
import net.minecraft.world.entity.vehicle.ContainerEntity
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
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.DoorBlock
import net.minecraft.world.level.block.FenceGateBlock
import net.minecraft.world.level.block.StainedGlassBlock
import net.minecraft.world.level.block.StainedGlassPaneBlock
import net.minecraft.world.level.block.TrapDoorBlock
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.phys.HitResult
import net.minecraft.world.phys.Vec3
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.combat.CombatTagTracker
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.zone.BoundaryActionKind
import prd.minecraft.suit.zone.ContainerAccessDecision
import prd.minecraft.suit.zone.ShieldImpactResult
import prd.minecraft.suit.zone.TrespassPolicy
import prd.minecraft.suit.zone.ZoneRecord
import prd.minecraft.suit.zone.ZoneRuntime
import prd.minecraft.suit.zone.ZoneShieldDamageKind
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import prd.minecraft.suit.zone.collapseShieldToBreached

/**
 * Server-thread runtime enforcement controller for `:suit-zone` (`ADR-016`, `C-2`, `H-10`).
 */
object ZoneEnforcementController {
    data class WithdrawOnlySession(
        val zoneId: UUID,
        val leaseId: UUID,
        val graceEndsAt: Instant
    )

    data class OpenContainerSession(
        val dimId: String,
        val positions: List<BlockPos>
    )

    enum class OpenContainerVerdict {
        ALLOW_FULL,
        ALLOW_WITHDRAW_ONLY,
        DENY_CLOSED
    }

    internal data class SafePos(val dimId: String, val x: Double, val y: Double, val z: Double)
    internal data class TrespassTracker(val zoneId: UUID, val deadlineMs: Long)

    private const val ACTIONBAR_WARN_COOLDOWN_MS: Long = 1_500L

    internal val lastSafePos = ConcurrentHashMap<UUID, SafePos>()
    internal val lastPrimaryZoneId = ConcurrentHashMap<UUID, UUID>()
    internal val trespassTrackers = ConcurrentHashMap<UUID, TrespassTracker>()
    internal val markedTrespassers = ConcurrentHashMap<UUID, UUID>() // playerUuid -> zoneId
    internal val withdrawOnlySessions = ConcurrentHashMap<UUID, WithdrawOnlySession>()
    internal val openContainerSessions = ConcurrentHashMap<UUID, OpenContainerSession>()
    internal val flightDisarmFallGraceUntilMs = ConcurrentHashMap<UUID, Long>()
    internal val activeVisualizersUntilMs = ConcurrentHashMap<UUID, Long>()
    private val lastWarnMs = ConcurrentHashMap<UUID, Long>()
    internal val shieldBossBars = ConcurrentHashMap<UUID, ServerBossEvent>() // rootZoneId -> BossBar
    private var explosionShieldHitTick: Long = Long.MIN_VALUE
    private val explosionShieldHitsThisTick = HashSet<Pair<UUID, Long>>()

    fun isZoneAdmin(player: ServerPlayer): Boolean =
        prd.minecraft.suit.core.command.SuitCommandAuthz.isAdmin(player)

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

    fun hasMarkedTrespasserInZone(zoneId: UUID): Boolean = markedTrespassers.values.any { it == zoneId }

    internal fun worldModifyingPlacePositions(
        pos: BlockPos,
        direction: Direction,
        isEndCrystal: Boolean
    ): List<BlockPos> =
        if (isEndCrystal) {
            listOf(pos, pos.relative(direction), pos.above()).distinct()
        } else {
            listOf(pos, pos.relative(direction)).distinct()
        }

    internal fun raycastItemPlacePositions(
        hitPos: BlockPos,
        direction: Direction,
        isPlaceOnWater: Boolean
    ): List<BlockPos> =
        if (isPlaceOnWater) {
            val adjPos = hitPos.relative(direction)
            listOf(hitPos, adjPos, hitPos.above(), adjPos.above()).distinct()
        } else {
            listOf(hitPos, hitPos.relative(direction)).distinct()
        }

    fun activeWithdrawOnlySession(playerUuid: UUID): WithdrawOnlySession? = withdrawOnlySessions[playerUuid]

    fun activeOpenContainerSession(playerUuid: UUID): OpenContainerSession? = openContainerSessions[playerUuid]

    fun trackOpenContainerSession(playerUuid: UUID, dimId: String, positions: List<BlockPos>) {
        if (positions.isNotEmpty()) {
            openContainerSessions[playerUuid] = OpenContainerSession(dimId, positions)
        }
    }

    fun clearWithdrawOnlySession(playerUuid: UUID) {
        withdrawOnlySessions.remove(playerUuid)
    }

    fun clearOpenContainerSessions(playerUuid: UUID) {
        withdrawOnlySessions.remove(playerUuid)
        openContainerSessions.remove(playerUuid)
    }

    internal fun clearContainerSessionsIfInventoryMenu(playerUuid: UUID, isInventoryMenu: Boolean) {
        if (!isInventoryMenu) return
        withdrawOnlySessions.remove(playerUuid)
        openContainerSessions.remove(playerUuid)
    }

    internal fun clearWithdrawOnlyIfInventoryMenu(playerUuid: UUID, isInventoryMenu: Boolean) {
        if (!isInventoryMenu) return
        withdrawOnlySessions.remove(playerUuid)
    }

    fun activateWithdrawOnlySession(playerUuid: UUID, session: WithdrawOnlySession) {
        withdrawOnlySessions[playerUuid] = session
    }

    /**
     * Re-evaluates a player's currently open container against the live `ZoneSnapshotCache` (`AUD-14`, `INV-ZONE-002`).
     * Immediately upgrades to `WITHDRAW_ONLY` on `ACTIVE -> EVICTION_GRACE` or closes the container on `Deny`.
     */
    fun reevaluateOpenContainerSession(
        player: ServerPlayer,
        tracked: OpenContainerSession,
        now: Instant = Instant.now()
    ): OpenContainerVerdict {
        var strictestWithdrawOnly: ContainerAccessDecision.AllowWithdrawOnly? = null
        var cachedAdmin: Boolean? = null
        fun isAdmin(): Boolean = cachedAdmin ?: isZoneAdmin(player).also { cachedAdmin = it }
        for (cPos in tracked.positions) {
            when (val decision = ZoneRuntime.policyEvaluator.evaluateContainerAccess(
                actorUuid = player.uuid,
                dimensionId = tracked.dimId,
                bx = cPos.x,
                by = cPos.y,
                bz = cPos.z,
                isAdminBypass = false,
                now = now
            )) {
                is ContainerAccessDecision.Deny -> {
                    if (isAdmin()) {
                        withdrawOnlySessions.remove(player.uuid)
                        return OpenContainerVerdict.ALLOW_FULL
                    }
                    clearOpenContainerSessions(player.uuid)
                    player.closeContainer()
                    SuitTelemetryApi.publishActionBar(
                        player,
                        SuitTelemetryApi.HudChannelPriority.CRITICAL_ALERT,
                        3_000L,
                        Component.literal("보호구역 컨테이너 접근 권한이 만료 또는 회수되어 닫혔습니다.")
                            .withStyle(ChatFormatting.RED)
                    )
                    return OpenContainerVerdict.DENY_CLOSED
                }
                is ContainerAccessDecision.AllowWithdrawOnly -> {
                    if (isAdmin()) {
                        withdrawOnlySessions.remove(player.uuid)
                        return OpenContainerVerdict.ALLOW_FULL
                    }
                    if (strictestWithdrawOnly == null || decision.graceEndsAt.isBefore(strictestWithdrawOnly.graceEndsAt)) {
                        strictestWithdrawOnly = decision
                    }
                }
                is ContainerAccessDecision.AllowFull -> Unit
            }
        }
        return if (strictestWithdrawOnly != null) {
            withdrawOnlySessions[player.uuid] = WithdrawOnlySession(
                zoneId = strictestWithdrawOnly.zone.zoneId,
                leaseId = strictestWithdrawOnly.leaseId,
                graceEndsAt = strictestWithdrawOnly.graceEndsAt
            )
            OpenContainerVerdict.ALLOW_WITHDRAW_ONLY
        } else {
            withdrawOnlySessions.remove(player.uuid)
            OpenContainerVerdict.ALLOW_FULL
        }
    }

    fun enableBoundaryView(playerUuid: UUID, durationSeconds: Int = 30) {
        val clamped = durationSeconds.coerceIn(5, 120)
        activeVisualizersUntilMs[playerUuid] = CombatTagTracker.monotonicMillis() + clamped * 1_000L
    }

    fun disableBoundaryView(playerUuid: UUID) {
        activeVisualizersUntilMs.remove(playerUuid)
    }

    fun isBoundaryViewActive(playerUuid: UUID): Boolean {
        val until = activeVisualizersUntilMs[playerUuid] ?: return false
        return CombatTagTracker.monotonicMillis() < until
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
        openContainerSessions.clear()
        flightDisarmFallGraceUntilMs.clear()
        activeVisualizersUntilMs.clear()
        lastWarnMs.clear()
        for (bar in shieldBossBars.values) {
            bar.removeAllPlayers()
        }
        shieldBossBars.clear()
        explosionShieldHitTick = Long.MIN_VALUE
        explosionShieldHitsThisTick.clear()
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
        if (attacker != null && ZoneRuntime.policyEvaluator.isFriendlyToShieldRoot(attacker.uuid, targetZone)) {
            return
        }
        val impact = ZoneRuntime.shieldCombatEngine.absorbHostileHit(
            targetZone = targetZone,
            rawDamage = rawDamage,
            kind = kind,
            evaluator = ZoneRuntime.policyEvaluator
        )
        dispatchShieldImpactEffectsAndPersist(level, impact, impactPos, attacker)
    }

    fun dispatchShieldImpactEffectsAndPersist(
        level: ServerLevel,
        impact: ShieldImpactResult,
        impactPos: Vec3,
        attacker: ServerPlayer?
    ) {
        if (!impact.absorbed || impact.zone == null) return
        val root = impact.zone

        level.sendParticles(ParticleTypes.ELECTRIC_SPARK, impactPos.x, impactPos.y, impactPos.z, 12, 0.35, 0.35, 0.35, 0.08)
        level.sendParticles(ParticleTypes.SOUL_FIRE_FLAME, impactPos.x, impactPos.y, impactPos.z, 5, 0.25, 0.25, 0.25, 0.02)

        if (impact.collapsedToBreached) {
            level.playSound(null, impactPos.x, impactPos.y, impactPos.z, SoundEvents.BEACON_DEACTIVATE, SoundSource.BLOCKS, 1.5f, 0.6f)
            level.playSound(null, impactPos.x, impactPos.y, impactPos.z, SoundEvents.GLASS_BREAK, SoundSource.BLOCKS, 1.5f, 0.7f)
            val collapseMsg = Component.literal(
                "[방어막 붕괴] [${root.displayName}] 플라즈마 방어막이 붕괴되었습니다! (30초간 재가동 대기)"
            ).withStyle(ChatFormatting.RED)
            for (nearby in level.players()) {
                if (nearby.distanceToSqr(impactPos) <= 96.0 * 96.0) {
                    nearby.sendSystemMessage(collapseMsg)
                    SuitTelemetryApi.publishActionBar(
                        nearby,
                        SuitTelemetryApi.HudChannelPriority.CRITICAL_ALERT,
                        4_000L,
                        collapseMsg
                    )
                }
            }
            val handle = DatabaseManager.handleOrNull()
            if (handle == null || SuitCoreRuntime.isShuttingDown) {
                ZoneRuntime.shieldCombatEngine.markCollapseFailed(root.zoneId, impact.shieldEpoch)
            } else {
                SuitCoreRuntime.ioScope.launch {
                    val persisted = runCatching {
                        ZoneRuntime.createService(handle).collapseShieldToBreached(
                            root.zoneId,
                            expectedEpoch = impact.shieldEpoch
                        ).success
                    }.onFailure { ex ->
                        SuitCoreRuntime.logger.error("Failed to persist shield collapse for zone {}", root.zoneKey, ex)
                    }.getOrDefault(false)
                    if (!persisted) {
                        ZoneRuntime.shieldCombatEngine.markCollapseFailed(root.zoneId, impact.shieldEpoch)
                    }
                }
            }
        } else {
            level.playSound(null, impactPos.x, impactPos.y, impactPos.z, SoundEvents.RESPAWN_ANCHOR_CHARGE, SoundSource.BLOCKS, 0.65f, 1.6f)
            if (attacker != null) {
                val pct = if (impact.maxHp > 0L) (impact.remainingHp * 100L / impact.maxHp) else 0L
                val msg = if (impact.damageDealt == 0L && impact.maxHp > 0L) {
                    "[방어막] ${root.displayName}: 과충전 무적 (${impact.remainingHp}/${impact.maxHp})"
                } else {
                    "[방어막] ${root.displayName}: ${impact.remainingHp}/${impact.maxHp} (${pct}%) [-${impact.damageDealt}]"
                }
                SuitTelemetryApi.publishActionBar(
                    attacker,
                    SuitTelemetryApi.HudChannelPriority.SHIELD_COMBAT,
                    1_800L,
                    Component.literal(msg).withStyle(ChatFormatting.AQUA)
                )
            }
        }
    }

    fun register() {
        // Virtual Mothership safezone fallback is owned by suit-mothership -> VesselCoreModule (INV-MOD-001);
        // ZoneRuntime.shieldBatteryCostProvider is wired in ZoneModuleBootstrap.onInitialize().
        prd.minecraft.suit.core.gui.SuitGuiApi.zoneContainerAccessPort =
            object : prd.minecraft.suit.core.gui.SuitGuiApi.ZoneContainerAccessPort {
                override fun isWithdrawOnly(playerUuid: UUID): Boolean =
                    activeWithdrawOnlySession(playerUuid) != null

                override fun reevaluateOpenContainer(player: ServerPlayer): prd.minecraft.suit.core.gui.SuitGuiApi.ZoneContainerAccessState {
                    val now = Instant.now()
                    val tracked = activeOpenContainerSession(player.uuid)
                    if (tracked != null) {
                        return when (reevaluateOpenContainerSession(player, tracked, now)) {
                            OpenContainerVerdict.DENY_CLOSED -> prd.minecraft.suit.core.gui.SuitGuiApi.ZoneContainerAccessState.DENY_CLOSED
                            OpenContainerVerdict.ALLOW_WITHDRAW_ONLY -> prd.minecraft.suit.core.gui.SuitGuiApi.ZoneContainerAccessState.WITHDRAW_ONLY
                            OpenContainerVerdict.ALLOW_FULL -> prd.minecraft.suit.core.gui.SuitGuiApi.ZoneContainerAccessState.ALLOW_FULL
                        }
                    }
                    val session = activeWithdrawOnlySession(player.uuid)
                    if (session != null) {
                        if (ZoneWithdrawOnlyGuard.isSessionActive(session.graceEndsAt, now)) {
                            return prd.minecraft.suit.core.gui.SuitGuiApi.ZoneContainerAccessState.WITHDRAW_ONLY
                        }
                        clearOpenContainerSessions(player.uuid)
                        player.closeContainer()
                        return prd.minecraft.suit.core.gui.SuitGuiApi.ZoneContainerAccessState.DENY_CLOSED
                    }
                    return prd.minecraft.suit.core.gui.SuitGuiApi.ZoneContainerAccessState.ALLOW_FULL
                }

                override fun reattachBlockContainer(player: ServerPlayer, pos: BlockPos) {
                    val now = Instant.now()
                    val dimId = ZoneBoundaryGuard.dimId(player.level())
                    val checkPositions = listOf(pos)
                    when (val decision = ZoneRuntime.policyEvaluator.evaluateContainerAccess(
                        actorUuid = player.uuid,
                        dimensionId = dimId,
                        bx = pos.x,
                        by = pos.y,
                        bz = pos.z,
                        isAdminBypass = false,
                        now = now
                    )) {
                        is ContainerAccessDecision.AllowFull -> {
                            clearWithdrawOnlySession(player.uuid)
                            trackOpenContainerSession(player.uuid, dimId, checkPositions)
                        }
                        is ContainerAccessDecision.AllowWithdrawOnly -> {
                            trackOpenContainerSession(player.uuid, dimId, checkPositions)
                            if (isZoneAdmin(player)) {
                                clearWithdrawOnlySession(player.uuid)
                            } else {
                                activateWithdrawOnlySession(
                                    player.uuid,
                                    WithdrawOnlySession(
                                        zoneId = decision.zone.zoneId,
                                        leaseId = decision.leaseId,
                                        graceEndsAt = decision.graceEndsAt
                                    )
                                )
                            }
                        }
                        is ContainerAccessDecision.Deny -> {
                            clearWithdrawOnlySession(player.uuid)
                            trackOpenContainerSession(player.uuid, dimId, checkPositions)
                        }
                    }
                }

                override fun isPublicMothershipZone(level: ServerLevel, pos: BlockPos): Boolean {
                    val dimId = ZoneBoundaryGuard.dimId(level)
                    val primary = ZoneRuntime.policyEvaluator.primaryZoneAt(dimId, pos.x + 0.5, pos.y + 0.5, pos.z + 0.5)
                        ?: return false
                    return primary.zoneType == prd.minecraft.suit.zone.ZoneType.MOTHERSHIP ||
                        primary.zoneType == prd.minecraft.suit.zone.ZoneType.ADMIN_PUBLIC
                }

                override fun isBreachedContainer(level: ServerLevel, pos: BlockPos): Boolean {
                    val dimId = ZoneBoundaryGuard.dimId(level)
                    val snap = ZoneRuntime.snapshotCache.snapshot()
                    val primary = snap.primaryZoneAt(
                        dimId,
                        pos.x + 0.5,
                        pos.y + 0.5,
                        pos.z + 0.5,
                        ZoneRuntime.snapshotCache.currentVirtualMothership()
                    ) ?: return false
                    return ZoneRuntime.policyEvaluator.isTrueSiegeBreached(primary, snap, Instant.now())
                }
            }

        // 1. Block break protection (hull preservation, EVICTION_GRACE, RBAC/ACL, Protoss Shield absorption)
        PlayerBlockBreakEvents.BEFORE.register { level, player, pos, state, _ ->
            if (player !is ServerPlayer) return@register true
            val dimId = ZoneBoundaryGuard.dimId(level)
            val decision = ZoneRuntime.policyEvaluator.evaluateBlockBreak(
                actorUuid = player.uuid,
                dimensionId = dimId,
                bx = pos.x,
                by = pos.y,
                bz = pos.z,
                isBreachableBlock = isBreachableBlock(state),
                isAdminBypass = false,
                actorX = player.x,
                actorY = player.y,
                actorZ = player.z
            )
            if (!decision.allowed) {
                if (isZoneAdmin(player)) return@register true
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
            val dimId = ZoneBoundaryGuard.dimId(level)
            var cachedAdmin: Boolean? = null
            fun isAdmin(): Boolean = cachedAdmin ?: isZoneAdmin(player).also { cachedAdmin = it }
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

            val isInventoryMenu = player.containerMenu === player.inventoryMenu
            if (isContainerBlock && !skipsBlockUse) {
                // Inspect BOTH halves of a double chest and connected SideChainPartBlock segments (e.g. shelves) so straddling a subzone boundary cannot bypass protection (H-8)
                val sideChain = (state.block as? net.minecraft.world.level.block.SideChainPartBlock)
                    ?.getAllBlocksConnectedTo(level, pos)
                    .orEmpty()
                val checkPositions = ZoneWithdrawOnlyGuard.collectContainerPositions(
                    primary = pos,
                    partner = ZoneBoundaryGuard.connectedDoubleChestPartner(level, pos),
                    sideChainConnected = sideChain
                )
                var strictestWithdrawOnly: ContainerAccessDecision.AllowWithdrawOnly? = null
                for (cPos in checkPositions) {
                    when (val decision = ZoneRuntime.policyEvaluator.evaluateContainerAccess(
                        actorUuid = player.uuid,
                        dimensionId = dimId,
                        bx = cPos.x,
                        by = cPos.y,
                        bz = cPos.z,
                        isAdminBypass = false
                    )) {
                        is ContainerAccessDecision.Deny -> {
                            if (isAdmin()) {
                                strictestWithdrawOnly = null
                                break
                            }
                            warnPlayer(player, decision.reason)
                            return@register InteractionResult.FAIL
                        }
                        is ContainerAccessDecision.AllowWithdrawOnly -> {
                            if (isAdmin()) {
                                strictestWithdrawOnly = null
                                break
                            }
                            if (strictestWithdrawOnly == null || decision.graceEndsAt.isBefore(strictestWithdrawOnly.graceEndsAt)) {
                                strictestWithdrawOnly = decision
                            }
                        }
                        is ContainerAccessDecision.AllowFull -> Unit
                    }
                }
                val heldStackForContainer = player.getItemInHand(hand)
                val isMenuContainer = blockEntity is MenuProvider ||
                    blockEntity is prd.minecraft.suit.core.gui.SuitGuiApi.SuitSguiBlockContainer
                // Audit AUD-08 / INV-ZONE-001/002/005: Jukebox/ChiseledBookShelf (!MenuProvider) and OFF_HAND clicks on
                // ANY Container/MenuProvider fall through to ItemStack.useOn(placePos) in MC 26.3 ServerPlayerGameMode.useItemOn.
                // Enforce evaluateBlockPlace before returning PASS so blocks/TNT/fire/crystals cannot be placed across or inside zones.
                if ((hand == InteractionHand.OFF_HAND || !isMenuContainer) &&
                    isWorldModifyingItem(heldStackForContainer)
                ) {
                    val placePos = pos.relative(hitResult.direction)
                    val targetDecision = ZoneRuntime.policyEvaluator.evaluateBlockPlace(
                        actorUuid = player.uuid,
                        dimensionId = dimId,
                        bx = pos.x,
                        by = pos.y,
                        bz = pos.z,
                        isAdminBypass = false
                    )
                    if (!targetDecision.allowed && !isAdmin()) {
                        warnPlayer(player, targetDecision.reason)
                        return@register InteractionResult.FAIL
                    }
                    val placeDecision = ZoneRuntime.policyEvaluator.evaluateBlockPlace(
                        actorUuid = player.uuid,
                        dimensionId = dimId,
                        bx = placePos.x,
                        by = placePos.y,
                        bz = placePos.z,
                        isAdminBypass = false
                    )
                    if (!placeDecision.allowed && !isAdmin()) {
                        warnPlayer(player, placeDecision.reason)
                        return@register InteractionResult.FAIL
                    }
                }
                if (strictestWithdrawOnly != null) {
                    val isShelf = state.block is net.minecraft.world.level.block.ShelfBlock
                    val isPowered = isShelf && state.getValue(net.minecraft.world.level.block.ShelfBlock.POWERED)
                    if (ZoneWithdrawOnlyGuard.isPoweredShelfBlockedInWithdrawOnly(isShelf, isPowered)) {
                        warnPlayer(player, "[Zone] 반출 유예(WITHDRAW_ONLY) 기간에는 전원 선반(Shelf) 핫바 스왑을 사용할 수 없습니다.")
                        return@register InteractionResult.FAIL
                    }
                    // Audit H-13: Non-MenuProvider containers (DecoratedPot, ChiseledBookShelf, Jukebox, etc.) accept
                    // direct right-click item insertion without opening a menu; block insertion during WITHDRAW_ONLY!
                    if (!isMenuContainer && !heldStackForContainer.isEmpty) {
                        warnPlayer(player, "임대 만료 유예 기간에는 물품을 넣을 수 없습니다.")
                        return@register InteractionResult.FAIL
                    }
                    if (isInventoryMenu) {
                        trackOpenContainerSession(player.uuid, dimId, checkPositions)
                        withdrawOnlySessions[player.uuid] = WithdrawOnlySession(
                            zoneId = strictestWithdrawOnly.zone.zoneId,
                            leaseId = strictestWithdrawOnly.leaseId,
                            graceEndsAt = strictestWithdrawOnly.graceEndsAt
                        )
                    }
                    SuitTelemetryApi.publishActionBar(
                        player,
                        SuitTelemetryApi.HudChannelPriority.SHIELD_COMBAT,
                        2_000L,
                        Component.literal("임대 만료 유예 중입니다. 컨테이너에서 물품 회수만 가능합니다.")
                            .withStyle(ChatFormatting.GOLD)
                    )
                    return@register InteractionResult.PASS
                } else {
                    clearWithdrawOnlyIfInventoryMenu(player.uuid, isInventoryMenu)
                    if (isInventoryMenu) {
                        if (isMenuContainer) {
                            trackOpenContainerSession(player.uuid, dimId, checkPositions)
                        } else {
                            openContainerSessions.remove(player.uuid)
                        }
                    }
                    return@register InteractionResult.PASS
                }
            } else {
                clearContainerSessionsIfInventoryMenu(player.uuid, isInventoryMenu)
            }

            // World-modifying item check (BlockItem, buckets, flint & steel, crystals, armor stands, boats, minecarts, tools, etc. — C-2)
            val heldStack = player.getItemInHand(hand)
            if (isWorldModifyingItem(heldStack)) {
                val positionsToCheck = worldModifyingPlacePositions(
                    pos = pos,
                    direction = hitResult.direction,
                    isEndCrystal = heldStack.item is EndCrystalItem
                )
                for (checkPos in positionsToCheck) {
                    val decision = ZoneRuntime.policyEvaluator.evaluateBlockPlace(
                        actorUuid = player.uuid,
                        dimensionId = dimId,
                        bx = checkPos.x,
                        by = checkPos.y,
                        bz = checkPos.z,
                        isAdminBypass = false
                    )
                    if (!decision.allowed) {
                        if (isAdmin()) return@register InteractionResult.PASS
                        warnPlayer(player, decision.reason)
                        return@register InteractionResult.FAIL
                    }
                }
            }

            // General block interaction (doors, levers, buttons, ender chest, etc.)
            val interactDecision = ZoneRuntime.policyEvaluator.evaluateInteract(
                actorUuid = player.uuid,
                dimensionId = dimId,
                bx = pos.x,
                by = pos.y,
                bz = pos.z,
                isAdminBypass = false
            )
            if (!interactDecision.allowed && !isAdmin()) {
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

            val fluidMode = when {
                item === net.minecraft.world.item.Items.BUCKET ||
                    item is BottleItem ||
                    item is PlaceOnWaterBlockItem -> ClipContext.Fluid.SOURCE_ONLY
                item is BoatItem -> ClipContext.Fluid.ANY
                else -> ClipContext.Fluid.NONE
            }
            val reach = player.blockInteractionRange().coerceAtLeast(5.0)
            val eye = player.eyePosition
            val end = eye.add(player.lookAngle.scale(reach))
            val hit = level.clip(ClipContext(eye, end, ClipContext.Block.OUTLINE, fluidMode, player))
            if (hit.type == HitResult.Type.BLOCK) {
                val dimId = ZoneBoundaryGuard.dimId(level)
                val hitPos = hit.blockPos
                val positionsToCheck = raycastItemPlacePositions(
                    hitPos = hitPos,
                    direction = hit.direction,
                    isPlaceOnWater = item is PlaceOnWaterBlockItem
                )
                for (checkPos in positionsToCheck) {
                    val decision = ZoneRuntime.policyEvaluator.evaluateBlockPlace(
                        actorUuid = player.uuid,
                        dimensionId = dimId,
                        bx = checkPos.x,
                        by = checkPos.y,
                        bz = checkPos.z,
                        isAdminBypass = false
                    )
                    if (!decision.allowed) {
                        if (isZoneAdmin(player)) return@register InteractionResult.PASS
                        warnPlayer(player, decision.reason)
                        return@register InteractionResult.FAIL
                    }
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
            val monoNowMs = CombatTagTracker.monotonicMillis()
            if (entity is ServerPlayer && damageSource.`is`(DamageTypeTags.IS_FALL)) {
                val graceUntil = flightDisarmFallGraceUntilMs[entity.uuid]
                if (graceUntil != null && monoNowMs <= graceUntil) {
                    flightDisarmFallGraceUntilMs.remove(entity.uuid)
                    return@register false
                }
            }

            val level = entity.level()
            val dimId = ZoneBoundaryGuard.dimId(level)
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
                    val originDuck = (damageSource.directEntity as? SuitProjectileOriginDuck)?.takeIf { it.suitHasOrigin() }
                    val safezoneBlocked = ZoneBoundaryGuard.isExplosionShieldImpactBlockedBySafezone(
                        evaluator = ZoneRuntime.policyEvaluator,
                        explosionDim = dimId,
                        explosionX = fromX,
                        explosionY = fromY,
                        explosionZ = fromZ,
                        launchDim = if (originDuck != null) (originDuck.suitOriginDimension() ?: dimId) else null,
                        launchX = originDuck?.suitOriginX() ?: 0.0,
                        launchY = originDuck?.suitOriginY() ?: 0.0,
                        launchZ = originDuck?.suitOriginZ() ?: 0.0,
                        causerDim = attacker?.let { ZoneBoundaryGuard.dimId(it.level()) },
                        causerX = attacker?.x ?: 0.0,
                        causerY = attacker?.y ?: 0.0,
                        causerZ = attacker?.z ?: 0.0,
                        isCauserAdmin = attacker != null && isZoneAdmin(attacker)
                    )
                    if (expDecision.reason == "shield_absorbed" &&
                        expDecision.zone != null &&
                        level is ServerLevel &&
                        !safezoneBlocked
                    ) {
                        val rootId = ZoneRuntime.shieldCombatEngine.resolveShieldRoot(
                            expDecision.zone,
                            ZoneRuntime.snapshotCache.snapshot()
                        ).zoneId
                        val sourceKey = damageSource.directEntity?.id?.toLong()
                            ?: rawAttacker?.id?.toLong()
                            ?: (java.util.Objects.hash(fromX, fromY, fromZ).toLong() shl 1)
                        val tick = level.gameTime
                        if (explosionShieldHitTick != tick) {
                            explosionShieldHitTick = tick
                            explosionShieldHitsThisTick.clear()
                        }
                        if (explosionShieldHitsThisTick.add(rootId to sourceKey)) {
                            handleShieldImpact(
                                level = level,
                                targetZone = expDecision.zone,
                                impactPos = entity.boundingBox.center,
                                rawDamage = amount.toDouble().coerceAtLeast(6.0),
                                kind = ZoneShieldDamageKind.SIEGE_EXPLOSION,
                                attacker = attacker
                            )
                        }
                    }
                    return@register false
                }
            }

            var cachedAttackerAdmin: Boolean? = null
            fun isAttackerAdmin(): Boolean =
                cachedAttackerAdmin ?: (attacker != null && isZoneAdmin(attacker)).also { cachedAttackerAdmin = it }

            val decision = ZoneRuntime.policyEvaluator.evaluateEntityDamage(
                attackerUuid = attacker?.uuid,
                victimUuid = (entity as? ServerPlayer)?.uuid,
                attackerDim = attacker?.let { ZoneBoundaryGuard.dimId(it.level()) },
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
                isAdminBypass = false
            )
            if (!decision.allowed) {
                if (isAttackerAdmin()) return@register true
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

            // ADR-024 (`INV-SEC-001 ~ 002`): Lock-free orbital security PvP check (Safety Pin, Low-Sec WAR exception, High-Sec retaliation)
            if (entity is ServerPlayer && attacker != null && attacker.uuid != entity.uuid) {
                val secPort = SuitCoreRuntime.capabilities.getOrNull(
                    prd.minecraft.suit.core.persistence.PlanetarySecurityPolicyPort::class.java
                )
                if (secPort != null && secPort.isOrbitalSecurityActive() && !isAttackerAdmin()) {
                    val primary = ZoneRuntime.policyEvaluator.primaryZoneAt(dimId, entity.x, entity.y, entity.z)
                    val isMothership = primary?.zoneType == prd.minecraft.suit.zone.ZoneType.MOTHERSHIP
                    val iff = prd.minecraft.suit.social.SocialRuntime.iffResolver.resolve(
                        attacker.uuid,
                        entity.uuid,
                        prd.minecraft.suit.social.IffContext.COMBAT_DAMAGE
                    )
                    val isWar = iff.relation == prd.minecraft.suit.social.IffRelation.WAR
                    val effState = primary?.let {
                        ZoneRuntime.policyEvaluator.effectiveOperationalState(it, ZoneRuntime.snapshotCache.snapshot(), Instant.now())
                    }
                    val isDuel = effState == prd.minecraft.suit.zone.ZoneOperationalState.DUEL_COMBAT
                    val isOutpostSiege = primary?.zoneType == prd.minecraft.suit.zone.ZoneType.GUILD_OUTPOST &&
                        (effState == prd.minecraft.suit.zone.ZoneOperationalState.SHIELD_ENGAGED ||
                            effState == prd.minecraft.suit.zone.ZoneOperationalState.BREACHED)
                    val verdict = secPort.evaluatePvpLegality(
                        prd.minecraft.suit.core.persistence.SecurityPvpContext(
                            attackerUuid = attacker.uuid,
                            victimUuid = entity.uuid,
                            dimensionId = dimId,
                            x = entity.x,
                            y = entity.y,
                            z = entity.z,
                            isMothershipInterior = isMothership,
                            isFormalGuildWar = isWar,
                            isFormalDuel = isDuel,
                            isGuildOutpostSiege = isOutpostSiege
                        )
                    )
                    if (!verdict.allowDamage) {
                        warnPlayer(attacker, verdict.reason)
                        return@register false
                    }
                    if (verdict.outcome == prd.minecraft.suit.core.persistence.SecurityPvpOutcome.ILLEGAL_HIGH_SEC ||
                        verdict.outcome == prd.minecraft.suit.core.persistence.SecurityPvpOutcome.ILLEGAL_LOW_SEC ||
                        verdict.outcome == prd.minecraft.suit.core.persistence.SecurityPvpOutcome.ENLISTEE_VIOLATION
                    ) {
                        val crimePort = SuitCoreRuntime.capabilities.getOrNull(
                            prd.minecraft.suit.core.persistence.SecurityCrimeReportPort::class.java
                        )
                        val isHighSec = verdict.tier == prd.minecraft.suit.core.persistence.SecurityTier.HIGH_SEC ||
                            verdict.tier == prd.minecraft.suit.core.persistence.SecurityTier.MOTHERSHIP_CORE
                        crimePort?.recordSelfDefenseWindow(entity.uuid, attacker.uuid)
                        crimePort?.recordIllegalPvpAssaultAsync(
                            attackerUuid = attacker.uuid,
                            victimUuid = entity.uuid,
                            dimensionId = dimId,
                            effectiveSecurityMilli = verdict.effectiveSecurityMilli,
                            isHighSec = isHighSec,
                            isEnlisteeViolation = verdict.outcome == prd.minecraft.suit.core.persistence.SecurityPvpOutcome.ENLISTEE_VIOLATION
                        )
                        if (isHighSec) {
                            SuitCoreRuntime.capabilities.getOrNull(
                                prd.minecraft.suit.core.persistence.OrbitalEnforcementPort::class.java
                            )?.dispatchHighSecInterception(
                                targetUuid = attacker.uuid,
                                dimensionId = dimId,
                                x = attacker.x,
                                y = attacker.y,
                                z = attacker.z,
                                effectiveSecurityMilli = verdict.effectiveSecurityMilli,
                                reason = verdict.reason
                            )
                        }
                    }
                }
            }
            true
        }

        // 4. Direct AttackEntity & UseEntity protection (ItemFrames, ArmorStands, ChestBoats/Minecarts, Mules, Villagers, Pets)
        AttackEntityCallback.EVENT.register { player, level, _, entity, _ ->
            if (level.isClientSide || player !is ServerPlayer) return@register InteractionResult.PASS
            val dimId = ZoneBoundaryGuard.dimId(level)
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
                isAdminBypass = false
            )
            if (!decision.allowed) {
                if (isZoneAdmin(player)) return@register InteractionResult.PASS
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

        UseEntityCallback.EVENT.register { player, level, hand, entity, _ ->
            if (level.isClientSide || player !is ServerPlayer) return@register InteractionResult.PASS
            val dimId = ZoneBoundaryGuard.dimId(level)
            if (entity is ArmorStand || entity is ItemFrame) {
                if (entity is ArmorStand && entity.isInvulnerable && entity.entityTags().contains("suit:showroom_booth")) {
                    return@register InteractionResult.PASS
                }
                // ArmorStand & ItemFrame allow removing/rotating equipped items — require BUILD, NOT INTERACT!
                val decision = ZoneRuntime.policyEvaluator.evaluateBlockPlace(
                    actorUuid = player.uuid,
                    dimensionId = dimId,
                    bx = entity.blockX,
                    by = entity.blockY,
                    bz = entity.blockZ,
                    isAdminBypass = false
                )
                if (!decision.allowed && !isZoneAdmin(player)) {
                    warnPlayer(player, decision.reason)
                    return@register InteractionResult.FAIL
                }
            } else if (entity is Container || entity is MenuProvider || entity is ContainerEntity || entity is AbstractChestedHorse) {
                // Chest minecarts, hopper minecarts, chest boats, donkeys/mules/llamas require CONTAINER access!
                val pos = entity.blockPosition()
                when (val decision = ZoneRuntime.policyEvaluator.evaluateContainerAccess(
                    actorUuid = player.uuid,
                    dimensionId = dimId,
                    bx = pos.x,
                    by = pos.y,
                    bz = pos.z,
                    isAdminBypass = false
                )) {
                    is ContainerAccessDecision.AllowFull -> {
                        withdrawOnlySessions.remove(player.uuid)
                        trackOpenContainerSession(player.uuid, dimId, listOf(pos))
                    }
                    is ContainerAccessDecision.AllowWithdrawOnly -> {
                        trackOpenContainerSession(player.uuid, dimId, listOf(pos))
                        if (isZoneAdmin(player)) {
                            withdrawOnlySessions.remove(player.uuid)
                        } else {
                            withdrawOnlySessions[player.uuid] = WithdrawOnlySession(
                                zoneId = decision.zone.zoneId,
                                leaseId = decision.leaseId,
                                graceEndsAt = decision.graceEndsAt
                            )
                            SuitTelemetryApi.publishActionBar(
                                player,
                                SuitTelemetryApi.HudChannelPriority.SHIELD_COMBAT,
                                2_000L,
                                Component.literal("임대 만료 유예 중입니다. 컨테이너에서 물품 회수만 가능합니다.")
                                    .withStyle(ChatFormatting.GOLD)
                            )
                        }
                    }
                    is ContainerAccessDecision.Deny -> {
                        if (isZoneAdmin(player)) {
                            withdrawOnlySessions.remove(player.uuid)
                            trackOpenContainerSession(player.uuid, dimId, listOf(pos))
                        } else {
                            warnPlayer(player, decision.reason)
                            return@register InteractionResult.FAIL
                        }
                    }
                }
            } else if (isNonHostileProtectedEntity(entity)) {
                // Audit AUD-13 / INV-ZONE-001/005: Protect horses, villagers, pets, sheep, Allays, boats, and minecarts
                // against unauthorized mounting, leashing, shearing, milking, trading, or item-giving.
                val held = player.getItemInHand(hand)
                val decision = if (isWorldModifyingItem(held)) {
                    ZoneRuntime.policyEvaluator.evaluateBlockPlace(
                        actorUuid = player.uuid,
                        dimensionId = dimId,
                        bx = entity.blockX,
                        by = entity.blockY,
                        bz = entity.blockZ,
                        isAdminBypass = false
                    )
                } else {
                    ZoneRuntime.policyEvaluator.evaluateInteract(
                        actorUuid = player.uuid,
                        dimensionId = dimId,
                        bx = entity.blockX,
                        by = entity.blockY,
                        bz = entity.blockZ,
                        isAdminBypass = false
                    )
                }
                if (!decision.allowed && !isZoneAdmin(player)) {
                    warnPlayer(player, decision.reason)
                    return@register InteractionResult.FAIL
                }
            }
            InteractionResult.PASS
        }

        // 5. Periodic server tick: checkpoints (2t), visualizers & BossBars (10t), dirty snapshot reconcile (20t), shield DB checkpoints (100t), evictions (600t)
        var tickCounter = 0
        ServerTickEvents.END_SERVER_TICK.register { server ->
            tickCounter++
            if (tickCounter % 2 == 0) {
                ZoneEnforcementTicker.tickPlayerCheckpointsAndSuitPolicies(server)
            }
            if (tickCounter % 10 == 0) {
                ZoneEnforcementTicker.tickBoundaryVisualizers(server)
                ZoneEnforcementTicker.tickShieldBossBars(server)
            }
            if (tickCounter % 20 == 0) {
                ZoneEnforcementTicker.reconcileDirtySnapshots()
            }
            if (tickCounter % 100 == 0) {
                ZoneEnforcementTicker.flushDirtyShieldCheckpoints()
            }
            if (tickCounter % 600 == 0) {
                ZoneEnforcementTicker.triggerAsyncLeaseEvictions()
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
            openContainerSessions.remove(uuid)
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


    fun shouldSkipEvictionOnTrespassPolicy(policy: TrespassPolicy, isBanned: Boolean): Boolean =
        !isBanned && policy == TrespassPolicy.ALLOW_PASS


    internal fun warnPlayer(player: ServerPlayer, message: String) {
        val nowMs = CombatTagTracker.monotonicMillis()
        val prev = lastWarnMs[player.uuid]
        if (prev == null || (nowMs - prev) >= ACTIONBAR_WARN_COOLDOWN_MS) {
            lastWarnMs[player.uuid] = nowMs
            SuitTelemetryApi.publishActionBar(
                player,
                SuitTelemetryApi.HudChannelPriority.CRITICAL_ALERT,
                2_000L,
                Component.literal(localizeZoneReason(message)).withStyle(ChatFormatting.YELLOW)
            )
        }
    }
}
