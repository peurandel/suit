package prd.minecraft.suit.bazaar

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.minecraft.network.chat.Component
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.item.ItemStack
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.inventory.DeliveryInsertResult
import prd.minecraft.suit.core.inventory.InventoryDelivery
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.database.DatabaseManager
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
        data class IndeterminateDbUnreachable(val probeError: Throwable) : SellErrorProbeOutcome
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
    } catch (ex: Throwable) {
        SellErrorProbeOutcome.IndeterminateDbUnreachable(ex)
    }

    fun serviceOrNull(): BazaarService? {
        val handle = DatabaseManager.handleOrNull() ?: return null
        return BazaarService(handle, pricingProvider = { DynamicParameterRegistry.snapshot().bazaarPricing })
    }

    private fun requireLivePlayer(player: ServerPlayer, actionLabel: String): Boolean {
        if (SuitCoreRuntime.isShuttingDown) {
            player.sendSystemMessage(Component.literal("[Bazaar] 서버 종료 중이므로 ${actionLabel}할 수 없습니다."))
            return false
        }
        if (ServerSessionGuard.isLivePlayer(player)) return true
        player.sendSystemMessage(Component.literal("[Bazaar] 사망 상태에서는 ${actionLabel}할 수 없습니다. 리스폰 후 다시 시도하세요."))
        return false
    }

    private fun acquireInFlightOrNotify(player: ServerPlayer, actionLabel: String): Boolean {
        if (tryAcquireInFlight(player.uuid)) return true
        player.sendSystemMessage(Component.literal("[Bazaar] 이전 거래 요청을 처리 중입니다. 잠시 후 ${actionLabel}을(를) 다시 시도하세요."))
        return false
    }

    private fun formatSafeOrderError(ex: Exception): String = when (ex) {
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

    fun instantBuy(
        player: ServerPlayer,
        rawItemId: String,
        requestedQuantity: Int,
        maxUnitPrice: Long? = null,
        onComplete: () -> Unit = {}
    ) {
        if (!requireLivePlayer(player, "즉시 구매")) return
        if (requestedQuantity <= 0) {
            player.sendSystemMessage(Component.literal("[Bazaar] 수량은 1 이상이어야 합니다."))
            return
        }
        val itemId = BazaarItemResolver.normalizeItemId(rawItemId)
        val template = BazaarItemResolver.createTemplateStack(itemId)
        if (template == null) {
            player.sendSystemMessage(Component.literal("[Bazaar] 알 수 없는 아이템입니다: $itemId"))
            return
        }

        // INV-INST-001 & INV-INST-002: reject before ANY DB mutation if full request cannot fit.
        if (!InventoryDelivery.canFitAll(player.inventory, template, requestedQuantity)) {
            val capacity = InventoryDelivery.calculateCapacity(player.inventory, template)
            player.sendSystemMessage(
                Component.literal("[Bazaar] 인벤토리 공간이 부족합니다. (요청: ${requestedQuantity}개, 수용 가능: ${capacity}개)")
            )
            return
        }

        val service = serviceOrNull()
        if (service == null) {
            player.sendSystemMessage(Component.literal("[Bazaar] 데이터베이스가 아직 준비되지 않았습니다."))
            return
        }
        if (!acquireInFlightOrNotify(player, "즉시 구매")) return

        val server = player.level().server
        val playerUuid = player.uuid

        SuitCoreRuntime.ioScope.launch {
            var handoffToDelivery = false
            try {
                val result = service.instantBuy(playerUuid, itemId, requestedQuantity, maxUnitPrice)
                if (result.filledQuantity <= 0) {
                    runOnValidatedPlayer(server, playerUuid, player) {
                        val priceHint = maxUnitPrice?.let { " (최대 허용 단가: $it 코인)" } ?: ""
                        player.sendSystemMessage(
                            Component.literal("[Bazaar] 즉시 구매 가능한 매물이 없거나 잔고가 부족합니다. ($itemId$priceHint)")
                        )
                        onComplete()
                    }
                    return@launch
                }

                val reservation = result.deliveryReservation
                if (reservation == null) {
                    SuitCoreRuntime.logger.error(
                        "CRITICAL: instantBuy returned filledQuantity={} without deliveryReservation for {} ({})",
                        result.filledQuantity, playerUuid, itemId
                    )
                    runOnValidatedPlayer(server, playerUuid, player) {
                        player.sendSystemMessage(Component.literal("[Bazaar] 즉시 구매 정산 예약 오류가 발생했습니다. 관리자에게 문의하세요."))
                        onComplete()
                    }
                    return@launch
                }

                // C-01 defense-in-depth: during shutdown, release DELIVERING -> AVAILABLE directly on ioScope.
                if (SuitCoreRuntime.isShuttingDown) {
                    try {
                        service.finishItemDelivery(
                            settlementId = reservation.settlementId,
                            deliveryToken = reservation.deliveryToken,
                            deliveredQuantity = 0
                        )
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (ex: Exception) {
                        SuitCoreRuntime.logger.error(
                            "CRITICAL: instantBuy shutdown release failed (settlementId={}, token={}) for {}",
                            reservation.settlementId, reservation.deliveryToken, playerUuid, ex
                        )
                    }
                    return@launch
                }

                handoffToDelivery = true
                // H-9 / M-1: Deliver via crash-safe 3-step DELIVERING reservation created atomically inside instantBuy.
                ServerSessionGuard.runWithSessionCheck(
                    runtime = ServerSessionGuard.minecraftRuntime(server),
                    playerUuid = playerUuid,
                    expectedSession = player,
                    onValidSession = { activePlayer ->
                        if (SuitCoreRuntime.isShuttingDown) {
                            DeliveryInsertResult(requested = reservation.itemAmount, inserted = 0, remainder = reservation.itemAmount)
                        } else {
                            InventoryDelivery.insertUpTo(activePlayer.inventory, template, reservation.itemAmount)
                        }
                    },
                    onInvalidSession = {
                        DeliveryInsertResult(requested = reservation.itemAmount, inserted = 0, remainder = reservation.itemAmount)
                    }
                ) { stillSameSession, insertResult ->
                    SuitCoreRuntime.ioScope.launch {
                        try {
                            val completion = service.finishItemDelivery(
                                settlementId = reservation.settlementId,
                                deliveryToken = reservation.deliveryToken,
                                deliveredQuantity = insertResult.inserted
                            )
                            if (stillSameSession) {
                                runOnValidatedPlayer(server, playerUuid, player) {
                                    val suffix = when {
                                        insertResult.remainder <= 0 -> ""
                                        completion != null -> " (인벤토리 부족분 ${insertResult.remainder}개는 정산함으로 안전 보관됨)"
                                        else -> " (경고: 정산 확정 기록 확인 필요 #${reservation.settlementId})"
                                    }
                                    player.sendSystemMessage(
                                        Component.literal(
                                            "[Bazaar] 즉시 구매 완료: $itemId ${result.filledQuantity}개 (지출: ${result.totalSpent} 코인, 즉시 수령: ${insertResult.inserted}개)$suffix"
                                        )
                                    )
                                    onComplete()
                                }
                            }
                        } catch (ex: CancellationException) {
                            throw ex
                        } catch (ex: Exception) {
                            SuitCoreRuntime.logger.error(
                                "CRITICAL: finishItemDelivery failed after instantBuy insert ({} of {}, settlementId={}, token={}) for {}",
                                insertResult.inserted, reservation.itemAmount, reservation.settlementId, reservation.deliveryToken, playerUuid, ex
                            )
                            if (stillSameSession) {
                                runOnValidatedPlayer(server, playerUuid, player) {
                                    player.sendSystemMessage(
                                        Component.literal(
                                            "[Bazaar] 즉시 구매 수령 기록 확정 중 오류가 발생했습니다. 관리자에게 문의하세요. (#${reservation.settlementId})"
                                        )
                                    )
                                    onComplete()
                                }
                            }
                        } finally {
                            releaseInFlight(playerUuid)
                        }
                    }
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: IllegalArgumentException) {
                runOnValidatedPlayer(server, playerUuid, player) {
                    player.sendSystemMessage(Component.literal("[Bazaar] 구매 실패: ${formatSafeOrderError(ex)}"))
                    onComplete()
                }
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Instant buy failed for {} ({})", playerUuid, itemId, ex)
                runOnValidatedPlayer(server, playerUuid, player) {
                    player.sendSystemMessage(Component.literal("[Bazaar] 즉시 구매 처리 중 오류가 발생했습니다."))
                    onComplete()
                }
            } finally {
                if (!handoffToDelivery) {
                    releaseInFlight(playerUuid)
                }
            }
        }
    }

    /**
     * Executes instant sell:
     * 1) Server thread: verify and remove requested quantity from main inventory before DB call (INV-INST-005).
     * 2) IO thread: execute PostgreSQL matching via [BazaarService.instantSell].
     * 3) Server thread: return unfilled items to inventory (or AVAILABLE fallback settlement if full/offline).
     */
    fun instantSell(
        player: ServerPlayer,
        rawItemId: String,
        requestedQuantity: Int,
        minUnitPrice: Long? = null,
        onComplete: () -> Unit = {}
    ) {
        if (!requireLivePlayer(player, "즉시 판매")) return
        if (requestedQuantity <= 0) {
            player.sendSystemMessage(Component.literal("[Bazaar] 수량은 1 이상이어야 합니다."))
            return
        }
        val itemId = BazaarItemResolver.normalizeItemId(rawItemId)
        val template = BazaarItemResolver.createTemplateStack(itemId)
        if (template == null) {
            player.sendSystemMessage(Component.literal("[Bazaar] 알 수 없는 아이템입니다: $itemId"))
            return
        }

        val service = serviceOrNull()
        if (service == null) {
            player.sendSystemMessage(Component.literal("[Bazaar] 데이터베이스가 아직 준비되지 않았습니다."))
            return
        }

        // Non-mutating pre-check on server thread before async item registration check (H-8).
        val initialOwned = InventoryDelivery.countMatching(player.inventory, template)
        if (initialOwned < requestedQuantity) {
            player.sendSystemMessage(
                Component.literal("[Bazaar] 인벤토리에 아이템이 부족합니다. (요청: ${requestedQuantity}개, 보유: ${initialOwned}개)")
            )
            return
        }
        if (!acquireInFlightOrNotify(player, "즉시 판매")) return

        val server = player.level().server
        val playerUuid = player.uuid

        SuitCoreRuntime.ioScope.launch {
            var handoffToServer = false
            try {
                val activeItem = try {
                    service.isActiveItem(itemId)
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    SuitCoreRuntime.logger.error("Failed active-item precheck for instantSell {} ({})", playerUuid, itemId, ex)
                    runOnValidatedPlayer(server, playerUuid, player) {
                        player.sendSystemMessage(Component.literal("[Bazaar] 품목 검증 중 오류가 발생했습니다. 잠시 후 다시 시도하세요."))
                        onComplete()
                    }
                    return@launch
                }
                if (!activeItem) {
                    runOnValidatedPlayer(server, playerUuid, player) {
                        player.sendSystemMessage(Component.literal("[Bazaar] 바자에 등록되지 않았거나 비활성화된 품목입니다: $itemId"))
                        onComplete()
                    }
                    return@launch
                }

                handoffToServer = true
                // Withdraw items atomically on server thread ONLY AFTER DB verified active bazaar item (H-8, INV-INST-005).
                ServerSessionGuard.runWithSessionCheck(
                    runtime = ServerSessionGuard.minecraftRuntime(server),
                    playerUuid = playerUuid,
                    expectedSession = player,
                    onValidSession = { activePlayer ->
                        if (SuitCoreRuntime.isShuttingDown) {
                            activePlayer.sendSystemMessage(Component.literal("[Bazaar] 서버 종료 중이므로 즉시 판매할 수 없습니다."))
                            false
                        } else if (!InventoryDelivery.removeExact(activePlayer.inventory, template, requestedQuantity)) {
                            val owned = InventoryDelivery.countMatching(activePlayer.inventory, template)
                            activePlayer.sendSystemMessage(
                                Component.literal("[Bazaar] 인벤토리에 아이템이 부족합니다. (요청: ${requestedQuantity}개, 보유: ${owned}개)")
                            )
                            onComplete()
                            false
                        } else {
                            true
                        }
                    },
                    onInvalidSession = { false }
                ) { validSession, removed ->
                    if (!validSession || !removed) {
                        releaseInFlight(playerUuid)
                        return@runWithSessionCheck
                    }
                    SuitCoreRuntime.ioScope.launch {
                        val idempotencyKey = UUID.randomUUID()
                        var handoffToFallback = false
                        try {
                            val result = service.instantSell(
                                takerUuid = playerUuid,
                                itemId = itemId,
                                requestedQuantity = requestedQuantity,
                                minUnitPrice = minUnitPrice,
                                idempotencyKey = idempotencyKey
                            )
                            val returnReservation = result.returnReservation
                            if (result.unfilledQuantity > 0 && returnReservation != null) {
                                handoffToFallback = true
                                deliverReservedInstantSellReturn(
                                    server = server,
                                    service = service,
                                    player = player,
                                    playerUuid = playerUuid,
                                    itemId = itemId,
                                    template = template,
                                    reservation = returnReservation,
                                    filledQuantity = result.filledQuantity,
                                    totalEarned = result.totalEarned,
                                    minUnitPrice = minUnitPrice,
                                    onDone = { releaseInFlight(playerUuid) },
                                    onComplete = onComplete
                                )
                            } else if (result.unfilledQuantity > 0) {
                                SuitCoreRuntime.logger.error(
                                    "CRITICAL: instantSell returned unfilledQuantity={} without returnReservation for {} ({})",
                                    result.unfilledQuantity, playerUuid, itemId
                                )
                                runOnValidatedPlayer(server, playerUuid, player) {
                                    player.sendSystemMessage(
                                        Component.literal("[Bazaar] 미체결 아이템 반환 예약 오류가 발생했습니다. 관리자에게 문의하세요.")
                                    )
                                    onComplete()
                                }
                            } else {
                                runOnValidatedPlayer(server, playerUuid, player) {
                                    player.sendSystemMessage(
                                        Component.literal(
                                            "[Bazaar] 즉시 판매 완료: $itemId ${result.filledQuantity}개 (+${result.totalEarned} 코인)"
                                        )
                                    )
                                    onComplete()
                                }
                            }
                        } catch (ex: CancellationException) {
                            // M-1: Never treat coroutine shutdown cancellation as a DB failure; DB transaction may have committed!
                            SuitCoreRuntime.logger.warn("instantSell coroutine cancelled during shutdown for {} ({}); skipping automatic return to prevent duplication", playerUuid, itemId)
                            throw ex
                        } catch (ex: Exception) {
                            // C-04: Never blindly refund on ambiguous DB/JDBC exceptions — probe PostgreSQL by idempotencyKey first!
                            when (val probe = probeSellErrorOutcome(service, playerUuid, idempotencyKey)) {
                                is SellErrorProbeOutcome.AlreadyCommitted -> {
                                    val committed = probe.committed
                                    SuitCoreRuntime.logger.warn(
                                        "instantSell threw post-commit exception for {} ({}, key={}); DB commit confirmed (filled={}, earned={}, unfilled={}) — suppressing duplicate refund",
                                        playerUuid, itemId, idempotencyKey, committed.filledQuantity, committed.totalEarned, committed.unfilledQuantity, ex
                                    )
                                    val committedReturn = committed.returnReservation
                                    if (committed.unfilledQuantity > 0 && committedReturn != null) {
                                        handoffToFallback = true
                                        deliverReservedInstantSellReturn(
                                            server = server,
                                            service = service,
                                            player = player,
                                            playerUuid = playerUuid,
                                            itemId = itemId,
                                            template = template,
                                            reservation = committedReturn,
                                            filledQuantity = committed.filledQuantity,
                                            totalEarned = committed.totalEarned,
                                            minUnitPrice = minUnitPrice,
                                            onDone = { releaseInFlight(playerUuid) },
                                            onComplete = onComplete
                                        )
                                    } else {
                                        runOnValidatedPlayer(server, playerUuid, player) {
                                            player.sendSystemMessage(
                                                Component.literal(
                                                    "[Bazaar] 즉시 판매가 DB에 정상 반영되었습니다: $itemId ${committed.filledQuantity}개 (+${committed.totalEarned} 코인)"
                                                )
                                            )
                                            onComplete()
                                        }
                                    }
                                }
                                SellErrorProbeOutcome.ConfirmedRolledBack -> {
                                    SuitCoreRuntime.logger.error(
                                        "Instant sell failed and confirmed rolled back for {} ({}, key={}); safely returning {} items",
                                        playerUuid, itemId, idempotencyKey, requestedQuantity, ex
                                    )
                                    handoffToFallback = true
                                    deliverOrFallback(
                                        server = server,
                                        service = service,
                                        player = player,
                                        playerUuid = playerUuid,
                                        itemId = itemId,
                                        template = template,
                                        quantity = requestedQuantity,
                                        fallbackReason = SettlementReason.INSTANT_SELL_RETURN,
                                        orderId = null,
                                        tradeId = null,
                                        onDone = { releaseInFlight(playerUuid) }
                                    ) { _, remainder, fallbackSaved ->
                                        val suffix = when {
                                            remainder <= 0 -> ""
                                            fallbackSaved -> " (정산함에 ${remainder}개 보관)"
                                            else -> " (경고: 미반환 ${remainder}개 정산함 저장 실패! 관리자에게 문의하세요)"
                                        }
                                        player.sendSystemMessage(
                                            Component.literal("[Bazaar] 판매 실패(${formatSafeOrderError(ex)}): 아이템을 반환했습니다.$suffix")
                                        )
                                        onComplete()
                                    }
                                }
                                is SellErrorProbeOutcome.IndeterminateDbUnreachable -> {
                                    // INV-CNC-005 / C-04: Do NOT auto-refund when DB reachability is lost; audit for manual reconciliation.
                                    SuitCoreRuntime.logger.error(
                                        "CRITICAL: instantSell failed with indeterminate commit state (DB unreachable on probe) for {} (itemId={}, qty={}, key={}) — manual audit required; auto-refund suppressed to prevent duplication",
                                        playerUuid, itemId, requestedQuantity, idempotencyKey, probe.probeError
                                    )
                                    runOnValidatedPlayer(server, playerUuid, player) {
                                        player.sendSystemMessage(
                                            Component.literal(
                                                "[Bazaar] 데이터베이스 연결 불안정으로 판매 결과를 즉시 확인할 수 없습니다. 중복 방지를 위해 자동 환불을 보류했으니 관리자에게 문의하세요. (추적키: ${idempotencyKey.toString().take(8)})"
                                            )
                                        )
                                        onComplete()
                                    }
                                }
                            }
                        } finally {
                            if (!handoffToFallback) {
                                releaseInFlight(playerUuid)
                            }
                        }
                    }
                }
            } finally {
                if (!handoffToServer) {
                    releaseInFlight(playerUuid)
                }
            }
        }
    }

    fun placeBuyOrder(
        player: ServerPlayer,
        rawItemId: String,
        quantity: Int,
        unitPrice: Long,
        onComplete: () -> Unit = {}
    ) {
        if (!requireLivePlayer(player, "매수 주문")) return
        if (quantity <= 0 || unitPrice <= 0L) {
            player.sendSystemMessage(Component.literal("[Bazaar] 수량과 단가는 1 이상이어야 합니다."))
            return
        }
        val totalEscrow = try {
            Math.multiplyExact(quantity.toLong(), unitPrice)
        } catch (_: ArithmeticException) {
            player.sendSystemMessage(Component.literal("[Bazaar] 주문 총액이 허용 범위를 초과했습니다."))
            return
        }
        val itemId = BazaarItemResolver.normalizeItemId(rawItemId)
        if (BazaarItemResolver.createTemplateStack(itemId) == null) {
            player.sendSystemMessage(Component.literal("[Bazaar] 바자에서 거래할 수 없는 아이템입니다: $itemId"))
            return
        }
        val service = serviceOrNull() ?: run {
            player.sendSystemMessage(Component.literal("[Bazaar] 데이터베이스가 아직 준비되지 않았습니다."))
            return
        }
        if (!acquireInFlightOrNotify(player, "매수 주문")) return
        val server = player.level().server
        val playerUuid = player.uuid

        SuitCoreRuntime.ioScope.launch {
            try {
                val order = service.placeBuyOrder(playerUuid, itemId, quantity, unitPrice)
                runOnValidatedPlayer(server, playerUuid, player) {
                    if (order == null) {
                        player.sendSystemMessage(
                            Component.literal("[Bazaar] 잔고가 부족하여 매수 주문을 등록할 수 없습니다. (필요: $totalEscrow 코인)")
                        )
                    } else {
                        player.sendSystemMessage(
                            Component.literal(
                                "[Bazaar] 매수 주문 #${order.id} 등록 완료: $itemId ${quantity}개 @ ${unitPrice} 코인"
                            )
                        )
                    }
                    onComplete()
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("placeBuyOrder failed for {} ({})", playerUuid, itemId, ex)
                runOnValidatedPlayer(server, playerUuid, player) {
                    player.sendSystemMessage(Component.literal("[Bazaar] 매수 주문 등록 실패: ${formatSafeOrderError(ex)}"))
                    onComplete()
                }
            } finally {
                releaseInFlight(playerUuid)
            }
        }
    }

    fun placeSellOrder(
        player: ServerPlayer,
        rawItemId: String,
        quantity: Int,
        unitPrice: Long,
        onComplete: () -> Unit = {}
    ) {
        if (!requireLivePlayer(player, "매도 주문")) return
        if (quantity <= 0 || unitPrice <= 0L) {
            player.sendSystemMessage(Component.literal("[Bazaar] 수량과 단가는 1 이상이어야 합니다."))
            return
        }
        try {
            Math.multiplyExact(quantity.toLong(), unitPrice)
        } catch (_: ArithmeticException) {
            player.sendSystemMessage(Component.literal("[Bazaar] 주문 총액이 허용 범위를 초과했습니다."))
            return
        }
        val itemId = BazaarItemResolver.normalizeItemId(rawItemId)
        val template = BazaarItemResolver.createTemplateStack(itemId)
        if (template == null) {
            player.sendSystemMessage(Component.literal("[Bazaar] 알 수 없는 아이템입니다: $itemId"))
            return
        }
        val service = serviceOrNull() ?: run {
            player.sendSystemMessage(Component.literal("[Bazaar] 데이터베이스가 아직 준비되지 않았습니다."))
            return
        }

        // Non-mutating pre-check on server thread before async item registration check (H-8).
        val initialOwned = InventoryDelivery.countMatching(player.inventory, template)
        if (initialOwned < quantity) {
            player.sendSystemMessage(
                Component.literal("[Bazaar] 인벤토리에 아이템이 부족합니다. (요청: ${quantity}개, 보유: ${initialOwned}개)")
            )
            return
        }
        if (!acquireInFlightOrNotify(player, "매도 주문")) return

        val server = player.level().server
        val playerUuid = player.uuid

        SuitCoreRuntime.ioScope.launch {
            var handoffToServer = false
            try {
                val activeItem = try {
                    service.isActiveItem(itemId)
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    SuitCoreRuntime.logger.error("Failed active-item precheck for placeSellOrder {} ({})", playerUuid, itemId, ex)
                    runOnValidatedPlayer(server, playerUuid, player) {
                        player.sendSystemMessage(Component.literal("[Bazaar] 품목 검증 중 오류가 발생했습니다. 잠시 후 다시 시도하세요."))
                        onComplete()
                    }
                    return@launch
                }
                if (!activeItem) {
                    runOnValidatedPlayer(server, playerUuid, player) {
                        player.sendSystemMessage(Component.literal("[Bazaar] 바자에 등록되지 않았거나 비활성화된 품목입니다: $itemId"))
                        onComplete()
                    }
                    return@launch
                }

                handoffToServer = true
                // Remove items on server thread ONLY AFTER DB verified active bazaar item (H-8).
                ServerSessionGuard.runWithSessionCheck(
                    runtime = ServerSessionGuard.minecraftRuntime(server),
                    playerUuid = playerUuid,
                    expectedSession = player,
                    onValidSession = { activePlayer ->
                        if (SuitCoreRuntime.isShuttingDown) {
                            activePlayer.sendSystemMessage(Component.literal("[Bazaar] 서버 종료 중이므로 매도 주문을 등록할 수 없습니다."))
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
                ) { validSession, removed ->
                    if (!validSession || !removed) {
                        releaseInFlight(playerUuid)
                        return@runWithSessionCheck
                    }
                    SuitCoreRuntime.ioScope.launch {
                        val idempotencyKey = UUID.randomUUID()
                        var handoffToFallback = false
                        try {
                            val order = service.placeSellOrder(
                                ownerUuid = playerUuid,
                                itemId = itemId,
                                quantity = quantity,
                                unitPrice = unitPrice,
                                idempotencyKey = idempotencyKey
                            )
                            runOnValidatedPlayer(server, playerUuid, player) {
                                player.sendSystemMessage(
                                    Component.literal(
                                        "[Bazaar] 매도 주문 #${order.id} 등록 완료: $itemId ${quantity}개 @ ${unitPrice} 코인"
                                    )
                                )
                                onComplete()
                            }
                        } catch (ex: CancellationException) {
                            // M-1: Never return items on shutdown cancellation because DB order may have committed!
                            SuitCoreRuntime.logger.warn("placeSellOrder coroutine cancelled during shutdown for {} ({}); skipping automatic return to prevent duplication", playerUuid, itemId)
                            throw ex
                        } catch (ex: Exception) {
                            // C-04: Never blindly refund on ambiguous DB/JDBC exceptions — probe PostgreSQL by idempotencyKey first!
                            when (val probe = probeSellErrorOutcome(service, playerUuid, idempotencyKey)) {
                                is SellErrorProbeOutcome.AlreadyCommitted -> {
                                    val committed = probe.committed
                                    SuitCoreRuntime.logger.warn(
                                        "placeSellOrder threw post-commit exception for {} ({}, key={}); DB commit confirmed (orderId={}) — suppressing duplicate refund",
                                        playerUuid, itemId, idempotencyKey, committed.orderId, ex
                                    )
                                    runOnValidatedPlayer(server, playerUuid, player) {
                                        player.sendSystemMessage(
                                            Component.literal(
                                                "[Bazaar] 매도 주문 #${committed.orderId ?: "-"} 이(가) DB에 정상 등록되었습니다: $itemId ${quantity}개 @ ${unitPrice} 코인"
                                            )
                                        )
                                        onComplete()
                                    }
                                }
                                SellErrorProbeOutcome.ConfirmedRolledBack -> {
                                    SuitCoreRuntime.logger.error(
                                        "placeSellOrder failed and confirmed rolled back for {} ({}, key={}); safely returning {} items",
                                        playerUuid, itemId, idempotencyKey, quantity, ex
                                    )
                                    handoffToFallback = true
                                    deliverOrFallback(
                                        server = server,
                                        service = service,
                                        player = player,
                                        playerUuid = playerUuid,
                                        itemId = itemId,
                                        template = template,
                                        quantity = quantity,
                                        fallbackReason = SettlementReason.CANCEL_SELL_RETURN,
                                        orderId = null,
                                        tradeId = null,
                                        onDone = { releaseInFlight(playerUuid) }
                                    ) { _, remainder, fallbackSaved ->
                                        val suffix = when {
                                            remainder <= 0 -> ""
                                            fallbackSaved -> " (정산함에 ${remainder}개 보관)"
                                            else -> " (경고: 미반환 ${remainder}개 정산함 저장 실패! 관리자에게 문의하세요)"
                                        }
                                        player.sendSystemMessage(
                                            Component.literal("[Bazaar] 매도 주문 등록 실패(${formatSafeOrderError(ex)}): 아이템을 반환했습니다.$suffix")
                                        )
                                        onComplete()
                                    }
                                }
                                is SellErrorProbeOutcome.IndeterminateDbUnreachable -> {
                                    SuitCoreRuntime.logger.error(
                                        "CRITICAL: placeSellOrder failed with indeterminate commit state (DB unreachable on probe) for {} (itemId={}, qty={}, unitPrice={}, key={}) — manual audit required; auto-refund suppressed to prevent duplication",
                                        playerUuid, itemId, quantity, unitPrice, idempotencyKey, probe.probeError
                                    )
                                    runOnValidatedPlayer(server, playerUuid, player) {
                                        player.sendSystemMessage(
                                            Component.literal(
                                                "[Bazaar] 데이터베이스 연결 불안정으로 매도 주문 등록 결과를 확인할 수 없습니다. 중복 방지를 위해 자동 환불을 보류했으니 관리자에게 문의하세요. (추적키: ${idempotencyKey.toString().take(8)})"
                                            )
                                        )
                                        onComplete()
                                    }
                                }
                            }
                        } finally {
                            if (!handoffToFallback) {
                                releaseInFlight(playerUuid)
                            }
                        }
                    }
                }
            } finally {
                if (!handoffToServer) {
                    releaseInFlight(playerUuid)
                }
            }
        }
    }

    fun cancelOrder(
        player: ServerPlayer,
        orderId: Long,
        onComplete: () -> Unit = {}
    ) {
        if (!requireLivePlayer(player, "주문 취소")) return
        val service = serviceOrNull() ?: run {
            player.sendSystemMessage(Component.literal("[Bazaar] 데이터베이스가 아직 준비되지 않았습니다."))
            return
        }
        if (!acquireInFlightOrNotify(player, "주문 취소")) return
        val server = player.level().server
        val playerUuid = player.uuid

        SuitCoreRuntime.ioScope.launch {
            try {
                val cancelled = service.cancelOrder(playerUuid, orderId)
                runOnValidatedPlayer(server, playerUuid, player) {
                    if (cancelled == null) {
                        player.sendSystemMessage(
                            Component.literal("[Bazaar] 주문 #$orderId 을(를) 취소할 수 없습니다. (없거나 본인 소유가 아니거나 이미 종료됨)")
                        )
                    } else {
                        val detail = when (cancelled.side) {
                            OrderSide.BUY -> "환불 코인 ${cancelled.refundedCoins} (정산함 #${cancelled.settlementId ?: "-"})"
                            OrderSide.SELL -> "반환 아이템 ${cancelled.refundedQuantity}개 (정산함 #${cancelled.settlementId ?: "-"})"
                        }
                        player.sendSystemMessage(Component.literal("[Bazaar] 주문 #${cancelled.orderId} 취소 완료: $detail"))
                    }
                    onComplete()
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("cancelOrder failed for {} (orderId={})", playerUuid, orderId, ex)
                runOnValidatedPlayer(server, playerUuid, player) {
                    player.sendSystemMessage(Component.literal("[Bazaar] 주문 취소 중 오류가 발생했습니다."))
                    onComplete()
                }
            } finally {
                releaseInFlight(playerUuid)
            }
        }
    }

    /**
     * Claims a single settlement by ID (COIN or ITEM).
     * Item settlements follow AVAILABLE -> DELIVERING -> server-thread insert -> DELIVERED (INV-CNC-003).
     */
    fun claimSingleSettlement(
        player: ServerPlayer,
        settlementId: Long,
        onComplete: () -> Unit = {}
    ) {
        if (!requireLivePlayer(player, "정산 수령")) return
        val service = serviceOrNull() ?: run {
            player.sendSystemMessage(Component.literal("[Bazaar] 데이터베이스가 아직 준비되지 않았습니다."))
            return
        }
        if (!acquireInFlightOrNotify(player, "정산 수령")) return
        val server = player.level().server
        val playerUuid = player.uuid

        SuitCoreRuntime.ioScope.launch {
            var handoffToItemClaim = false
            try {
                val target = service.getSettlementById(playerUuid, settlementId)
                if (target == null || target.status != SettlementStatus.AVAILABLE) {
                    runOnValidatedPlayer(server, playerUuid, player) {
                        player.sendSystemMessage(
                            Component.literal("[Bazaar] 수령 가능한 정산 #$settlementId 을(를) 찾을 수 없습니다.")
                        )
                        onComplete()
                    }
                    return@launch
                }

                when (target.kind) {
                    SettlementKind.COIN -> {
                        val coins = service.claimCoinSettlement(playerUuid, settlementId)
                        runOnValidatedPlayer(server, playerUuid, player) {
                            if (coins != null) {
                                player.sendSystemMessage(
                                    Component.literal("[Bazaar] 정산 #$settlementId 수령 완료: +$coins 코인")
                                )
                            } else {
                                player.sendSystemMessage(
                                    Component.literal("[Bazaar] 정산 #$settlementId 은(는) 이미 처리되었습니다.")
                                )
                            }
                            onComplete()
                        }
                    }

                    SettlementKind.ITEM -> {
                        handoffToItemClaim = true
                        claimReservedItemSettlement(
                            server = server,
                            service = service,
                            player = player,
                            playerUuid = playerUuid,
                            settlementId = settlementId,
                            onDone = { releaseInFlight(playerUuid) },
                            onComplete = onComplete
                        )
                    }
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("claimSingleSettlement failed for {} (settlementId={})", playerUuid, settlementId, ex)
                runOnValidatedPlayer(server, playerUuid, player) {
                    player.sendSystemMessage(Component.literal("[Bazaar] 정산 수령 중 오류가 발생했습니다."))
                    onComplete()
                }
            } finally {
                if (!handoffToItemClaim) {
                    releaseInFlight(playerUuid)
                }
            }
        }
    }

    /**
     * Claims all AVAILABLE settlements for the player: all COIN settlements atomically first, then ITEM settlements.
     */
    fun claimAllSettlements(
        player: ServerPlayer,
        onComplete: () -> Unit = {}
    ) {
        if (!requireLivePlayer(player, "정산 수령")) return
        val service = serviceOrNull() ?: run {
            player.sendSystemMessage(Component.literal("[Bazaar] 데이터베이스가 아직 준비되지 않았습니다."))
            return
        }
        if (!acquireInFlightOrNotify(player, "정산 일괄 수령")) return
        val server = player.level().server
        val playerUuid = player.uuid

        SuitCoreRuntime.ioScope.launch {
            var handoffToItems = false
            try {
                val (coinCount, totalCoins) = service.claimAllAvailableCoinSettlements(playerUuid)
                val itemSettlements = service.listAvailableSettlementsForOwner(playerUuid)
                    .filter { it.kind == SettlementKind.ITEM }

                if (coinCount == 0 && itemSettlements.isEmpty()) {
                    runOnValidatedPlayer(server, playerUuid, player) {
                        player.sendSystemMessage(Component.literal("[Bazaar] 수령 가능한 정산 내역이 없습니다."))
                        onComplete()
                    }
                    return@launch
                }

                if (itemSettlements.isEmpty()) {
                    runOnValidatedPlayer(server, playerUuid, player) {
                        player.sendSystemMessage(
                            Component.literal("[Bazaar] 정산 일괄 수령 완료: 코인 ${coinCount}건 (+${totalCoins} 코인)")
                        )
                        onComplete()
                    }
                    return@launch
                }

                handoffToItems = true
                // Process item settlements sequentially to keep reservation -> server-thread insert -> ack strict.
                processItemClaimsSequentially(
                    server = server,
                    service = service,
                    player = player,
                    playerUuid = playerUuid,
                    remainingItems = itemSettlements.map { it.id to it.itemId },
                    index = 0,
                    fullItemIds = mutableSetOf(),
                    totalCoins = totalCoins,
                    coinCount = coinCount,
                    totalItemsDelivered = 0,
                    itemClaimsCompleted = 0,
                    itemClaimsSkipped = 0,
                    onDone = { releaseInFlight(playerUuid) },
                    onComplete = onComplete
                )
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("claimAllSettlements failed for {}", playerUuid, ex)
                runOnValidatedPlayer(server, playerUuid, player) {
                    player.sendSystemMessage(Component.literal("[Bazaar] 일괄 수령 중 오류가 발생했습니다."))
                    onComplete()
                }
            } finally {
                if (!handoffToItems) {
                    releaseInFlight(playerUuid)
                }
            }
        }
    }

    private fun processItemClaimsSequentially(
        server: MinecraftServer,
        service: BazaarService,
        player: ServerPlayer,
        playerUuid: UUID,
        remainingItems: List<Pair<Long, String?>>,
        index: Int,
        fullItemIds: MutableSet<String>,
        totalCoins: Long,
        coinCount: Int,
        totalItemsDelivered: Int,
        itemClaimsCompleted: Int,
        itemClaimsSkipped: Int,
        onDone: () -> Unit,
        onComplete: () -> Unit
    ) {
        if (SuitCoreRuntime.isShuttingDown || index >= remainingItems.size) {
            onDone()
            runOnValidatedPlayer(server, playerUuid, player) {
                val skippedText = if (itemClaimsSkipped > 0) ", 공간 부족 보류 ${itemClaimsSkipped}건" else ""
                player.sendSystemMessage(
                    Component.literal(
                        "[Bazaar] 정산 일괄 수령 완료: 코인 ${coinCount}건 (+${totalCoins} 코인), 아이템 ${itemClaimsCompleted}건 (${totalItemsDelivered}개 지급$skippedText)"
                    )
                )
                onComplete()
            }
            return
        }

        val (settlementId, hintItemId) = remainingItems[index]
        if (hintItemId != null && hintItemId in fullItemIds) {
            processItemClaimsSequentially(
                server, service, player, playerUuid, remainingItems, index + 1, fullItemIds,
                totalCoins, coinCount, totalItemsDelivered, itemClaimsCompleted, itemClaimsSkipped + 1, onDone, onComplete
            )
            return
        }

        SuitCoreRuntime.ioScope.launch {
            val reservation = try {
                service.reserveItemSettlement(playerUuid, settlementId)
            } catch (ex: CancellationException) {
                onDone()
                throw ex
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to reserve item settlement {} for {}", settlementId, playerUuid, ex)
                null
            }

            if (reservation == null) {
                processItemClaimsSequentially(
                    server, service, player, playerUuid, remainingItems, index + 1, fullItemIds,
                    totalCoins, coinCount, totalItemsDelivered, itemClaimsCompleted, itemClaimsSkipped, onDone, onComplete
                )
                return@launch
            }

            // C-01 defense-in-depth: release DELIVERING -> AVAILABLE directly on ioScope during shutdown.
            if (SuitCoreRuntime.isShuttingDown) {
                try {
                    service.finishItemDelivery(reservation.settlementId, reservation.deliveryToken, 0)
                } catch (ex: CancellationException) {
                    onDone()
                    throw ex
                } catch (ex: Exception) {
                    SuitCoreRuntime.logger.error(
                        "CRITICAL: finishItemDelivery shutdown release failed (settlementId={}, token={})",
                        reservation.settlementId, reservation.deliveryToken, ex
                    )
                }
                onDone()
                return@launch
            }

            ServerSessionGuard.runWithSessionCheck(
                runtime = ServerSessionGuard.minecraftRuntime(server),
                playerUuid = playerUuid,
                expectedSession = player,
                onValidSession = { activePlayer ->
                    if (SuitCoreRuntime.isShuttingDown) {
                        0
                    } else {
                        val template = BazaarItemResolver.createTemplateStack(reservation.itemId)
                        if (template != null) {
                            InventoryDelivery.insertUpTo(activePlayer.inventory, template, reservation.itemAmount).inserted
                        } else {
                            0
                        }
                    }
                },
                onInvalidSession = { 0 }
            ) { validSession, delivered ->
                SuitCoreRuntime.ioScope.launch {
                    try {
                        service.finishItemDelivery(reservation.settlementId, reservation.deliveryToken, delivered)
                    } catch (ex: CancellationException) {
                        onDone()
                        throw ex
                    } catch (ex: Exception) {
                        SuitCoreRuntime.logger.error(
                            "CRITICAL: finishItemDelivery failed after inserting {} of {} (settlementId={}, token={})",
                            delivered, reservation.itemAmount, reservation.settlementId, reservation.deliveryToken, ex
                        )
                    }

                    // M-6: Stop zombie recursion immediately when player disconnected/died or server is stopping.
                    if (!validSession || SuitCoreRuntime.isShuttingDown) {
                        onDone()
                        return@launch
                    }

                    if (delivered < reservation.itemAmount) {
                        fullItemIds.add(reservation.itemId)
                    }
                    val nextCompleted = if (delivered > 0) itemClaimsCompleted + 1 else itemClaimsCompleted
                    val nextSkipped = if (delivered < reservation.itemAmount) itemClaimsSkipped + 1 else itemClaimsSkipped
                    processItemClaimsSequentially(
                        server, service, player, playerUuid, remainingItems, index + 1, fullItemIds,
                        totalCoins, coinCount, totalItemsDelivered + delivered, nextCompleted, nextSkipped, onDone, onComplete
                    )
                }
            }
        }
    }

    private suspend fun claimReservedItemSettlement(
        server: MinecraftServer,
        service: BazaarService,
        player: ServerPlayer,
        playerUuid: UUID,
        settlementId: Long,
        onDone: () -> Unit,
        onComplete: () -> Unit
    ) {
        val reservation = try {
            service.reserveItemSettlement(playerUuid, settlementId)
        } catch (ex: CancellationException) {
            onDone()
            throw ex
        } catch (ex: Exception) {
            onDone()
            throw ex
        }
        if (reservation == null) {
            onDone()
            runOnValidatedPlayer(server, playerUuid, player) {
                player.sendSystemMessage(Component.literal("[Bazaar] 정산 #$settlementId 은(는) 이미 수령 중이거나 완료되었습니다."))
                onComplete()
            }
            return
        }

        // C-01 defense-in-depth: release DELIVERING -> AVAILABLE directly on ioScope during shutdown.
        if (SuitCoreRuntime.isShuttingDown) {
            try {
                service.finishItemDelivery(
                    settlementId = reservation.settlementId,
                    deliveryToken = reservation.deliveryToken,
                    deliveredQuantity = 0
                )
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error(
                    "CRITICAL: finishItemDelivery shutdown release failed (settlementId={}, token={})",
                    reservation.settlementId, reservation.deliveryToken, ex
                )
            } finally {
                onDone()
            }
            return
        }

        ServerSessionGuard.runWithSessionCheck(
            runtime = ServerSessionGuard.minecraftRuntime(server),
            playerUuid = playerUuid,
            expectedSession = player,
            onValidSession = { activePlayer ->
                if (SuitCoreRuntime.isShuttingDown) {
                    DeliveryInsertResult(reservation.itemAmount, 0, reservation.itemAmount)
                } else {
                    val template = BazaarItemResolver.createTemplateStack(reservation.itemId)
                    if (template != null) {
                        InventoryDelivery.insertUpTo(activePlayer.inventory, template, reservation.itemAmount)
                    } else {
                        DeliveryInsertResult(reservation.itemAmount, 0, reservation.itemAmount)
                    }
                }
            },
            onInvalidSession = {
                DeliveryInsertResult(reservation.itemAmount, 0, reservation.itemAmount)
            }
        ) { _, insertResult ->
            SuitCoreRuntime.ioScope.launch {
                try {
                    val completion = service.finishItemDelivery(
                        settlementId = reservation.settlementId,
                        deliveryToken = reservation.deliveryToken,
                        deliveredQuantity = insertResult.inserted
                    )
                    runOnValidatedPlayer(server, playerUuid, player) {
                        if (insertResult.inserted == 0) {
                            player.sendSystemMessage(
                                Component.literal("[Bazaar] 인벤토리 공간이 없어 정산 #$settlementId 수령을 보류했습니다.")
                            )
                        } else if (insertResult.remainder > 0) {
                            player.sendSystemMessage(
                                Component.literal(
                                    "[Bazaar] 정산 #$settlementId 부분 수령: ${reservation.itemId} ${insertResult.inserted}개 지급 (잔여 ${insertResult.remainder}개는 정산 #${completion?.remainderSettlementId ?: "-"}으로 보존)"
                                )
                            )
                        } else {
                            player.sendSystemMessage(
                                Component.literal(
                                    "[Bazaar] 정산 #$settlementId 수령 완료: ${reservation.itemId} ${insertResult.inserted}개"
                                )
                            )
                        }
                        onComplete()
                    }
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    SuitCoreRuntime.logger.error(
                        "CRITICAL: finishItemDelivery failed after inserting {} of {} (settlementId={}, token={})",
                        insertResult.inserted, reservation.itemAmount, reservation.settlementId, reservation.deliveryToken, ex
                    )
                    runOnValidatedPlayer(server, playerUuid, player) {
                        player.sendSystemMessage(
                            Component.literal("[Bazaar] 정산 확정 기록 중 오류가 발생했습니다. 관리자에게 문의하세요. (#${reservation.settlementId})")
                        )
                        onComplete()
                    }
                } finally {
                    onDone()
                }
            }
        }
    }

    /**
     * Delivers unfilled items from an atomic `INSTANT_SELL_RETURN` `DELIVERING` reservation (`C-04`, `C-01`).
     * Releases directly to `AVAILABLE` on `ioScope` if the server is shutting down.
     */
    private suspend fun deliverReservedInstantSellReturn(
        server: MinecraftServer,
        service: BazaarService,
        player: ServerPlayer,
        playerUuid: UUID,
        itemId: String,
        template: ItemStack,
        reservation: ItemReservation,
        filledQuantity: Int,
        totalEarned: Long,
        minUnitPrice: Long?,
        onDone: () -> Unit,
        onComplete: () -> Unit
    ) {
        if (SuitCoreRuntime.isShuttingDown) {
            try {
                service.finishItemDelivery(
                    settlementId = reservation.settlementId,
                    deliveryToken = reservation.deliveryToken,
                    deliveredQuantity = 0
                )
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error(
                    "CRITICAL: instantSell return shutdown release failed (settlementId={}, token={}) for {}",
                    reservation.settlementId, reservation.deliveryToken, playerUuid, ex
                )
            } finally {
                onDone()
            }
            return
        }

        ServerSessionGuard.runWithSessionCheck(
            runtime = ServerSessionGuard.minecraftRuntime(server),
            playerUuid = playerUuid,
            expectedSession = player,
            onValidSession = { activePlayer ->
                if (SuitCoreRuntime.isShuttingDown) {
                    DeliveryInsertResult(requested = reservation.itemAmount, inserted = 0, remainder = reservation.itemAmount)
                } else {
                    InventoryDelivery.insertUpTo(activePlayer.inventory, template, reservation.itemAmount)
                }
            },
            onInvalidSession = {
                DeliveryInsertResult(requested = reservation.itemAmount, inserted = 0, remainder = reservation.itemAmount)
            }
        ) { stillSameSession, insertResult ->
            SuitCoreRuntime.ioScope.launch {
                try {
                    val completion = service.finishItemDelivery(
                        settlementId = reservation.settlementId,
                        deliveryToken = reservation.deliveryToken,
                        deliveredQuantity = insertResult.inserted
                    )
                    if (stillSameSession) {
                        runOnValidatedPlayer(server, playerUuid, player) {
                            val remainderMsg = when {
                                insertResult.remainder <= 0 -> ""
                                completion != null -> " (인벤토리 부족분 ${insertResult.remainder}개는 정산함으로 안전 보관됨)"
                                else -> " (경고: 정산 확정 기록 확인 필요 #${reservation.settlementId})"
                            }
                            if (filledQuantity > 0) {
                                player.sendSystemMessage(
                                    Component.literal(
                                        "[Bazaar] 즉시 판매 완료: $itemId ${filledQuantity}개 판매 (+${totalEarned} 코인), 미체결 ${insertResult.inserted}개 반환$remainderMsg"
                                    )
                                )
                            } else {
                                val priceHint = minUnitPrice?.let { " (최소 허용 단가: $it 코인)" } ?: ""
                                player.sendSystemMessage(
                                    Component.literal(
                                        "[Bazaar] 즉시 판매 가능한 매수 주문이 없어 ${insertResult.inserted}개를 반환했습니다.$priceHint$remainderMsg"
                                    )
                                )
                            }
                            onComplete()
                        }
                    }
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    SuitCoreRuntime.logger.error(
                        "CRITICAL: finishItemDelivery failed after instantSell return insert ({} of {}, settlementId={}, token={}) for {}",
                        insertResult.inserted, reservation.itemAmount, reservation.settlementId, reservation.deliveryToken, playerUuid, ex
                    )
                    if (stillSameSession) {
                        runOnValidatedPlayer(server, playerUuid, player) {
                            player.sendSystemMessage(
                                Component.literal(
                                    "[Bazaar] 미체결 반환 정산 확정 중 오류가 발생했습니다. 관리자에게 문의하세요. (#${reservation.settlementId})"
                                )
                            )
                            onComplete()
                        }
                    }
                } finally {
                    onDone()
                }
            }
        }
    }

    private fun deliverOrFallback(
        server: MinecraftServer,
        service: BazaarService,
        player: ServerPlayer,
        playerUuid: UUID,
        itemId: String,
        template: ItemStack,
        quantity: Int,
        fallbackReason: SettlementReason,
        orderId: Long?,
        tradeId: Long?,
        onDone: () -> Unit = {},
        onValidatedServerResult: (delivered: Int, remainder: Int, fallbackSaved: Boolean) -> Unit
    ) {
        // C-01 / C-04 defense-in-depth: during shutdown, persist fallback settlement directly on ioScope without server.execute bounce.
        if (SuitCoreRuntime.isShuttingDown) {
            SuitCoreRuntime.ioScope.launch {
                try {
                    service.createFallbackItemSettlement(
                        ownerUuid = playerUuid,
                        itemId = itemId,
                        quantity = quantity,
                        reason = fallbackReason,
                        orderId = orderId,
                        tradeId = tradeId
                    )
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    SuitCoreRuntime.logger.error(
                        "CRITICAL: failed to persist shutdown fallback settlement for {} (itemId={}, qty={}, reason={}, orderId={}, tradeId={})",
                        playerUuid, itemId, quantity, fallbackReason, orderId, tradeId, ex
                    )
                } finally {
                    onDone()
                }
            }
            return
        }

        ServerSessionGuard.runWithSessionCheck(
            runtime = ServerSessionGuard.minecraftRuntime(server),
            playerUuid = playerUuid,
            expectedSession = player,
            onValidSession = { activePlayer ->
                if (SuitCoreRuntime.isShuttingDown) {
                    DeliveryInsertResult(requested = quantity, inserted = 0, remainder = quantity)
                } else {
                    InventoryDelivery.insertUpTo(activePlayer.inventory, template, quantity)
                }
            },
            onInvalidSession = {
                DeliveryInsertResult(requested = quantity, inserted = 0, remainder = quantity)
            }
        ) { stillSameSession, insertResult ->
            if (insertResult.remainder > 0) {
                SuitCoreRuntime.ioScope.launch {
                    val saved = try {
                        service.createFallbackItemSettlement(
                            ownerUuid = playerUuid,
                            itemId = itemId,
                            quantity = insertResult.remainder,
                            reason = fallbackReason,
                            orderId = orderId,
                            tradeId = tradeId
                        )
                        true
                    } catch (ex: CancellationException) {
                        onDone()
                        throw ex
                    } catch (ex: Exception) {
                        SuitCoreRuntime.logger.error(
                            "CRITICAL: failed to persist fallback settlement for {} (itemId={}, qty={}, reason={}, orderId={}, tradeId={})",
                            playerUuid, itemId, insertResult.remainder, fallbackReason, orderId, tradeId, ex
                        )
                        false
                    }
                    onDone()
                    if (stillSameSession) {
                        runOnValidatedPlayer(server, playerUuid, player) {
                            onValidatedServerResult(insertResult.inserted, insertResult.remainder, saved)
                        }
                    }
                }
            } else {
                onDone()
                if (stillSameSession) {
                    onValidatedServerResult(insertResult.inserted, 0, true)
                }
            }
        }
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
}

