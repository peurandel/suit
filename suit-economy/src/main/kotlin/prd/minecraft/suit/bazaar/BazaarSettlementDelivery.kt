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
 * 3-step settlement claim and inventory handoff/fallback orchestration delegated by [BazaarCoordinator] (`INV-CNC-003 ~ 005`, `INV-INST-004`).
 */
internal object BazaarSettlementDelivery {
    fun claimSingleSettlement(
        player: ServerPlayer,
        settlementId: Long,
        onComplete: () -> Unit = {}
    ) {
        if (!BazaarCoordinator.requireLivePlayer(player, "정산 수령")) return
        val service = BazaarCoordinator.serviceOrNull() ?: run {
            player.sendSystemMessage(Component.literal("[Bazaar] 데이터베이스가 아직 준비되지 않았습니다."))
            return
        }
        if (!BazaarCoordinator.acquireInFlightOrNotify(player, "정산 수령")) return
        val server = player.level().server
        val playerUuid = player.uuid

        SuitCoreRuntime.ioScope.launch {
            var handoffToItemClaim = false
            try {
                val target = service.getSettlementById(playerUuid, settlementId)
                if (target == null || target.status != SettlementStatus.AVAILABLE) {
                    BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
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
                        BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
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
                            onDone = { BazaarCoordinator.releaseInFlight(playerUuid) },
                            onComplete = onComplete
                        )
                    }
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("claimSingleSettlement failed for {} (settlementId={})", playerUuid, settlementId, ex)
                BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
                    player.sendSystemMessage(Component.literal("[Bazaar] 정산 수령 중 오류가 발생했습니다."))
                    onComplete()
                }
            } finally {
                if (!handoffToItemClaim) {
                    BazaarCoordinator.releaseInFlight(playerUuid)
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
        if (!BazaarCoordinator.requireLivePlayer(player, "정산 수령")) return
        val service = BazaarCoordinator.serviceOrNull() ?: run {
            player.sendSystemMessage(Component.literal("[Bazaar] 데이터베이스가 아직 준비되지 않았습니다."))
            return
        }
        if (!BazaarCoordinator.acquireInFlightOrNotify(player, "정산 일괄 수령")) return
        val server = player.level().server
        val playerUuid = player.uuid

        SuitCoreRuntime.ioScope.launch {
            var handoffToItems = false
            try {
                val (coinCount, totalCoins) = service.claimAllAvailableCoinSettlements(playerUuid)
                val itemSettlements = service.listAvailableSettlementsForOwner(playerUuid)
                    .filter { it.kind == SettlementKind.ITEM }

                if (coinCount == 0 && itemSettlements.isEmpty()) {
                    BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
                        player.sendSystemMessage(Component.literal("[Bazaar] 수령 가능한 정산 내역이 없습니다."))
                        onComplete()
                    }
                    return@launch
                }

                if (itemSettlements.isEmpty()) {
                    BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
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
                    onDone = { BazaarCoordinator.releaseInFlight(playerUuid) },
                    onComplete = onComplete
                )
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("claimAllSettlements failed for {}", playerUuid, ex)
                BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
                    player.sendSystemMessage(Component.literal("[Bazaar] 일괄 수령 중 오류가 발생했습니다."))
                    onComplete()
                }
            } finally {
                if (!handoffToItems) {
                    BazaarCoordinator.releaseInFlight(playerUuid)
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
            BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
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
            BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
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
                    BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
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
                    BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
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
    internal suspend fun deliverReservedInstantSellReturn(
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
                        BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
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
                        BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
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

    internal fun deliverOrFallback(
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
                        BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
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

}
