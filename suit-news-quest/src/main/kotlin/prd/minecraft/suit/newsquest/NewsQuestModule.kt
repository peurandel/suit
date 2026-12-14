package prd.minecraft.suit.newsquest

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents
import net.minecraft.ChatFormatting
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.network.chat.Component
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.core.CoreModuleBootstrap
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.event.PlayerDisconnectedEvent
import prd.minecraft.suit.core.event.PlayerJoinedEvent
import prd.minecraft.suit.core.gui.SuitTelemetryApi
import prd.minecraft.suit.core.gui.SuitUiSounds
import prd.minecraft.suit.core.module.ModuleMigrationSpec
import prd.minecraft.suit.core.module.ModuleTier
import prd.minecraft.suit.core.module.SuitModuleBootstrap
import prd.minecraft.suit.core.module.SuitModuleContext
import prd.minecraft.suit.core.module.registerCapability
import prd.minecraft.suit.core.persistence.EventQuestCampaignPort
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.thread.ServerSessionGuard
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Marker metadata for standalone Service JAR `:suit-news-quest` (`ADR-019`, `ADR-020`, `M4-3`, `INV-QST-001`).
 */
object NewsQuestModule {
    const val MODULE_ID: String = "suit-news-quest"

    val requiredModules: List<String> = listOf(CoreModuleBootstrap.MODULE_ID)

    val MIGRATION_SPEC = ModuleMigrationSpec(
        moduleId = MODULE_ID,
        historyTable = "flyway_history_news_quest",
        location = "classpath:db/migration/news_quest"
    )
}

/**
 * Lock-free server-thread active quest tracker driving live MINING and COORDINATE_REACH completion (`INV-THR-001 ~ 003`, `ADR-028`).
 */
internal object QuestLiveTracker {
    private val activeByPlayer = ConcurrentHashMap<UUID, List<ActivePlayerQuest>>()
    private val inFlightKeys = ConcurrentHashMap.newKeySet<Pair<UUID, UUID>>()
    private val pendingMiningDeltas = ConcurrentHashMap<Pair<UUID, UUID>, AtomicLong>()
    private val listenersRegistered = AtomicBoolean(false)
    private var tickCounter = 0

    fun registerListeners() {
        if (!listenersRegistered.compareAndSet(false, true)) return

        PlayerBlockBreakEvents.AFTER.register { _, player, _, state, _ ->
            if (player !is ServerPlayer || SuitCoreRuntime.isShuttingDown) return@register
            val list = activeByPlayer[player.uuid] ?: return@register
            if (list.isEmpty()) return@register
            val blockId = BuiltInRegistries.BLOCK.getKey(state.block).toString()
            for (entry in list) {
                val c = entry.contract
                if (c.objectiveType != QuestObjectiveType.MINING) continue
                if (QuestVerificationEngine.verifyMiningDelta(c.objectiveTarget, blockId, 1L) <= 0L) continue
                enqueueProgress(player, c, 1L, isExactTarget = false)
            }
        }

        ServerTickEvents.END_SERVER_TICK.register { server ->
            if (SuitCoreRuntime.isShuttingDown) return@register
            tickCounter = (tickCounter + 1) % 20
            if (tickCounter != 0) return@register
            val handle = DatabaseManager.handleOrNull() ?: return@register
            if (!handle.isOpen) return@register

            for (player in server.playerList.players) {
                if (!player.isAlive || player.isSpectator) continue
                val list = activeByPlayer[player.uuid] ?: continue
                if (list.isEmpty()) continue
                val dimId = player.level().dimension().identifier().toString()
                for (entry in list) {
                    val c = entry.contract
                    if (c.objectiveType != QuestObjectiveType.COORDINATE_REACH) continue
                    val reached = QuestVerificationEngine.isWithinCoordinateTarget(
                        c.objectiveTarget, dimId, player.x, player.y, player.z
                    ) || isMothershipHubOnboardingMatch(c, dimId, player.x, player.z)
                    if (reached) {
                        val needed = (c.targetAmount - entry.claim.progressAmount).coerceAtLeast(1L)
                        enqueueProgress(player, c, needed, isExactTarget = true, handleOverride = handle)
                    }
                }
            }
        }
    }

    internal fun isMothershipHubOnboardingMatch(
        contract: QuestContractRecord,
        dimId: String,
        playerX: Double,
        playerZ: Double
    ): Boolean {
        if (contract.contractKey != "onboarding_reach_mothership_hub") return false
        val snap = DynamicParameterRegistry.snapshot()
        if (!snap.booleanOr("mothership.safezone.enabled", true)) return false
        val safeDim = snap.stringOr("mothership.safezone.dimension_id", "minecraft:overworld")
        if (dimId != safeDim) return false
        val cx = snap.doubleOr("mothership.safezone.center_x", 0.0)
        val cz = snap.doubleOr("mothership.safezone.center_z", 0.0)
        val r = snap.doubleOr("mothership.safezone.radius", 64.0)
        val dx = playerX - cx
        val dz = playerZ - cz
        return (dx * dx + dz * dz) <= r * r
    }

    fun getCachedActive(playerUuid: UUID): List<ActivePlayerQuest> = activeByPlayer[playerUuid].orEmpty()

    fun refreshPlayerAsync(handle: DatabaseHandle, playerUuid: UUID) {
        if (SuitCoreRuntime.isShuttingDown) return
        SuitCoreRuntime.ioScope.launch {
            try {
                val active = QuestContractService(handle).listActiveClaimsForPlayer(playerUuid)
                activeByPlayer[playerUuid] = active
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.debug("Failed to refresh active quest cache for {}", playerUuid, ex)
            }
        }
    }

    fun clearPlayer(playerUuid: UUID) {
        activeByPlayer.remove(playerUuid)
        pendingMiningDeltas.keys.removeIf { it.first == playerUuid }
        inFlightKeys.removeIf { it.first == playerUuid }
    }

    fun clearAll() {
        activeByPlayer.clear()
        pendingMiningDeltas.clear()
        inFlightKeys.clear()
    }

    private fun enqueueProgress(
        player: ServerPlayer,
        contract: QuestContractRecord,
        delta: Long,
        isExactTarget: Boolean,
        handleOverride: DatabaseHandle? = null
    ) {
        val handle = handleOverride ?: DatabaseManager.handleOrNull() ?: return
        val server = player.level().server
        val key = player.uuid to contract.contractId
        if (!isExactTarget) {
            pendingMiningDeltas.computeIfAbsent(key) { AtomicLong(0L) }.addAndGet(delta)
        }
        if (!inFlightKeys.add(key)) return

        SuitCoreRuntime.ioScope.launch {
            try {
                val svc = QuestContractService(handle)
                while (true) {
                    val stepDelta = if (isExactTarget) {
                        delta
                    } else {
                        pendingMiningDeltas[key]?.getAndSet(0L) ?: 0L
                    }
                    if (stepDelta <= 0L) break

                    val outcomeRes = svc.recordProgressAndSettle(contract.contractId, player.uuid, stepDelta)
                    val refreshed = svc.listActiveClaimsForPlayer(player.uuid)
                    activeByPlayer[player.uuid] = refreshed

                    val outcome = outcomeRes.data
                    if (outcomeRes.success && outcome != null) {
                        ServerSessionGuard.runOnValidatedPlayer(server, player.uuid, player) { live ->
                            if (outcome.settledNow) {
                                SuitUiSounds.playSuccess(live)
                                live.sendSystemMessage(
                                    Component.literal("[퀘스트 완료] '${outcome.contract.title}' 달성! 보상 +${String.format("%,d", outcome.contract.rewardCoins)} 코인")
                                        .withStyle(ChatFormatting.GREEN, ChatFormatting.BOLD)
                                )
                                SuitTelemetryApi.publishActionBar(
                                    live,
                                    SuitTelemetryApi.HudChannelPriority.EXOSUIT_TELEMETRY,
                                    3_000L,
                                    SuitTelemetryApi.styled(
                                        "퀘스트 완료: ${outcome.contract.title} (+${String.format("%,d", outcome.contract.rewardCoins)} 코인)",
                                        SuitTelemetryApi.COLOR_SUCCESS
                                    )
                                )
                            } else {
                                SuitTelemetryApi.publishActionBar(
                                    live,
                                    SuitTelemetryApi.HudChannelPriority.EXOSUIT_TELEMETRY,
                                    2_000L,
                                    SuitTelemetryApi.styled(
                                        "${outcome.contract.title}: ${outcome.claim.progressAmount}/${outcome.contract.targetAmount}",
                                        SuitTelemetryApi.COLOR_PRIMARY
                                    )
                                )
                            }
                        }
                    }
                    if (isExactTarget || outcome?.settledNow == true) {
                        pendingMiningDeltas.remove(key)
                        break
                    }
                    if ((pendingMiningDeltas[key]?.get() ?: 0L) <= 0L) break
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.warn("Failed live quest progress update for {} / {}", player.uuid, contract.contractId, ex)
            } finally {
                inFlightKeys.remove(key)
            }
        }
    }
}

class NewsQuestModuleBootstrap : SuitModuleBootstrap {
    override val moduleId: String = NewsQuestModule.MODULE_ID
    override val tier: ModuleTier = ModuleTier.SERVICE
    override val requiredModules: List<String> = NewsQuestModule.requiredModules
    override val migrationSpec: ModuleMigrationSpec = NewsQuestModule.MIGRATION_SPEC

    override fun onInitialize(context: SuitModuleContext) {
        context.capabilities.registerCapability<EventQuestCampaignPort>(LazyEventQuestCampaignPort)
        QuestLiveTracker.registerListeners()
        context.events.subscribeSync<PlayerJoinedEvent> { ev ->
            val handle = DatabaseManager.handleOrNull() ?: return@subscribeSync
            QuestLiveTracker.refreshPlayerAsync(handle, ev.playerUuid)
        }
        context.events.subscribeSync<PlayerDisconnectedEvent> { ev ->
            QuestLiveTracker.clearPlayer(ev.playerUuid)
        }
    }

    override fun onRegisterCommands(
        dispatcher: com.mojang.brigadier.CommandDispatcher<net.minecraft.commands.CommandSourceStack>,
        context: SuitModuleContext
    ) {
        QuestCommand.register(dispatcher)
    }

    override fun onServerStoppingAfterDrain(server: MinecraftServer, context: SuitModuleContext) {
        QuestLiveTracker.clearAll()
    }
}
