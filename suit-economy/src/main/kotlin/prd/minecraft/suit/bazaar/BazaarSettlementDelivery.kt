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
import java.util.UUID

/**
 * 3-step settlement claim and inventory handoff/fallback orchestration delegated by [BazaarCoordinator]
 * (`INV-CNC-003 ~ 005`, `INV-INST-004`, `BUG-05`, `OPT-04`).
 */
internal object BazaarSettlementDelivery {
    private const val CLAIM_BATCH_SIZE: Int = 24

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
                        claimReservedItemSettlement(
                            server = server,
                            service = service,
                            player = player,
                            playerUuid = playerUuid,
                            settlementId = settlementId,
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
                BazaarCoordinator.releaseInFlight(playerUuid)
            }
        }
    }

    /**
     * Claims all AVAILABLE settlements for the player: all COIN settlements atomically first, then ITEM
     * settlements via an O(1)-stack iterative batched loop (`BUG-05`, `OPT-04`).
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

                val fullItemIds = HashSet<String>()
                var totalItemsDelivered = 0
                var itemClaimsCompleted = 0
                var itemClaimsSkipped = 0
                var cursor = 0
                var sessionValid = true

                while (cursor < itemSettlements.size && sessionValid && !SuitCoreRuntime.isShuttingDown) {
                    // Collect up to CLAIM_BATCH_SIZE candidate settlements whose item types are not known full.
                    val batchIds = ArrayList<Long>(CLAIM_BATCH_SIZE)
                    val batchItemIds = LinkedHashSet<String>()
                    while (cursor < itemSettlements.size && batchIds.size < CLAIM_BATCH_SIZE) {
                        val rec = itemSettlements[cursor++]
                        val itemId = rec.itemId
                        if (itemId != null && itemId in fullItemIds) {
                            itemClaimsSkipped++
                            continue
                        }
                        batchIds.add(rec.id)
                        if (itemId != null) batchItemIds.add(itemId)
                    }
                    if (batchIds.isEmpty()) break

                    // Pre-check per-item inventory capacity on server thread to avoid reserving items with 0 room (OPT-04).
                    val (capValid, zeroCapItems) = BazaarCoordinator.awaitOnValidatedSession(
                        server = server,
                        playerUuid = playerUuid,
                        expectedPlayer = player,
                        onValidSession = { activePlayer ->
                            if (SuitCoreRuntime.isShuttingDown) {
                                batchItemIds
                            } else {
                                val fullNow = HashSet<String>()
                                for (id in batchItemIds) {
                                    val tmpl = BazaarItemResolver.createTemplateStack(id)
                                    if (tmpl == null || InventoryDelivery.calculateCapacity(activePlayer.inventory, tmpl) <= 0) {
                                        fullNow.add(id)
                                    }
                                }
                                fullNow
                            }
                        },
                        onInvalidSession = { batchItemIds }
                    )
                    if (!capValid || SuitCoreRuntime.isShuttingDown) {
                        sessionValid = false
                        break
                    }
                    fullItemIds.addAll(zeroCapItems)

                    val eligibleIds = ArrayList<Long>(batchIds.size)
                    // Filter out settlements whose itemId just tested at 0 capacity.
                    val byId = HashMap<Long, String?>(batchIds.size)
                    val startIdx = (cursor - batchIds.size - itemClaimsSkipped).coerceAtLeast(0)
                    for (k in startIdx until cursor) {
                        val rec = itemSettlements[k]
                        byId[rec.id] = rec.itemId
                    }
                    for (id in batchIds) {
                        val itemId = byId[id]
                        if (itemId != null && itemId in fullItemIds) {
                            itemClaimsSkipped++
                        } else {
                            eligibleIds.add(id)
                        }
                    }
                    if (eligibleIds.isEmpty()) continue

                    val reservations = try {
                        service.reserveItemSettlementsBatch(playerUuid, eligibleIds)
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (ex: Exception) {
                        SuitCoreRuntime.logger.error("Failed to reserve batch of {} item settlements for {}", eligibleIds.size, playerUuid, ex)
                        continue
                    }
                    if (reservations.isEmpty()) continue

                    // C-01 defense-in-depth: release DELIVERING -> AVAILABLE directly on ioScope during shutdown.
                    if (SuitCoreRuntime.isShuttingDown) {
                        try {
                            service.finishItemDeliveriesBatch(
                                reservations.map { Triple(it.settlementId, it.deliveryToken, 0) }
                            )
                        } catch (ex: CancellationException) {
                            throw ex
                        } catch (ex: Exception) {
                            SuitCoreRuntime.logger.error(
                                "CRITICAL: batch finishItemDeliveriesBatch shutdown release failed for {} ({} rows)",
                                playerUuid, reservations.size, ex
                            )
                        }
                        break
                    }

                    val (stillValid, deliveredCounts) = BazaarCoordinator.awaitOnValidatedSession(
                        server = server,
                        playerUuid = playerUuid,
                        expectedPlayer = player,
                        onValidSession = { activePlayer ->
                            val counts = IntArray(reservations.size)
                            if (!SuitCoreRuntime.isShuttingDown) {
                                val templateCache = HashMap<String, ItemStack?>(4)
                                for (i in reservations.indices) {
                                    val res = reservations[i]
                                    val tmpl = templateCache.getOrPut(res.itemId) {
                                        BazaarItemResolver.createTemplateStack(res.itemId)
                                    }
                                    counts[i] = if (tmpl != null) {
                                        InventoryDelivery.insertUpTo(activePlayer.inventory, tmpl, res.itemAmount).inserted
                                    } else {
                                        0
                                    }
                                }
                            }
                            counts
                        },
                        onInvalidSession = { IntArray(reservations.size) }
                    )

                    val completions = ArrayList<Triple<Long, UUID, Int>>(reservations.size)
                    for (i in reservations.indices) {
                        val res = reservations[i]
                        val delivered = deliveredCounts[i]
                        completions.add(Triple(res.settlementId, res.deliveryToken, delivered))
                        totalItemsDelivered += delivered
                        if (delivered > 0) itemClaimsCompleted++
                        if (delivered < res.itemAmount) {
                            itemClaimsSkipped++
                            fullItemIds.add(res.itemId)
                        }
                    }

                    try {
                        service.finishItemDeliveriesBatch(completions)
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (ex: Exception) {
                        SuitCoreRuntime.logger.error(
                            "CRITICAL: finishItemDeliveriesBatch failed after inserting batch of {} for {}",
                            reservations.size, playerUuid, ex
                        )
                    }

                    if (!stillValid || SuitCoreRuntime.isShuttingDown) {
                        sessionValid = false
                        break
                    }
                }

                if (sessionValid && !SuitCoreRuntime.isShuttingDown) {
                    BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
                        val skippedText = if (itemClaimsSkipped > 0) ", 공간 부족 보류 ${itemClaimsSkipped}건" else ""
                        player.sendSystemMessage(
                            Component.literal(
                                "[Bazaar] 정산 일괄 수령 완료: 코인 ${coinCount}건 (+${totalCoins} 코인), 아이템 ${itemClaimsCompleted}건 (${totalItemsDelivered}개 지급$skippedText)"
                            )
                        )
                        onComplete()
                    }
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("claimAllSettlements failed for {}", playerUuid, ex)
                BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
                    player.sendSystemMessage(Component.literal("[Bazaar] 일괄 수령 중 오류가 발생했습니다."))
                    onComplete()
                }
            } finally {
                BazaarCoordinator.releaseInFlight(playerUuid)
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
            }
            return
        }

        val (_, insertResult) = BazaarCoordinator.awaitOnValidatedSession(
            server = server,
            playerUuid = playerUuid,
            expectedPlayer = player,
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
        )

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
        }
    }

    /**
     * Delivers unfilled items from an atomic `INSTANT_SELL_RETURN` `DELIVERING` reservation (`C-04`, `C-01`, `BUG-05`).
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
            }
            return
        }

        val (stillSameSession, insertResult) = BazaarCoordinator.awaitOnValidatedSession(
            server = server,
            playerUuid = playerUuid,
            expectedPlayer = player,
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
        )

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
        }
    }

    internal suspend fun deliverOrFallback(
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
        // C-01 / C-04 defense-in-depth: during shutdown, persist fallback settlement directly on ioScope without server.execute bounce.
        if (SuitCoreRuntime.isShuttingDown) {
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
            }
            return
        }

        val (stillSameSession, insertResult) = BazaarCoordinator.awaitOnValidatedSession(
            server = server,
            playerUuid = playerUuid,
            expectedPlayer = player,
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
        )

        if (insertResult.remainder > 0) {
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
                throw ex
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error(
                    "CRITICAL: failed to persist fallback settlement for {} (itemId={}, qty={}, reason={}, orderId={}, tradeId={})",
                    playerUuid, itemId, insertResult.remainder, fallbackReason, orderId, tradeId, ex
                )
                false
            }
            if (stillSameSession) {
                BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
                    onValidatedServerResult(insertResult.inserted, insertResult.remainder, saved)
                }
            }
        } else if (stillSameSession) {
            BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
                onValidatedServerResult(insertResult.inserted, 0, true)
            }
        }
    }
}
