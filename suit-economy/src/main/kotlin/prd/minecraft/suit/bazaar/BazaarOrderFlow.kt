package prd.minecraft.suit.bazaar

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.minecraft.network.chat.Component
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.item.ItemStack
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.inventory.InventoryDelivery
import prd.minecraft.suit.thread.ServerSessionGuard
import java.util.UUID


/**
 * Limit order placement and cancellation orchestration delegated by [BazaarCoordinator] (`INV-CONS-001 ~ 006`, `C-04`).
 */
internal object BazaarOrderFlow {
    fun placeBuyOrder(
        player: ServerPlayer,
        rawItemId: String,
        quantity: Int,
        unitPrice: Long,
        onComplete: () -> Unit = {}
    ) {
        if (!BazaarCoordinator.requireLivePlayer(player, "매수 주문")) return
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
        val service = BazaarCoordinator.serviceOrNull() ?: run {
            player.sendSystemMessage(Component.literal("[Bazaar] 데이터베이스가 아직 준비되지 않았습니다."))
            return
        }
        if (!BazaarCoordinator.acquireInFlightOrNotify(player, "매수 주문")) return
        val server = player.level().server
        val playerUuid = player.uuid

        SuitCoreRuntime.ioScope.launch {
            try {
                val order = service.placeBuyOrder(playerUuid, itemId, quantity, unitPrice)
                BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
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
                BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
                    player.sendSystemMessage(Component.literal("[Bazaar] 매수 주문 등록 실패: ${BazaarCoordinator.formatSafeOrderError(ex)}"))
                    onComplete()
                }
            } finally {
                BazaarCoordinator.releaseInFlight(playerUuid)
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
        if (!BazaarCoordinator.requireLivePlayer(player, "매도 주문")) return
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
        val service = BazaarCoordinator.serviceOrNull() ?: run {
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
        if (!BazaarCoordinator.acquireInFlightOrNotify(player, "매도 주문")) return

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
                    BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
                        player.sendSystemMessage(Component.literal("[Bazaar] 품목 검증 중 오류가 발생했습니다. 잠시 후 다시 시도하세요."))
                        onComplete()
                    }
                    return@launch
                }
                if (!activeItem) {
                    BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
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
                        BazaarCoordinator.releaseInFlight(playerUuid)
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
                            BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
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
                            when (val probe = BazaarCoordinator.probeSellErrorOutcome(service, playerUuid, idempotencyKey)) {
                                is BazaarCoordinator.SellErrorProbeOutcome.AlreadyCommitted -> {
                                    val committed = probe.committed
                                    SuitCoreRuntime.logger.warn(
                                        "placeSellOrder threw post-commit exception for {} ({}, key={}); DB commit confirmed (orderId={}) — suppressing duplicate refund",
                                        playerUuid, itemId, idempotencyKey, committed.orderId, ex
                                    )
                                    BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
                                        player.sendSystemMessage(
                                            Component.literal(
                                                "[Bazaar] 매도 주문 #${committed.orderId ?: "-"} 이(가) DB에 정상 등록되었습니다: $itemId ${quantity}개 @ ${unitPrice} 코인"
                                            )
                                        )
                                        onComplete()
                                    }
                                }
                                BazaarCoordinator.SellErrorProbeOutcome.ConfirmedRolledBack -> {
                                    SuitCoreRuntime.logger.error(
                                        "placeSellOrder failed and confirmed rolled back for {} ({}, key={}); safely returning {} items",
                                        playerUuid, itemId, idempotencyKey, quantity, ex
                                    )
                                    handoffToFallback = true
                                    BazaarSettlementDelivery.deliverOrFallback(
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
                                        onDone = { BazaarCoordinator.releaseInFlight(playerUuid) }
                                    ) { _, remainder, fallbackSaved ->
                                        val suffix = when {
                                            remainder <= 0 -> ""
                                            fallbackSaved -> " (정산함에 ${remainder}개 보관)"
                                            else -> " (경고: 미반환 ${remainder}개 정산함 저장 실패! 관리자에게 문의하세요)"
                                        }
                                        player.sendSystemMessage(
                                            Component.literal("[Bazaar] 매도 주문 등록 실패(${BazaarCoordinator.formatSafeOrderError(ex)}): 아이템을 반환했습니다.$suffix")
                                        )
                                        onComplete()
                                    }
                                }
                                is BazaarCoordinator.SellErrorProbeOutcome.IndeterminateDbUnreachable -> {
                                    SuitCoreRuntime.logger.error(
                                        "CRITICAL: placeSellOrder failed with indeterminate commit state (DB unreachable on probe) for {} (itemId={}, qty={}, unitPrice={}, key={}) — manual audit required; auto-refund suppressed to prevent duplication",
                                        playerUuid, itemId, quantity, unitPrice, idempotencyKey, probe.probeError
                                    )
                                    BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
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
                                BazaarCoordinator.releaseInFlight(playerUuid)
                            }
                        }
                    }
                }
            } finally {
                if (!handoffToServer) {
                    BazaarCoordinator.releaseInFlight(playerUuid)
                }
            }
        }
    }

    fun cancelOrder(
        player: ServerPlayer,
        orderId: Long,
        onComplete: () -> Unit = {}
    ) {
        if (!BazaarCoordinator.requireLivePlayer(player, "주문 취소")) return
        val service = BazaarCoordinator.serviceOrNull() ?: run {
            player.sendSystemMessage(Component.literal("[Bazaar] 데이터베이스가 아직 준비되지 않았습니다."))
            return
        }
        if (!BazaarCoordinator.acquireInFlightOrNotify(player, "주문 취소")) return
        val server = player.level().server
        val playerUuid = player.uuid

        SuitCoreRuntime.ioScope.launch {
            try {
                val cancelled = service.cancelOrder(playerUuid, orderId)
                BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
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
                BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
                    player.sendSystemMessage(Component.literal("[Bazaar] 주문 취소 중 오류가 발생했습니다."))
                    onComplete()
                }
            } finally {
                BazaarCoordinator.releaseInFlight(playerUuid)
            }
        }
    }

    /**
     * Claims a single settlement by ID (COIN or ITEM).
     * Item settlements follow AVAILABLE -> DELIVERING -> server-thread insert -> DELIVERED (INV-CNC-003).
     */
}
