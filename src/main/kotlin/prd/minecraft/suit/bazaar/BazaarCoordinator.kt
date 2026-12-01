package prd.minecraft.suit.bazaar

import kotlinx.coroutines.launch
import net.minecraft.network.chat.Component
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.item.ItemStack
import prd.minecraft.suit.Suit
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.thread.ServerSessionGuard
import java.util.UUID

/**
 * Coordinates Bazaar operations across Minecraft's server thread and Suit.ioScope (PostgreSQL).
 *
 * Threading & Safety Contract:
 * - INV-IDN-001: Actor UUID is always taken from the authenticated [ServerPlayer.uuid].
 * - INV-THR-001: All PostgreSQL calls run on [Suit.ioScope].
 * - INV-THR-002: All inventory/chat/GUI operations run on [MinecraftServer.execute].
 * - INV-THR-003: Every async return to the server thread revalidates `server.playerList.getPlayer(uuid) === player`.
 * - INV-INST-001 ~ 005: Enforces full-capacity precheck for instant buy, fallback settlement on race,
 *   and exact removal + unfilled return for instant sell.
 */
object BazaarCoordinator {
    fun serviceOrNull(): BazaarService? {
        val handle = DatabaseManager.handleOrNull() ?: return null
        return BazaarService(handle, pricingProvider = { DynamicParameterRegistry.snapshot().bazaarPricing })
    }

    /**
     * Executes instant buy:
     * 1) Server thread: verify full requested quantity fits in 36 main slots (INV-INST-001, INV-INST-002).
     * 2) IO thread: execute PostgreSQL matching via [BazaarService.instantBuy].
     * 3) Server thread: revalidate session and insert filled items; preserve any race remainder
     *    in an AVAILABLE settlement (INV-INST-004, INV-THR-003).
     */
    private fun requireLivePlayer(player: ServerPlayer, actionLabel: String): Boolean {
        if (Suit.isShuttingDown) {
            player.sendSystemMessage(Component.literal("[Bazaar] 서버 종료 중이므로 ${actionLabel}할 수 없습니다."))
            return false
        }
        if (ServerSessionGuard.isLivePlayer(player)) return true
        player.sendSystemMessage(Component.literal("[Bazaar] 사망 상태에서는 ${actionLabel}할 수 없습니다. 리스폰 후 다시 시도하세요."))
        return false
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

        val server = player.level().server
        val playerUuid = player.uuid

        Suit.ioScope.launch {
            try {
                val result = service.instantBuy(playerUuid, itemId, requestedQuantity, maxUnitPrice)
                if (result.filledQuantity <= 0) {
                    runOnValidatedPlayer(server, playerUuid, player) {
                        player.sendSystemMessage(
                            Component.literal("[Bazaar] 즉시 구매 가능한 매물이 없거나 잔고가 부족합니다. ($itemId)")
                        )
                        onComplete()
                    }
                    return@launch
                }

                val reservation = result.deliveryReservation
                if (reservation == null) {
                    Suit.logger.error(
                        "CRITICAL: instantBuy returned filledQuantity={} without deliveryReservation for {} ({})",
                        result.filledQuantity, playerUuid, itemId
                    )
                    runOnValidatedPlayer(server, playerUuid, player) {
                        player.sendSystemMessage(Component.literal("[Bazaar] 즉시 구매 정산 예약 오류가 발생했습니다. 관리자에게 문의하세요."))
                        onComplete()
                    }
                    return@launch
                }

                // H-9: Deliver via crash-safe 3-step DELIVERING reservation created atomically inside instantBuy.
                ServerSessionGuard.runWithSessionCheck(
                    runtime = ServerSessionGuard.minecraftRuntime(server),
                    playerUuid = playerUuid,
                    expectedSession = player,
                    onValidSession = { activePlayer ->
                        InventoryDelivery.insertUpTo(activePlayer.inventory, template, reservation.itemAmount)
                    },
                    onInvalidSession = {
                        DeliveryInsertResult(requested = reservation.itemAmount, inserted = 0, remainder = reservation.itemAmount)
                    }
                ) { stillSameSession, insertResult ->
                    Suit.ioScope.launch {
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
                        } catch (ex: Exception) {
                            Suit.logger.error(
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
                        }
                    }
                }
            } catch (ex: IllegalArgumentException) {
                runOnValidatedPlayer(server, playerUuid, player) {
                    player.sendSystemMessage(Component.literal("[Bazaar] 구매 실패: ${ex.message}"))
                    onComplete()
                }
            } catch (ex: Exception) {
                Suit.logger.error("Instant buy failed for {} ({})", playerUuid, itemId, ex)
                runOnValidatedPlayer(server, playerUuid, player) {
                    player.sendSystemMessage(Component.literal("[Bazaar] 즉시 구매 처리 중 오류가 발생했습니다."))
                    onComplete()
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

        val server = player.level().server
        val playerUuid = player.uuid

        Suit.ioScope.launch {
            val activeItem = try {
                service.isActiveItem(itemId)
            } catch (ex: Exception) {
                Suit.logger.error("Failed active-item precheck for instantSell {} ({})", playerUuid, itemId, ex)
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

            // Withdraw items atomically on server thread ONLY AFTER DB verified active bazaar item (H-8, INV-INST-005).
            ServerSessionGuard.runWithSessionCheck(
                runtime = ServerSessionGuard.minecraftRuntime(server),
                playerUuid = playerUuid,
                expectedSession = player,
                onValidSession = { activePlayer ->
                    if (Suit.isShuttingDown) {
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
                if (!validSession || !removed) return@runWithSessionCheck
                Suit.ioScope.launch {
                    try {
                        val result = service.instantSell(playerUuid, itemId, requestedQuantity, minUnitPrice)
                        if (result.unfilledQuantity > 0) {
                            deliverOrFallback(
                                server = server,
                                service = service,
                                player = player,
                                playerUuid = playerUuid,
                                itemId = itemId,
                                template = template,
                                quantity = result.unfilledQuantity,
                                fallbackReason = SettlementReason.INSTANT_SELL_RETURN,
                                orderId = null,
                                tradeId = null
                            ) { returned, remainder, fallbackSaved ->
                                val remainderMsg = when {
                                    remainder <= 0 -> ""
                                    fallbackSaved -> " (인벤토리 부족분 ${remainder}개는 정산함 보관)"
                                    else -> " (경고: 인벤토리 부족분 ${remainder}개 정산함 저장 실패! 관리자에게 문의하세요)"
                                }
                                if (result.filledQuantity > 0) {
                                    player.sendSystemMessage(
                                        Component.literal(
                                            "[Bazaar] 즉시 판매 완료: $itemId ${result.filledQuantity}개 판매 (+${result.totalEarned} 코인), 미체결 ${returned}개 반환$remainderMsg"
                                        )
                                    )
                                } else {
                                    player.sendSystemMessage(
                                        Component.literal("[Bazaar] 즉시 판매 가능한 매수 주문이 없어 ${returned}개를 반환했습니다.$remainderMsg")
                                    )
                                }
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
                    } catch (ex: Exception) {
                        Suit.logger.error("Instant sell failed for {} ({}); returning {} items", playerUuid, itemId, requestedQuantity, ex)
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
                            tradeId = null
                        ) { _, remainder, fallbackSaved ->
                            val suffix = when {
                                remainder <= 0 -> ""
                                fallbackSaved -> " (정산함에 ${remainder}개 보관)"
                                else -> " (경고: 미반환 ${remainder}개 정산함 저장 실패! 관리자에게 문의하세요)"
                            }
                            player.sendSystemMessage(
                                Component.literal("[Bazaar] 판매 실패(${ex.message ?: "오류"}): 아이템을 반환했습니다.$suffix")
                            )
                            onComplete()
                        }
                    }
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
        val itemId = BazaarItemResolver.normalizeItemId(rawItemId)
        val service = serviceOrNull() ?: run {
            player.sendSystemMessage(Component.literal("[Bazaar] 데이터베이스가 아직 준비되지 않았습니다."))
            return
        }
        val server = player.level().server
        val playerUuid = player.uuid

        Suit.ioScope.launch {
            try {
                val order = service.placeBuyOrder(playerUuid, itemId, quantity, unitPrice)
                runOnValidatedPlayer(server, playerUuid, player) {
                    if (order == null) {
                        player.sendSystemMessage(
                            Component.literal("[Bazaar] 잔고가 부족하여 매수 주문을 등록할 수 없습니다. (필요: ${quantity.toLong() * unitPrice} 코인)")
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
            } catch (ex: Exception) {
                Suit.logger.error("placeBuyOrder failed for {} ({})", playerUuid, itemId, ex)
                runOnValidatedPlayer(server, playerUuid, player) {
                    player.sendSystemMessage(Component.literal("[Bazaar] 매수 주문 등록 실패: ${ex.message ?: "오류"}"))
                    onComplete()
                }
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

        val server = player.level().server
        val playerUuid = player.uuid

        Suit.ioScope.launch {
            val activeItem = try {
                service.isActiveItem(itemId)
            } catch (ex: Exception) {
                Suit.logger.error("Failed active-item precheck for placeSellOrder {} ({})", playerUuid, itemId, ex)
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

            // Remove items on server thread ONLY AFTER DB verified active bazaar item (H-8).
            ServerSessionGuard.runWithSessionCheck(
                runtime = ServerSessionGuard.minecraftRuntime(server),
                playerUuid = playerUuid,
                expectedSession = player,
                onValidSession = { activePlayer ->
                    if (Suit.isShuttingDown) {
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
                if (!validSession || !removed) return@runWithSessionCheck
                Suit.ioScope.launch {
                    try {
                        val order = service.placeSellOrder(playerUuid, itemId, quantity, unitPrice)
                        runOnValidatedPlayer(server, playerUuid, player) {
                            player.sendSystemMessage(
                                Component.literal(
                                    "[Bazaar] 매도 주문 #${order.id} 등록 완료: $itemId ${quantity}개 @ ${unitPrice} 코인"
                                )
                            )
                            onComplete()
                        }
                    } catch (ex: Exception) {
                        Suit.logger.error("placeSellOrder failed for {} ({}); returning {} items", playerUuid, itemId, quantity, ex)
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
                            tradeId = null
                        ) { _, remainder, fallbackSaved ->
                            val suffix = when {
                                remainder <= 0 -> ""
                                fallbackSaved -> " (정산함에 ${remainder}개 보관)"
                                else -> " (경고: 미반환 ${remainder}개 정산함 저장 실패! 관리자에게 문의하세요)"
                            }
                            player.sendSystemMessage(
                                Component.literal("[Bazaar] 매도 주문 등록 실패(${ex.message ?: "오류"}): 아이템을 반환했습니다.$suffix")
                            )
                            onComplete()
                        }
                    }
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
        val server = player.level().server
        val playerUuid = player.uuid

        Suit.ioScope.launch {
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
            } catch (ex: Exception) {
                Suit.logger.error("cancelOrder failed for {} (orderId={})", playerUuid, orderId, ex)
                runOnValidatedPlayer(server, playerUuid, player) {
                    player.sendSystemMessage(Component.literal("[Bazaar] 주문 취소 중 오류가 발생했습니다."))
                    onComplete()
                }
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
        val server = player.level().server
        val playerUuid = player.uuid

        Suit.ioScope.launch {
            try {
                val target = service.listSettlementsForOwner(playerUuid).firstOrNull { it.id == settlementId }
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
                        claimReservedItemSettlement(server, service, player, playerUuid, settlementId, onComplete)
                    }
                }
            } catch (ex: Exception) {
                Suit.logger.error("claimSingleSettlement failed for {} (settlementId={})", playerUuid, settlementId, ex)
                runOnValidatedPlayer(server, playerUuid, player) {
                    player.sendSystemMessage(Component.literal("[Bazaar] 정산 수령 중 오류가 발생했습니다."))
                    onComplete()
                }
            }
        }
    }

    /**
     * Claims all AVAILABLE settlements for the player: all COIN settlements first, then ITEM settlements.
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
        val server = player.level().server
        val playerUuid = player.uuid

        Suit.ioScope.launch {
            try {
                val available = service.listSettlementsForOwner(playerUuid)
                    .filter { it.status == SettlementStatus.AVAILABLE }
                if (available.isEmpty()) {
                    runOnValidatedPlayer(server, playerUuid, player) {
                        player.sendSystemMessage(Component.literal("[Bazaar] 수령 가능한 정산 내역이 없습니다."))
                        onComplete()
                    }
                    return@launch
                }

                var totalCoins = 0L
                var coinCount = 0
                for (s in available.filter { it.kind == SettlementKind.COIN }) {
                    val coins = service.claimCoinSettlement(playerUuid, s.id)
                    if (coins != null) {
                        totalCoins += coins
                        coinCount++
                    }
                }

                val itemSettlements = available.filter { it.kind == SettlementKind.ITEM }
                if (itemSettlements.isEmpty()) {
                    runOnValidatedPlayer(server, playerUuid, player) {
                        player.sendSystemMessage(
                            Component.literal("[Bazaar] 정산 일괄 수령 완료: 코인 ${coinCount}건 (+${totalCoins} 코인)")
                        )
                        onComplete()
                    }
                    return@launch
                }

                // Process item settlements sequentially to keep reservation -> server-thread insert -> ack strict.
                processItemClaimsSequentially(
                    server = server,
                    service = service,
                    player = player,
                    playerUuid = playerUuid,
                    remainingIds = itemSettlements.map { it.id },
                    index = 0,
                    totalCoins = totalCoins,
                    coinCount = coinCount,
                    totalItemsDelivered = 0,
                    itemClaimsCompleted = 0,
                    itemClaimsSkipped = 0,
                    onComplete = onComplete
                )
            } catch (ex: Exception) {
                Suit.logger.error("claimAllSettlements failed for {}", playerUuid, ex)
                runOnValidatedPlayer(server, playerUuid, player) {
                    player.sendSystemMessage(Component.literal("[Bazaar] 일괄 수령 중 오류가 발생했습니다."))
                    onComplete()
                }
            }
        }
    }

    private fun processItemClaimsSequentially(
        server: MinecraftServer,
        service: BazaarService,
        player: ServerPlayer,
        playerUuid: UUID,
        remainingIds: List<Long>,
        index: Int,
        totalCoins: Long,
        coinCount: Int,
        totalItemsDelivered: Int,
        itemClaimsCompleted: Int,
        itemClaimsSkipped: Int,
        onComplete: () -> Unit
    ) {
        if (index >= remainingIds.size) {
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

        val settlementId = remainingIds[index]
        Suit.ioScope.launch {
            val reservation = try {
                service.reserveItemSettlement(playerUuid, settlementId)
            } catch (ex: Exception) {
                Suit.logger.error("Failed to reserve item settlement {} for {}", settlementId, playerUuid, ex)
                null
            }

            if (reservation == null) {
                processItemClaimsSequentially(
                    server, service, player, playerUuid, remainingIds, index + 1,
                    totalCoins, coinCount, totalItemsDelivered, itemClaimsCompleted, itemClaimsSkipped, onComplete
                )
                return@launch
            }

            ServerSessionGuard.runWithSessionCheck(
                runtime = ServerSessionGuard.minecraftRuntime(server),
                playerUuid = playerUuid,
                expectedSession = player,
                onValidSession = { activePlayer ->
                    val template = BazaarItemResolver.createTemplateStack(reservation.itemId)
                    if (template != null) {
                        InventoryDelivery.insertUpTo(activePlayer.inventory, template, reservation.itemAmount).inserted
                    } else {
                        0
                    }
                },
                onInvalidSession = { 0 }
            ) { _, delivered ->
                Suit.ioScope.launch {
                    try {
                        service.finishItemDelivery(reservation.settlementId, reservation.deliveryToken, delivered)
                    } catch (ex: Exception) {
                        Suit.logger.error(
                            "CRITICAL: finishItemDelivery failed after inserting {} of {} (settlementId={}, token={})",
                            delivered, reservation.itemAmount, reservation.settlementId, reservation.deliveryToken, ex
                        )
                    }

                    val nextCompleted = if (delivered > 0) itemClaimsCompleted + 1 else itemClaimsCompleted
                    val nextSkipped = if (delivered < reservation.itemAmount) itemClaimsSkipped + 1 else itemClaimsSkipped
                    processItemClaimsSequentially(
                        server, service, player, playerUuid, remainingIds, index + 1,
                        totalCoins, coinCount, totalItemsDelivered + delivered, nextCompleted, nextSkipped, onComplete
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
        onComplete: () -> Unit
    ) {
        val reservation = service.reserveItemSettlement(playerUuid, settlementId)
        if (reservation == null) {
            runOnValidatedPlayer(server, playerUuid, player) {
                player.sendSystemMessage(Component.literal("[Bazaar] 정산 #$settlementId 은(는) 이미 수령 중이거나 완료되었습니다."))
                onComplete()
            }
            return
        }

        ServerSessionGuard.runWithSessionCheck(
            runtime = ServerSessionGuard.minecraftRuntime(server),
            playerUuid = playerUuid,
            expectedSession = player,
            onValidSession = { activePlayer ->
                val template = BazaarItemResolver.createTemplateStack(reservation.itemId)
                if (template != null) {
                    InventoryDelivery.insertUpTo(activePlayer.inventory, template, reservation.itemAmount)
                } else {
                    DeliveryInsertResult(reservation.itemAmount, 0, reservation.itemAmount)
                }
            },
            onInvalidSession = {
                DeliveryInsertResult(reservation.itemAmount, 0, reservation.itemAmount)
            }
        ) { _, insertResult ->
            Suit.ioScope.launch {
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
                } catch (ex: Exception) {
                    Suit.logger.error(
                        "CRITICAL: finishItemDelivery failed after inserting {} of {} (settlementId={}, token={})",
                        insertResult.inserted, reservation.itemAmount, reservation.settlementId, reservation.deliveryToken, ex
                    )
                    runOnValidatedPlayer(server, playerUuid, player) {
                        player.sendSystemMessage(
                            Component.literal("[Bazaar] 정산 확정 기록 중 오류가 발생했습니다. 관리자에게 문의하세요. (#${reservation.settlementId})")
                        )
                        onComplete()
                    }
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
        onValidatedServerResult: (delivered: Int, remainder: Int, fallbackSaved: Boolean) -> Unit
    ) {
        ServerSessionGuard.runWithSessionCheck(
            runtime = ServerSessionGuard.minecraftRuntime(server),
            playerUuid = playerUuid,
            expectedSession = player,
            onValidSession = { activePlayer ->
                InventoryDelivery.insertUpTo(activePlayer.inventory, template, quantity)
            },
            onInvalidSession = {
                DeliveryInsertResult(requested = quantity, inserted = 0, remainder = quantity)
            }
        ) { stillSameSession, insertResult ->
            if (insertResult.remainder > 0) {
                Suit.ioScope.launch {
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
                    } catch (ex: Exception) {
                        Suit.logger.error(
                            "CRITICAL: failed to persist fallback settlement for {} (itemId={}, qty={}, reason={}, orderId={}, tradeId={})",
                            playerUuid, itemId, insertResult.remainder, fallbackReason, orderId, tradeId, ex
                        )
                        false
                    }
                    if (stillSameSession) {
                        runOnValidatedPlayer(server, playerUuid, player) {
                            onValidatedServerResult(insertResult.inserted, insertResult.remainder, saved)
                        }
                    }
                }
            } else if (stillSameSession) {
                onValidatedServerResult(insertResult.inserted, 0, true)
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

