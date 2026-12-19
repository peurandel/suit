package prd.minecraft.suit.newsquest

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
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
    private val onlinePlayers = ConcurrentHashMap.newKeySet<UUID>()
    private val inFlightKeys = ConcurrentHashMap.newKeySet<Pair<UUID, UUID>>()
    private val pendingMiningDeltas = ConcurrentHashMap<Pair<UUID, UUID>, AtomicLong>()
    private val debounceSignals = ConcurrentHashMap<Pair<UUID, UUID>, CompletableDeferred<Unit>>()
    private val listenersRegistered = AtomicBoolean(false)
    private var tickCounter = 0
    internal var miningDebounceMs: Long = 2_000L

    fun markPlayerOnline(playerUuid: UUID) {
        onlinePlayers.add(playerUuid)
    }

    internal fun isPlayerOnlineForTest(playerUuid: UUID): Boolean = onlinePlayers.contains(playerUuid)

    /**
     * Thread-safe race-free producer/consumer drain primitive shared by production mining progress updates and unit tests (`H-11`).
     */
    internal fun enqueuePendingDeltaAndDrain(
        key: Pair<UUID, UUID>,
        delta: Long,
        pendingMap: ConcurrentHashMap<Pair<UUID, UUID>, AtomicLong> = pendingMiningDeltas,
        inFlightSet: MutableSet<Pair<UUID, UUID>> = inFlightKeys,
        shouldContinue: () -> Boolean,
        launchDrain: (onFinally: () -> Unit) -> Unit
    ) {
        if (delta > 0L) {
            pendingMap.computeIfAbsent(key) { AtomicLong(0L) }.addAndGet(delta)
        }
        if (!shouldContinue()) return
        if (!inFlightSet.add(key)) return
        launchDrain {
            inFlightSet.remove(key)
            if (shouldContinue() && (pendingMap[key]?.get() ?: 0L) > 0L) {
                enqueuePendingDeltaAndDrain(
                    key = key,
                    delta = 0L,
                    pendingMap = pendingMap,
                    inFlightSet = inFlightSet,
                    shouldContinue = shouldContinue,
                    launchDrain = launchDrain
                )
            }
        }
    }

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
        if (SuitCoreRuntime.isShuttingDown || !onlinePlayers.contains(playerUuid)) return
        SuitCoreRuntime.ioScope.launch {
            try {
                val active = QuestContractService(handle).listActiveClaimsForPlayer(playerUuid)
                if (onlinePlayers.contains(playerUuid)) {
                    activeByPlayer[playerUuid] = active
                    if (!onlinePlayers.contains(playerUuid)) {
                        activeByPlayer.remove(playerUuid)
                    }
                } else {
                    activeByPlayer.remove(playerUuid)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.debug("Failed to refresh active quest cache for {}", playerUuid, ex)
            }
        }
    }

    fun clearPlayer(playerUuid: UUID) {
        onlinePlayers.remove(playerUuid)
        activeByPlayer.remove(playerUuid)
        debounceSignals.entries.forEach { (k, deferred) ->
            if (k.first == playerUuid) deferred.complete(Unit)
        }
    }

    fun wakeAllForShutdown() {
        debounceSignals.values.forEach { it.complete(Unit) }
    }

    fun clearAll() {
        onlinePlayers.clear()
        activeByPlayer.clear()
        debounceSignals.values.forEach { it.complete(Unit) }
        debounceSignals.clear()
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
        val playerUuid = player.uuid
        val key = playerUuid to contract.contractId
        if (isExactTarget) {
            if (!onlinePlayers.contains(playerUuid) || !inFlightKeys.add(key)) return
            SuitCoreRuntime.ioScope.launch {
                try {
                    val svc = QuestContractService(handle)
                    val outcomeRes = svc.recordProgressAndSettle(contract.contractId, playerUuid, delta)
                    val refreshed = svc.listActiveClaimsForPlayer(playerUuid)
                    if (onlinePlayers.contains(playerUuid)) {
                        activeByPlayer[playerUuid] = refreshed
                        if (!onlinePlayers.contains(playerUuid)) activeByPlayer.remove(playerUuid)
                    } else {
                        activeByPlayer.remove(playerUuid)
                    }
                    val outcome = outcomeRes.data
                    if (outcomeRes.success && outcome != null) {
                        notifyQuestProgress(server, playerUuid, player, outcome)
                    }
                    pendingMiningDeltas.remove(key)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (ex: Exception) {
                    SuitCoreRuntime.logger.warn("Failed live quest progress update for {} / {}", playerUuid, contract.contractId, ex)
                } finally {
                    inFlightKeys.remove(key)
                }
            }
            return
        }

        enqueuePendingDeltaAndDrain(
            key = key,
            delta = delta,
            shouldContinue = { !SuitCoreRuntime.isShuttingDown && onlinePlayers.contains(playerUuid) }
        ) { onFinally ->
            SuitCoreRuntime.ioScope.launch {
                try {
                    val svc = QuestContractService(handle)
                    while (true) {
                        val debounce = miningDebounceMs
                        if (debounce > 0L && onlinePlayers.contains(playerUuid) && !SuitCoreRuntime.isShuttingDown) {
                            val cachedEntry = activeByPlayer[playerUuid]?.firstOrNull { it.contract.contractId == contract.contractId }
                            val currentProg = cachedEntry?.claim?.progressAmount ?: 0L
                            val pending = pendingMiningDeltas[key]?.get() ?: 0L
                            if (currentProg + pending < contract.targetAmount) {
                                val signal = CompletableDeferred<Unit>()
                                debounceSignals[key] = signal
                                try {
                                    if (onlinePlayers.contains(playerUuid) && !SuitCoreRuntime.isShuttingDown) {
                                        withTimeoutOrNull(debounce) { signal.await() }
                                    }
                                } finally {
                                    debounceSignals.remove(key, signal)
                                }
                            }
                        }
                        val stepDelta = pendingMiningDeltas[key]?.getAndSet(0L) ?: 0L
                        if (stepDelta <= 0L) break

                        val outcomeRes = svc.recordProgressAndSettle(contract.contractId, playerUuid, stepDelta)
                        val stillActive = onlinePlayers.contains(playerUuid) && !SuitCoreRuntime.isShuttingDown
                        if (stillActive) {
                            val refreshed = svc.listActiveClaimsForPlayer(playerUuid)
                            if (onlinePlayers.contains(playerUuid)) {
                                activeByPlayer[playerUuid] = refreshed
                                if (!onlinePlayers.contains(playerUuid)) activeByPlayer.remove(playerUuid)
                            } else {
                                activeByPlayer.remove(playerUuid)
                            }
                            val outcome = outcomeRes.data
                            if (outcomeRes.success && outcome != null) {
                                notifyQuestProgress(server, playerUuid, player, outcome)
                            }
                            if (outcome?.settledNow == true) {
                                pendingMiningDeltas.remove(key)
                                break
                            }
                        } else {
                            if (outcomeRes.data?.settledNow == true) {
                                pendingMiningDeltas.remove(key)
                            }
                            break
                        }
                        if ((pendingMiningDeltas[key]?.get() ?: 0L) <= 0L) break
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (ex: Exception) {
                    SuitCoreRuntime.logger.warn("Failed live quest progress update for {} / {}", playerUuid, contract.contractId, ex)
                } finally {
                    onFinally()
                }
            }
        }
    }

    private fun notifyQuestProgress(
        server: MinecraftServer,
        playerUuid: UUID,
        expectedPlayer: ServerPlayer,
        outcome: QuestProgressOutcome
    ) {
        ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, expectedPlayer) { live ->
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
}

class NewsQuestModuleBootstrap : SuitModuleBootstrap {
    override val moduleId: String = NewsQuestModule.MODULE_ID
    override val tier: ModuleTier = ModuleTier.SERVICE
    override val requiredModules: List<String> = NewsQuestModule.requiredModules
    override val migrationSpec: ModuleMigrationSpec = NewsQuestModule.MIGRATION_SPEC

    override fun onInitialize(context: SuitModuleContext) {
        context.capabilities.registerCapability<EventQuestCampaignPort>(LazyEventQuestCampaignPort)
        context.capabilities.registerCapability<prd.minecraft.suit.core.persistence.UnifiedClaimPort>(
            object : prd.minecraft.suit.core.persistence.UnifiedClaimPort {
                override val domainId: String = "quest-refund"
                override val displayName: String = "퀘스트 납품 반환함"
                override val order: Int = 50

                override suspend fun summarize(
                    handle: DatabaseHandle,
                    playerUuid: UUID
                ): prd.minecraft.suit.core.persistence.UnifiedClaimSummary {
                    val (rows, qty, staleCnt) = QuestDeliveryRefundService(handle).summarizeForOwner(playerUuid)
                    val detail = if (rows > 0) {
                        listOf("미반환 납품 물품 ${rows}건 (총 ${qty}개)")
                    } else {
                        emptyList()
                    }
                    return prd.minecraft.suit.core.persistence.UnifiedClaimSummary(
                        domainId = domainId,
                        displayName = displayName,
                        availableItemCount = rows,
                        availableCoinAmount = 0L,
                        staleDeliveringCount = staleCnt,
                        detailLines = detail
                    )
                }

                override fun triggerClaim(player: ServerPlayer, onComplete: () -> Unit) {
                    QuestDeliveryRefundService.claimAllRefundsForPlayer(player, onComplete)
                }
            }
        )
        context.capabilities.registerCapability<prd.minecraft.suit.core.persistence.StaleDeliveryAuditor>(
            object : prd.minecraft.suit.core.persistence.StaleDeliveryAuditor {
                override val domainName: String = "quest-delivery-refund"

                override suspend fun findStaleDeliveries(
                    handle: DatabaseHandle,
                    staleThresholdMinutes: Long
                ): List<prd.minecraft.suit.core.persistence.StaleDeliveryEntry> =
                    QuestDeliveryRefundService(handle).findStaleDeliveries(staleThresholdMinutes)

                override suspend fun resolveStale(
                    handle: DatabaseHandle,
                    recordId: String,
                    action: prd.minecraft.suit.core.persistence.StaleResolutionAction,
                    actorUuid: UUID?,
                    reason: String,
                    minAgeMinutes: Long
                ): prd.minecraft.suit.core.persistence.StaleResolutionOutcome {
                    val id = runCatching { UUID.fromString(recordId.trim()) }.getOrNull()
                        ?: return prd.minecraft.suit.core.persistence.StaleResolutionOutcome(false, "잘못된 퀘스트 반환 UUID입니다: $recordId")
                    val ok = QuestDeliveryRefundService(handle).resolveStaleDelivery(id, action, minAgeMinutes)
                    return if (ok) {
                        prd.minecraft.suit.core.persistence.StaleResolutionOutcome(true, "퀘스트 반환 $id -> ${action.name} 처리 완료")
                    } else {
                        prd.minecraft.suit.core.persistence.StaleResolutionOutcome(
                            false,
                            "조건(DELIVERING + 최소 경과 ${minAgeMinutes}분)을 만족하는 퀘스트 반환 $id 가 없습니다."
                        )
                    }
                }
            }
        )
        QuestLiveTracker.registerListeners()
        context.events.subscribeSync<PlayerJoinedEvent> { ev ->
            QuestLiveTracker.markPlayerOnline(ev.playerUuid)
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

    override fun onServerStoppingBeforeDrain(server: MinecraftServer, context: SuitModuleContext) {
        QuestLiveTracker.wakeAllForShutdown()
    }

    override fun onServerStoppingAfterDrain(server: MinecraftServer, context: SuitModuleContext) {
        QuestLiveTracker.clearAll()
        QuestDeliveryRefundService.clearInFlightForShutdown()
        QuestCommand.clearInFlightForShutdown()
    }
}
