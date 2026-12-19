package prd.minecraft.suit.core.event

import net.fabricmc.fabric.api.entity.event.v1.ServerEntityLevelChangeEvents
import net.fabricmc.fabric.api.event.Event
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents
import net.fabricmc.fabric.api.event.player.UseBlockCallback
import net.fabricmc.fabric.api.event.player.UseEntityCallback
import net.minecraft.ChatFormatting
import net.minecraft.core.Direction
import net.minecraft.network.chat.Component
import net.minecraft.resources.Identifier
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.InteractionHand
import net.minecraft.world.InteractionResult
import net.minecraft.world.entity.npc.villager.AbstractVillager
import net.minecraft.world.item.Item
import net.minecraft.world.item.Items
import net.minecraft.world.item.NameTagItem
import net.minecraft.world.item.SpawnEggItem
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.gamerules.GameRules
import net.minecraft.world.level.portal.PortalShape
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.config.SystemParameterSnapshot
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.command.SuitCommandAuthz
import prd.minecraft.suit.thread.ServerSessionGuard
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure, toggleable 0-Mixin vanilla runtime policy guard (`ADR-029`).
 *
 * Uses a late Fabric event phase ([VANILLA_POLICY_PHASE]) ordered strictly after [Event.DEFAULT_PHASE]
 * so `:suit-exosuit` Combat Mode, `:suit-ops` Vanish, and `:suit-zone` handlers always evaluate first.
 *
 * IMPORTANT: Never modifies global `SPAWN_MOBS`, `RANDOM_TICK_SPEED`, or `ADVANCE_WEATHER` because
 * MC 26.3 `ServerLevel#getGameRules()` shares ONE server-global `MinecraftServer.gameRules` instance.
 */
object VanillaRuntimePolicyGuard {
    const val PARAM_APPLY_GAMERULES: String = "core.vanilla.apply_recommended_gamerules"
    const val PARAM_BLOCK_VILLAGER_TRADING: String = "core.vanilla.block_villager_trading"
    const val PARAM_BLOCK_NETHER: String = "core.vanilla.block_nether_dimension"
    const val PARAM_BLOCK_END: String = "core.vanilla.block_end_dimension"

    val VANILLA_POLICY_PHASE: Identifier = Identifier.parse("suit:vanilla_policy")

    private const val MSG_VILLAGER_BLOCKED = "바닐라 주민 거래는 비활성화되어 있습니다. 바자(/bazaar) 및 경매장(/ah)을 이용해 주세요."
    private const val MSG_NETHER_BLOCKED = "네더 차원은 비활성화되어 있습니다. 관련 자원은 바자·보급소·특수 행성에서 공급됩니다."
    private const val MSG_END_BLOCKED = "엔드 차원은 비활성화되어 있습니다. 관련 자원은 바자·보급소·특수 행성에서 공급됩니다."

    private val registered = AtomicBoolean(false)

    data class PolicyConfig(
        val applyRecommendedGameRules: Boolean,
        val blockVillagerTrading: Boolean,
        val blockNetherDimension: Boolean,
        val blockEndDimension: Boolean
    ) {
        companion object {
            fun from(snapshot: SystemParameterSnapshot): PolicyConfig = PolicyConfig(
                applyRecommendedGameRules = snapshot.booleanOr(PARAM_APPLY_GAMERULES, true),
                blockVillagerTrading = snapshot.booleanOr(PARAM_BLOCK_VILLAGER_TRADING, true),
                blockNetherDimension = snapshot.booleanOr(PARAM_BLOCK_NETHER, true),
                blockEndDimension = snapshot.booleanOr(PARAM_BLOCK_END, true)
            )
        }
    }

    @Volatile
    private var cachedPolicy: Pair<SystemParameterSnapshot, PolicyConfig>? = null

    internal fun currentConfig(): PolicyConfig {
        val snap = DynamicParameterRegistry.snapshot()
        val prev = cachedPolicy
        if (prev != null && prev.first === snap) return prev.second
        val built = PolicyConfig.from(snap)
        cachedPolicy = snap to built
        return built
    }

    /**
     * Pure decision helper for Villager/WanderingTrader interaction guard (testable without MC server).
     */
    fun shouldBlockVillagerInteraction(
        blockEnabled: Boolean,
        isAdmin: Boolean,
        isNameTagOrSpawnEgg: Boolean
    ): Boolean = blockEnabled && !isAdmin && !isNameTagOrSpawnEgg

    /**
     * Pure decision helper for Nether/End portal activation guard (testable without MC server).
     * Returns the Korean denial message if blocked, or `null` if allowed.
     */
    fun portalBlockReason(
        blockNether: Boolean,
        blockEnd: Boolean,
        isAdmin: Boolean,
        isNetherIgnitionOnObsidian: Boolean,
        isEnderEyeOnPortalFrame: Boolean
    ): String? {
        if (isAdmin) return null
        if (blockNether && isNetherIgnitionOnObsidian) return MSG_NETHER_BLOCKED
        if (blockEnd && isEnderEyeOnPortalFrame) return MSG_END_BLOCKED
        return null
    }

    /**
     * Pure decision helper for dimension change bounce-back guard (testable without MC server).
     */
    fun blockedDimensionMessage(
        blockNether: Boolean,
        blockEnd: Boolean,
        isAdmin: Boolean,
        targetDimensionId: String
    ): String? {
        if (isAdmin) return null
        return when (targetDimensionId) {
            "minecraft:the_nether" -> if (blockNether) MSG_NETHER_BLOCKED else null
            "minecraft:the_end" -> if (blockEnd) MSG_END_BLOCKED else null
            else -> null
        }
    }

    fun register() {
        if (!registered.compareAndSet(false, true)) return

        UseEntityCallback.EVENT.addPhaseOrdering(Event.DEFAULT_PHASE, VANILLA_POLICY_PHASE)
        UseBlockCallback.EVENT.addPhaseOrdering(Event.DEFAULT_PHASE, VANILLA_POLICY_PHASE)

        ServerLifecycleEvents.SERVER_STARTED.register { server ->
            applySafeBootGameRules(server, currentConfig())
        }

        UseEntityCallback.EVENT.register(VANILLA_POLICY_PHASE) { player, world, hand, entity, _ ->
            if (world.isClientSide || player !is ServerPlayer || entity !is AbstractVillager) {
                return@register InteractionResult.PASS
            }
            val cfg = currentConfig()
            val held: Item = player.getItemInHand(hand).item
            val isExemptItem = held is NameTagItem || held is SpawnEggItem
            if (!shouldBlockVillagerInteraction(cfg.blockVillagerTrading, SuitCommandAuthz.isAdmin(player), isExemptItem)) {
                return@register InteractionResult.PASS
            }
            if (hand == InteractionHand.MAIN_HAND) {
                player.sendSystemMessage(Component.literal("[안내] $MSG_VILLAGER_BLOCKED").withStyle(ChatFormatting.YELLOW))
            }
            InteractionResult.CONSUME
        }

        UseBlockCallback.EVENT.register(VANILLA_POLICY_PHASE) { player, world, hand, hitResult ->
            if (world.isClientSide || player !is ServerPlayer) {
                return@register InteractionResult.PASS
            }
            val cfg = currentConfig()
            if (!cfg.blockNetherDimension && !cfg.blockEndDimension) {
                return@register InteractionResult.PASS
            }
            val held: Item = player.getItemInHand(hand).item
            val isFireStarter = held == Items.FLINT_AND_STEEL || held == Items.FIRE_CHARGE
            // Check PortalShape at the actual fire placement cell (covers clicking adjacent non-obsidian blocks too).
            val isNetherPortalIgnition = cfg.blockNetherDimension && isFireStarter && run {
                val placePos = hitResult.blockPos.relative(hitResult.direction)
                PortalShape.findEmptyPortalShape(world, placePos, Direction.Axis.X).isPresent
            }
            val targetBlock: Block = world.getBlockState(hitResult.blockPos).block
            val isEndActivation = cfg.blockEndDimension && targetBlock == Blocks.END_PORTAL_FRAME && held == Items.ENDER_EYE
            if (!isNetherPortalIgnition && !isEndActivation) {
                return@register InteractionResult.PASS
            }
            val reason = portalBlockReason(
                blockNether = cfg.blockNetherDimension,
                blockEnd = cfg.blockEndDimension,
                isAdmin = SuitCommandAuthz.isAdmin(player),
                isNetherIgnitionOnObsidian = isNetherPortalIgnition,
                isEnderEyeOnPortalFrame = isEndActivation
            ) ?: return@register InteractionResult.PASS
            player.sendSystemMessage(Component.literal("[안내] $reason").withStyle(ChatFormatting.YELLOW))
            InteractionResult.CONSUME
        }

        ServerEntityLevelChangeEvents.AFTER_PLAYER_CHANGE_LEVEL.register { player, _, destination ->
            if (SuitCoreRuntime.isShuttingDown) return@register
            val cfg = currentConfig()
            val targetDimId = destination.dimension().identifier().toString()
            val reason = blockedDimensionMessage(
                blockNether = cfg.blockNetherDimension,
                blockEnd = cfg.blockEndDimension,
                isAdmin = SuitCommandAuthz.isAdmin(player),
                targetDimensionId = targetDimId
            ) ?: return@register
            val overworld = destination.server.getLevel(Level.OVERWORLD) ?: return@register
            ServerSessionGuard.runOnValidatedPlayer(destination.server, player.uuid, player) { live ->
                if (SuitCoreRuntime.isShuttingDown || live.level().dimension() != destination.dimension()) {
                    return@runOnValidatedPlayer
                }
                val safePos = live.adjustSpawnLocation(overworld, overworld.respawnData.pos())
                live.teleportTo(
                    overworld,
                    safePos.x + 0.5,
                    safePos.y.toDouble(),
                    safePos.z + 0.5,
                    emptySet(),
                    live.yRot,
                    live.xRot,
                    false
                )
                live.resetFallDistance()
                live.sendSystemMessage(Component.literal("[안내] $reason").withStyle(ChatFormatting.YELLOW))
            }
        }
    }

    /**
     * Synchronizes `GameRules.ALLOW_ENTERING_NETHER_USING_PORTALS` bidirectionally (`!blockNetherDimension`)
     * so disabling `core.vanilla.block_nether_dimension` live or across reboot always re-enables portal travel.
     */
    fun syncNetherPortalGameRule(server: MinecraftServer, cfg: PolicyConfig = currentConfig()) {
        if (System.getProperty("fabric-api.gametest") != null) return
        server.gameRules.set(GameRules.ALLOW_ENTERING_NETHER_USING_PORTALS, !cfg.blockNetherDimension, server)
    }

    internal fun applySafeBootGameRules(server: MinecraftServer, cfg: PolicyConfig) {
        if (System.getProperty("fabric-api.gametest") != null) return
        if (!cfg.applyRecommendedGameRules) {
            SuitCoreRuntime.logger.info("VanillaRuntimePolicyGuard: skipping boot GameRules (core.vanilla.apply_recommended_gamerules=false)")
            syncNetherPortalGameRule(server, cfg)
            return
        }
        val rules = server.gameRules
        rules.set(GameRules.RAIDS, false, server)
        rules.set(GameRules.SPAWN_PATROLS, false, server)
        rules.set(GameRules.SPAWN_WANDERING_TRADERS, false, server)
        rules.set(GameRules.SPAWN_PHANTOMS, false, server)
        rules.set(GameRules.SHOW_ADVANCEMENT_MESSAGES, false, server)
        rules.set(GameRules.SPECTATORS_GENERATE_CHUNKS, false, server)
        rules.set(GameRules.GLOBAL_SOUND_EVENTS, false, server)
        rules.set(GameRules.MAX_ENTITY_CRAMMING, 8, server)
        syncNetherPortalGameRule(server, cfg)
        SuitCoreRuntime.logger.info(
            "VanillaRuntimePolicyGuard: applied 8 safe boot GameRules and ALLOW_ENTERING_NETHER_USING_PORTALS={} (disable via {}=false)",
            !cfg.blockNetherDimension,
            PARAM_APPLY_GAMERULES
        )
    }
}
