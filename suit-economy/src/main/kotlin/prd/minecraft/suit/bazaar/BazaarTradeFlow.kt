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
import prd.minecraft.suit.thread.ServerSessionGuard
import java.util.UUID


/**
 * Instant buy/sell orchestration delegated by [BazaarCoordinator] (`INV-INST-001 ~ 005`, `C-04`).
 */
internal object BazaarTradeFlow {
    fun instantBuy(
        player: ServerPlayer,
        rawItemId: String,
        requestedQuantity: Int,
        maxUnitPrice: Long? = null,
        onComplete: () -> Unit = {}
    ) {
        if (!BazaarCoordinator.requireLivePlayer(player, "즉시 구매")) return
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

        val service = BazaarCoordinator.serviceOrNull()
        if (service == null) {
            player.sendSystemMessage(Component.literal("[Bazaar] 데이터베이스가 아직 준비되지 않았습니다."))
            return
        }
        if (!BazaarCoordinator.acquireInFlightOrNotify(player, "즉시 구매")) return

        val server = player.level().server
        val playerUuid = player.uuid

        SuitCoreRuntime.ioScope.launch {
            var handoffToDelivery = false
            try {
                val result = service.instantBuy(playerUuid, itemId, requestedQuantity, maxUnitPrice)
                if (result.filledQuantity <= 0) {
                    BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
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
                    BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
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
                                BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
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
                                BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
                                    player.sendSystemMessage(
                                        Component.literal(
                                            "[Bazaar] 즉시 구매 수령 기록 확정 중 오류가 발생했습니다. 관리자에게 문의하세요. (#${reservation.settlementId})"
                                        )
                                    )
                                    onComplete()
                                }
                            }
                        } finally {
                            BazaarCoordinator.releaseInFlight(playerUuid)
                        }
                    }
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: IllegalArgumentException) {
                BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
                    player.sendSystemMessage(Component.literal("[Bazaar] 구매 실패: ${BazaarCoordinator.formatSafeOrderError(ex)}"))
                    onComplete()
                }
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Instant buy failed for {} ({})", playerUuid, itemId, ex)
                BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
                    player.sendSystemMessage(Component.literal("[Bazaar] 즉시 구매 처리 중 오류가 발생했습니다."))
                    onComplete()
                }
            } finally {
                if (!handoffToDelivery) {
                    BazaarCoordinator.releaseInFlight(playerUuid)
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
        if (!BazaarCoordinator.requireLivePlayer(player, "즉시 판매")) return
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

        val service = BazaarCoordinator.serviceOrNull()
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
        if (!BazaarCoordinator.acquireInFlightOrNotify(player, "즉시 판매")) return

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
                        BazaarCoordinator.releaseInFlight(playerUuid)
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
                                BazaarSettlementDelivery.deliverReservedInstantSellReturn(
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
                                    onDone = { BazaarCoordinator.releaseInFlight(playerUuid) },
                                    onComplete = onComplete
                                )
                            } else if (result.unfilledQuantity > 0) {
                                SuitCoreRuntime.logger.error(
                                    "CRITICAL: instantSell returned unfilledQuantity={} without returnReservation for {} ({})",
                                    result.unfilledQuantity, playerUuid, itemId
                                )
                                BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
                                    player.sendSystemMessage(
                                        Component.literal("[Bazaar] 미체결 아이템 반환 예약 오류가 발생했습니다. 관리자에게 문의하세요.")
                                    )
                                    onComplete()
                                }
                            } else {
                                BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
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
                            when (val probe = BazaarCoordinator.probeSellErrorOutcome(service, playerUuid, idempotencyKey)) {
                                is BazaarCoordinator.SellErrorProbeOutcome.AlreadyCommitted -> {
                                    val committed = probe.committed
                                    SuitCoreRuntime.logger.warn(
                                        "instantSell threw post-commit exception for {} ({}, key={}); DB commit confirmed (filled={}, earned={}, unfilled={}) — suppressing duplicate refund",
                                        playerUuid, itemId, idempotencyKey, committed.filledQuantity, committed.totalEarned, committed.unfilledQuantity, ex
                                    )
                                    val committedReturn = committed.returnReservation
                                    if (committed.unfilledQuantity > 0 && committedReturn != null) {
                                        handoffToFallback = true
                                        BazaarSettlementDelivery.deliverReservedInstantSellReturn(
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
                                            onDone = { BazaarCoordinator.releaseInFlight(playerUuid) },
                                            onComplete = onComplete
                                        )
                                    } else {
                                        BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
                                            player.sendSystemMessage(
                                                Component.literal(
                                                    "[Bazaar] 즉시 판매가 DB에 정상 반영되었습니다: $itemId ${committed.filledQuantity}개 (+${committed.totalEarned} 코인)"
                                                )
                                            )
                                            onComplete()
                                        }
                                    }
                                }
                                BazaarCoordinator.SellErrorProbeOutcome.ConfirmedRolledBack -> {
                                    SuitCoreRuntime.logger.error(
                                        "Instant sell failed and confirmed rolled back for {} ({}, key={}); safely returning {} items",
                                        playerUuid, itemId, idempotencyKey, requestedQuantity, ex
                                    )
                                    handoffToFallback = true
                                    BazaarSettlementDelivery.deliverOrFallback(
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
                                        onDone = { BazaarCoordinator.releaseInFlight(playerUuid) }
                                    ) { _, remainder, fallbackSaved ->
                                        val suffix = when {
                                            remainder <= 0 -> ""
                                            fallbackSaved -> " (정산함에 ${remainder}개 보관)"
                                            else -> " (경고: 미반환 ${remainder}개 정산함 저장 실패! 관리자에게 문의하세요)"
                                        }
                                        player.sendSystemMessage(
                                            Component.literal("[Bazaar] 판매 실패(${BazaarCoordinator.formatSafeOrderError(ex)}): 아이템을 반환했습니다.$suffix")
                                        )
                                        onComplete()
                                    }
                                }
                                is BazaarCoordinator.SellErrorProbeOutcome.IndeterminateDbUnreachable -> {
                                    // INV-CNC-005 / C-04: Do NOT auto-refund when DB reachability is lost; audit for manual reconciliation.
                                    SuitCoreRuntime.logger.error(
                                        "CRITICAL: instantSell failed with indeterminate commit state (DB unreachable on probe) for {} (itemId={}, qty={}, key={}) — manual audit required; auto-refund suppressed to prevent duplication",
                                        playerUuid, itemId, requestedQuantity, idempotencyKey, probe.probeError
                                    )
                                    BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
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

}
