package prd.minecraft.suit.bazaar

import kotlinx.coroutines.CancellationException
import net.minecraft.network.chat.Component
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.item.ItemStack
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.core.inventory.InventoryDelivery
import prd.minecraft.suit.thread.ServerSessionGuard
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Coordinates Bazaar operations across Minecraft's server thread and SuitCoreRuntime.ioScope (PostgreSQL).
 *
 * Threading & Safety Contract:
 * - INV-IDN-001: Actor UUID is always taken from the authenticated [ServerPlayer.uuid].
 * - INV-THR-001: All PostgreSQL calls run on [SuitCoreRuntime.ioScope].
 * - INV-THR-002: All inventory/chat/GUI operations run on [MinecraftServer.execute].
 * - INV-THR-003: Every async return to the server thread revalidates `server.playerList.getPlayer(uuid) === player`.
 * - INV-INST-001 ~ 005: Enforces full-capacity precheck for instant buy, fallback settlement on race,
 *   and exact removal + unfilled return for instant sell.
 * - M-1 / M-3 / M-6 / M-8: Enforces per-player single-flight guard, `CancellationException` propagation,
 *   shutdown delivery freeze, sanitized player errors, and early stop on disconnect/full inventory.
 */
object BazaarCoordinator {
    private val inFlightPlayers = ConcurrentHashMap.newKeySet<UUID>()

    fun isPlayerInFlight(playerUuid: UUID): Boolean = inFlightPlayers.contains(playerUuid)

    fun tryAcquireInFlight(playerUuid: UUID): Boolean = inFlightPlayers.add(playerUuid)

    fun releaseInFlight(playerUuid: UUID) {
        inFlightPlayers.remove(playerUuid)
    }

    fun clearInFlightForTest() {
        inFlightPlayers.clear()
    }

    fun clearInFlightForShutdown() {
        inFlightPlayers.clear()
        BazaarReadGuard.clearAll()
    }

    internal sealed interface SellErrorProbeOutcome {
        data class AlreadyCommitted(val committed: CommittedSellOperation) : SellErrorProbeOutcome
        data object ConfirmedRolledBack : SellErrorProbeOutcome
        data class IndeterminateDbUnreachable(val probeError: Exception) : SellErrorProbeOutcome
    }

    /**
     * Probes PostgreSQL after an ambiguous sell exception using its client-generated [idempotencyKey] (`C-04`).
     * Prevents 100% item duplication when PostgreSQL committed before a post-commit JDBC/socket failure.
     */
    internal suspend fun probeSellErrorOutcome(
        service: BazaarService,
        ownerUuid: UUID,
        idempotencyKey: UUID
    ): SellErrorProbeOutcome = try {
        val committed = service.findCommittedSellOperation(ownerUuid, idempotencyKey)
        if (committed != null) {
            SellErrorProbeOutcome.AlreadyCommitted(committed)
        } else {
            SellErrorProbeOutcome.ConfirmedRolledBack
        }
    } catch (ex: CancellationException) {
        throw ex
    } catch (ex: Exception) {
        SellErrorProbeOutcome.IndeterminateDbUnreachable(ex)
    }

    internal suspend fun prepareSellInventoryRemoval(
        server: MinecraftServer,
        service: BazaarService,
        player: ServerPlayer,
        playerUuid: UUID,
        itemId: String,
        template: ItemStack,
        quantity: Int,
        actionLabel: String,
        onComplete: () -> Unit
    ): Boolean {
        try {
            enforceTradingAllowed(playerUuid)
        } catch (ex: IllegalStateException) {
            runOnValidatedPlayer(server, playerUuid, player) {
                player.sendSystemMessage(Component.literal("[Bazaar] ${ex.message ?: "거래가 일시적으로 제한되었습니다."}"))
                onComplete()
            }
            return false
        }
        val activeItem = try {
            BazaarReadGuard.isActiveItemCached(service, itemId)
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            SuitCoreRuntime.logger.error("Failed active-item precheck for {} {} ({})", actionLabel, playerUuid, itemId, ex)
            runOnValidatedPlayer(server, playerUuid, player) {
                player.sendSystemMessage(Component.literal("[Bazaar] 품목 검증 중 오류가 발생했습니다. 잠시 후 다시 시도하세요."))
                onComplete()
            }
            return false
        }
        if (!activeItem) {
            runOnValidatedPlayer(server, playerUuid, player) {
                player.sendSystemMessage(Component.literal("[Bazaar] 바자에 등록되지 않았거나 비활성화된 품목입니다: $itemId"))
                onComplete()
            }
            return false
        }

        val (validSession, removed) = awaitOnValidatedSession(
            server = server,
            playerUuid = playerUuid,
            expectedPlayer = player,
            onValidSession = { activePlayer ->
                if (SuitCoreRuntime.isShuttingDown) {
                    activePlayer.sendSystemMessage(Component.literal("[Bazaar] 서버 종료 중이므로 ${actionLabel}할 수 없습니다."))
                    false
                } else if (!InventoryDelivery.removeExact(activePlayer.inventory, template, quantity)) {
                    val owned = InventoryDelivery.countMatching(activePlayer.inventory, template)
                    activePlayer.sendSystemMessage(
                        Component.literal("[Bazaar] 인벤토리에 아이템이 부족합니다. (요청: ${quantity}개, 보유: ${owned}개)")
                    )
                    onComplete()
                    false
                } else {
                    true
                }
            },
            onInvalidSession = { false }
        )
        return validSession && removed
    }

    fun serviceOrNull(): BazaarService? {
        val handle = DatabaseManager.handleOrNull() ?: return null
        return BazaarService(handle, pricingProvider = { DynamicParameterRegistry.snapshot().bazaarPricing })
    }

    internal fun requireLivePlayer(player: ServerPlayer, actionLabel: String): Boolean {
        if (SuitCoreRuntime.isShuttingDown) {
            player.sendSystemMessage(Component.literal("[Bazaar] 서버 종료 중이므로 ${actionLabel}할 수 없습니다."))
            return false
        }
        if (ServerSessionGuard.isLivePlayer(player)) return true
        player.sendSystemMessage(Component.literal("[Bazaar] 사망 상태에서는 ${actionLabel}할 수 없습니다. 리스폰 후 다시 시도하세요."))
        return false
    }

    internal fun acquireInFlightOrNotify(player: ServerPlayer, actionLabel: String): Boolean {
        if (tryAcquireInFlight(player.uuid)) return true
        player.sendSystemMessage(Component.literal("[Bazaar] 이전 거래 요청을 처리 중입니다. 잠시 후 ${actionLabel}을(를) 다시 시도하세요."))
        return false
    }

    internal fun formatSafeOrderError(ex: Exception): String = when (ex) {
        is IllegalStateException -> ex.message ?: "거래가 일시적으로 제한되었습니다."
        is ArithmeticException -> "총 금액이 허용 범위를 초과했습니다."
        is IllegalArgumentException -> when {
            ex.message?.contains("Active order limit") == true ->
                "활성 주문 한도(${BazaarService.MAX_ACTIVE_ORDERS_PER_PLAYER}건)에 도달했습니다."
            ex.message?.contains("Unknown or inactive") == true ->
                "바자에 등록되지 않았거나 비활성화된 품목입니다."
            else -> "입력 값이 올바르지 않습니다."
        }
        else -> "일시적인 오류가 발생했습니다."
    }

    fun runOnValidatedPlayer(
        server: MinecraftServer,
        playerUuid: UUID,
        expectedPlayer: ServerPlayer,
        block: () -> Unit
    ) {
        // INV-THR-002 & INV-THR-003: verify exact active player session on server thread.
        ServerSessionGuard.runOnValidatedSession(
            runtime = ServerSessionGuard.minecraftRuntime(server),
            playerUuid = playerUuid,
            expectedSession = expectedPlayer
        ) {
            block()
        }
    }

    /**
     * Structured suspend bridge to the Minecraft server thread (`BUG-05`, `INV-THR-002 ~ 003`).
     * Propagates exceptions from [onValidSession]/[onInvalidSession] into the caller's coroutine so
     * a single top-level `try { ... } finally { releaseInFlight(playerUuid) }` never leaks player locks.
     */
    internal suspend fun <R> awaitOnValidatedSession(
        server: MinecraftServer,
        playerUuid: UUID,
        expectedPlayer: ServerPlayer,
        onValidSession: (ServerPlayer) -> R,
        onInvalidSession: () -> R
    ): Pair<Boolean, R> {
        val deferred = kotlinx.coroutines.CompletableDeferred<Pair<Boolean, R>>()
        ServerSessionGuard.runWithSessionCheck(
            runtime = ServerSessionGuard.minecraftRuntime(server),
            playerUuid = playerUuid,
            expectedSession = expectedPlayer,
            onValidSession = { activePlayer ->
                try {
                    onValidSession(activePlayer)
                } catch (ex: Throwable) {
                    deferred.completeExceptionally(ex)
                    throw ex
                }
            },
            onInvalidSession = {
                try {
                    onInvalidSession()
                } catch (ex: Throwable) {
                    deferred.completeExceptionally(ex)
                    throw ex
                }
            }
        ) { valid, result ->
            deferred.complete(valid to result)
        }
        return deferred.await()
    }
}
