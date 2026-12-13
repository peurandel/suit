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
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 3-step settlement claim and inventory handoff/fallback orchestration
 * (`INV-CNC-003 ~ 005`, `INV-INST-004`, `BUG-05`, `OPT-04`).
 */
internal object BazaarSettlementDelivery {
    internal const val CLAIM_BATCH_SIZE: Int = 24

    internal data class BatchDeliveryAuditEntry(
        val settlementId: Long,
        val deliveryToken: UUID,
        val itemId: String,
        val deliveredQuantity: Int,
        val reservedQuantity: Int
    )

    internal data class BatchClaimSummary(
        val totalItemsDelivered: Int,
        val itemClaimsCompleted: Int,
        val itemClaimsSkipped: Int,
        val sessionValid: Boolean,
        val dbConfirmFailed: Boolean,
        val failedAuditEntries: List<BatchDeliveryAuditEntry>,
        val reserveFailed: Boolean = false,
        val reserveFailureReason: String? = null
    )

    internal fun formatBatchAuditDetails(entries: List<BatchDeliveryAuditEntry>): String =
        entries.joinToString(", ") { e ->
            "#${e.settlementId}(token=${e.deliveryToken}, item=${e.itemId}, delivered=${e.deliveredQuantity}/${e.reservedQuantity})"
        }

    internal fun formatClaimAllOutcomeMessage(
        coinCount: Int,
        totalCoins: Long,
        summary: BatchClaimSummary
    ): String {
        if (summary.dbConfirmFailed) {
            val idsText = summary.failedAuditEntries.joinToString(", ") { "#${it.settlementId}" }
            return "[Bazaar] 정산 일괄 수령 확정 기록 중 오류가 발생하여 중단되었습니다. 관리자에게 문의하세요. (확인 필요 정산: $idsText)"
        }
        if (summary.reserveFailed) {
            val reason = summary.reserveFailureReason ?: "예약 처리 중 일시적인 DB 오류가 발생했습니다."
            val coinPrefix = if (coinCount > 0) "코인 ${coinCount}건(+${totalCoins} 코인) 수령 후 " else ""
            return "[Bazaar] ${coinPrefix}아이템 정산 일괄 수령이 중단되었습니다: $reason"
        }
        val skippedText = if (summary.itemClaimsSkipped > 0) ", 공간 부족 보류 ${summary.itemClaimsSkipped}건" else ""
        return "[Bazaar] 정산 일괄 수령 완료: 코인 ${coinCount}건 (+${totalCoins} 코인), 아이템 ${summary.itemClaimsCompleted}건 (${summary.totalItemsDelivered}개 지급$skippedText)"
    }

    internal suspend fun executeItemClaimBatches(
        playerUuid: UUID,
        itemSettlements: List<BazaarSettlementRecord>,
        isShuttingDown: () -> Boolean,
        checkZeroCapacityItems: suspend (Set<String>) -> Pair<Boolean, Set<String>>,
        reserveBatch: suspend (List<Long>) -> List<ItemReservation>,
        insertBatch: suspend (List<ItemReservation>) -> Pair<Boolean, IntArray>,
        finishBatch: suspend (List<Triple<Long, UUID, Int>>) -> Unit,
        onBatchConfirmError: (List<BatchDeliveryAuditEntry>, Exception) -> Unit = { entries, ex ->
            SuitCoreRuntime.logger.error(
                "CRITICAL: finishItemDeliveriesBatch failed after inserting batch of {} for {} — manual audit required; entries=[{}]",
                entries.size, playerUuid, formatBatchAuditDetails(entries), ex
            )
        }
    ): BatchClaimSummary {
        val fullItemIds = HashSet<String>()
        var totalItemsDelivered = 0
        var itemClaimsCompleted = 0
        var itemClaimsSkipped = 0
        var cursor = 0
        var sessionValid = true
        var dbConfirmFailed = false
        var failedAuditEntries: List<BatchDeliveryAuditEntry> = emptyList()
        var reserveFailed = false
        var reserveFailureReason: String? = null

        while (cursor < itemSettlements.size && sessionValid && !isShuttingDown()) {
            // Collect up to CLAIM_BATCH_SIZE candidate settlements whose item types are not known full.
            val batchRecords = ArrayList<BazaarSettlementRecord>(CLAIM_BATCH_SIZE)
            val batchItemIds = LinkedHashSet<String>()
            while (cursor < itemSettlements.size && batchRecords.size < CLAIM_BATCH_SIZE) {
                val rec = itemSettlements[cursor++]
                val itemId = rec.itemId
                if (itemId != null && itemId in fullItemIds) {
                    itemClaimsSkipped++
                    continue
                }
                batchRecords.add(rec)
                if (itemId != null) batchItemIds.add(itemId)
            }
            if (batchRecords.isEmpty()) break

            // Pre-check per-item inventory capacity on server thread to avoid reserving items with 0 room (OPT-04).
            val (capValid, zeroCapItems) = checkZeroCapacityItems(batchItemIds)
            if (!capValid || isShuttingDown()) {
                sessionValid = false
                break
            }
            fullItemIds.addAll(zeroCapItems)

            val eligibleIds = ArrayList<Long>(batchRecords.size)
            for (rec in batchRecords) {
                val itemId = rec.itemId
                if (itemId != null && itemId in fullItemIds) {
                    itemClaimsSkipped++
                } else {
                    eligibleIds.add(rec.id)
                }
            }
            if (eligibleIds.isEmpty()) continue

            val reservations = try {
                reserveBatch(eligibleIds)
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: IllegalStateException) {
                reserveFailed = true
                reserveFailureReason = ex.message
                break
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to reserve batch of {} item settlements for {}", eligibleIds.size, playerUuid, ex)
                reserveFailed = true
                reserveFailureReason = "정산 예약 중 일시적인 오류가 발생했습니다."
                break
            }
            if (reservations.isEmpty()) continue

            // C-01 defense-in-depth: release DELIVERING -> AVAILABLE directly on ioScope during shutdown.
            if (isShuttingDown()) {
                val shutdownEntries = reservations.map {
                    BatchDeliveryAuditEntry(it.settlementId, it.deliveryToken, it.itemId, 0, it.itemAmount)
                }
                try {
                    finishBatch(reservations.map { Triple(it.settlementId, it.deliveryToken, 0) })
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    SuitCoreRuntime.logger.error(
                        "CRITICAL: batch finishItemDeliveriesBatch shutdown release failed for {} ({} rows); entries=[{}]",
                        playerUuid, reservations.size, formatBatchAuditDetails(shutdownEntries), ex
                    )
                }
                break
            }

            val (stillValid, deliveredCounts) = insertBatch(reservations)

            val completions = ArrayList<Triple<Long, UUID, Int>>(reservations.size)
            val batchAuditEntries = ArrayList<BatchDeliveryAuditEntry>(reservations.size)
            for (i in reservations.indices) {
                val res = reservations[i]
                val delivered = deliveredCounts[i]
                completions.add(Triple(res.settlementId, res.deliveryToken, delivered))
                batchAuditEntries.add(
                    BatchDeliveryAuditEntry(
                        settlementId = res.settlementId,
                        deliveryToken = res.deliveryToken,
                        itemId = res.itemId,
                        deliveredQuantity = delivered,
                        reservedQuantity = res.itemAmount
                    )
                )
                totalItemsDelivered += delivered
                if (delivered > 0) itemClaimsCompleted++
                if (delivered < res.itemAmount) {
                    itemClaimsSkipped++
                    fullItemIds.add(res.itemId)
                }
            }

            try {
                finishBatch(completions)
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                onBatchConfirmError(batchAuditEntries, ex)
                dbConfirmFailed = true
                failedAuditEntries = batchAuditEntries
                if (!stillValid) {
                    sessionValid = false
                }
                break
            }

            if (!stillValid || isShuttingDown()) {
                sessionValid = false
                break
            }
        }

        return BatchClaimSummary(
            totalItemsDelivered = totalItemsDelivered,
            itemClaimsCompleted = itemClaimsCompleted,
            itemClaimsSkipped = itemClaimsSkipped,
            sessionValid = sessionValid,
            dbConfirmFailed = dbConfirmFailed,
            failedAuditEntries = failedAuditEntries,
            reserveFailed = reserveFailed,
            reserveFailureReason = reserveFailureReason
        )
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
        deliverReservedSettlement(
            server = server,
            service = service,
            player = player,
            playerUuid = playerUuid,
            reservation = reservation,
            templateProvider = { template },
            onlyNotifyIfSameSession = true,
            errorPrefix = "미체결 반환 정산 확정 중 오류가 발생했습니다.",
            logLabel = "instantSell return finishItemDelivery",
            onComplete = onComplete
        ) { insertResult, completion ->
            val remainderMsg = when {
                insertResult.remainder <= 0 -> ""
                completion != null -> " (인벤토리 부족분 ${insertResult.remainder}개는 정산함으로 안전 보관됨)"
                else -> " (경고: 정산 확정 기록 확인 필요 #${reservation.settlementId})"
            }
            if (filledQuantity > 0) {
                "[Bazaar] 즉시 판매 완료: $itemId ${filledQuantity}개 판매 (+${totalEarned} 코인), 미체결 ${insertResult.inserted}개 반환$remainderMsg"
            } else {
                val priceHint = minUnitPrice?.let { " (최소 허용 단가: $it 코인)" } ?: ""
                "[Bazaar] 즉시 판매 가능한 매수 주문이 없어 ${insertResult.inserted}개를 반환했습니다.$priceHint$remainderMsg"
            }
        }
    }

    internal suspend fun deliverReservedSettlement(
        server: MinecraftServer,
        service: BazaarService,
        player: ServerPlayer,
        playerUuid: UUID,
        reservation: ItemReservation,
        templateProvider: () -> ItemStack?,
        onlyNotifyIfSameSession: Boolean,
        errorPrefix: String,
        logLabel: String,
        onComplete: () -> Unit,
        formatMessage: (DeliveryInsertResult, DeliveryCompletionResult?) -> String
    ) {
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
                    "CRITICAL: {} shutdown release failed (settlementId={}, token={}) for {}",
                    logLabel, reservation.settlementId, reservation.deliveryToken, playerUuid, ex
                )
            }
            return
        }

        val (stillSameSession, insertResult) = BazaarCoordinator.awaitOnValidatedSession(
            server = server,
            playerUuid = playerUuid,
            expectedPlayer = player,
            onValidSession = { activePlayer ->
                val template = if (SuitCoreRuntime.isShuttingDown) null else templateProvider()
                if (template != null) {
                    InventoryDelivery.insertUpTo(activePlayer.inventory, template, reservation.itemAmount)
                } else {
                    DeliveryInsertResult(reservation.itemAmount, 0, reservation.itemAmount)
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
            if (!onlyNotifyIfSameSession || stillSameSession) {
                BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
                    player.sendSystemMessage(Component.literal(formatMessage(insertResult, completion)))
                    onComplete()
                }
            }
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            SuitCoreRuntime.logger.error(
                "CRITICAL: {} failed after inserting {} of {} (settlementId={}, token={}) for {}",
                logLabel, insertResult.inserted, reservation.itemAmount, reservation.settlementId, reservation.deliveryToken, playerUuid, ex
            )
            if (!onlyNotifyIfSameSession || stillSameSession) {
                BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
                    player.sendSystemMessage(
                        Component.literal("[Bazaar] $errorPrefix 관리자에게 문의하세요. (#${reservation.settlementId})")
                    )
                    onComplete()
                }
            }
        }
    }

    internal suspend fun handleSellCommitException(
        server: MinecraftServer,
        service: BazaarService,
        player: ServerPlayer,
        playerUuid: UUID,
        itemId: String,
        template: ItemStack,
        quantity: Int,
        idempotencyKey: UUID,
        fallbackReason: SettlementReason,
        opName: String,
        failurePrefix: String,
        indeterminateMessage: String,
        ex: Exception,
        onComplete: () -> Unit,
        onAlreadyCommitted: suspend (CommittedSellOperation) -> Unit
    ) {
        when (val probe = BazaarCoordinator.probeSellErrorOutcome(service, playerUuid, idempotencyKey)) {
            is BazaarCoordinator.SellErrorProbeOutcome.AlreadyCommitted -> onAlreadyCommitted(probe.committed)
            BazaarCoordinator.SellErrorProbeOutcome.ConfirmedRolledBack -> {
                SuitCoreRuntime.logger.error(
                    "{} failed and confirmed rolled back for {} ({}, key={}); safely returning {} items",
                    opName, playerUuid, itemId, idempotencyKey, quantity, ex
                )
                deliverOrFallback(
                    server = server,
                    service = service,
                    player = player,
                    playerUuid = playerUuid,
                    itemId = itemId,
                    template = template,
                    quantity = quantity,
                    fallbackReason = fallbackReason,
                    orderId = null,
                    tradeId = null
                ) { _, remainder, fallbackSaved ->
                    val suffix = when {
                        remainder <= 0 -> ""
                        fallbackSaved -> " (정산함에 ${remainder}개 보관)"
                        else -> " (경고: 미반환 ${remainder}개 정산함 저장 실패! 관리자에게 문의하세요)"
                    }
                    player.sendSystemMessage(
                        Component.literal(
                            "[Bazaar] $failurePrefix(${BazaarCoordinator.formatSafeOrderError(ex)}): 아이템을 반환했습니다.$suffix"
                        )
                    )
                    onComplete()
                }
            }
            is BazaarCoordinator.SellErrorProbeOutcome.IndeterminateDbUnreachable -> {
                SuitCoreRuntime.logger.error(
                    "CRITICAL: {} failed with indeterminate commit state (DB unreachable on probe) for {} (itemId={}, qty={}, key={}) — manual audit required; auto-refund suppressed to prevent duplication",
                    opName, playerUuid, itemId, quantity, idempotencyKey, probe.probeError
                )
                BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
                    player.sendSystemMessage(
                        Component.literal(
                            "[Bazaar] $indeterminateMessage (추적키: ${idempotencyKey.toString().take(8)})"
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

fun BazaarCoordinator.claimSingleSettlement(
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
        } catch (ex: IllegalStateException) {
            runOnValidatedPlayer(server, playerUuid, player) {
                player.sendSystemMessage(Component.literal("[Bazaar] ${ex.message ?: "정산 수령이 일시적으로 제한되었습니다."}"))
                onComplete()
            }
        } catch (ex: Exception) {
            SuitCoreRuntime.logger.error("claimSingleSettlement failed for {} (settlementId={})", playerUuid, settlementId, ex)
            runOnValidatedPlayer(server, playerUuid, player) {
                player.sendSystemMessage(Component.literal("[Bazaar] 정산 수령 중 오류가 발생했습니다."))
                onComplete()
            }
        } finally {
            releaseInFlight(playerUuid)
        }
    }
}

/**
 * Claims all AVAILABLE settlements for the player: all COIN settlements atomically first, then ITEM
 * settlements via an O(1)-stack iterative batched loop (`BUG-05`, `OPT-04`).
 */
fun BazaarCoordinator.claimAllSettlements(
    player: ServerPlayer,
    onComplete: () -> Unit = {}
) {
    if (!requireLivePlayer(player, "정산 수령")) {
        onComplete()
        return
    }
    val service = serviceOrNull() ?: run {
        player.sendSystemMessage(Component.literal("[Bazaar] 데이터베이스가 아직 준비되지 않았습니다."))
        onComplete()
        return
    }
    if (!acquireInFlightOrNotify(player, "정산 일괄 수령")) {
        onComplete()
        return
    }
    val server = player.level().server
    val playerUuid = player.uuid

    SuitCoreRuntime.ioScope.launch {
        val completed = AtomicBoolean(false)
        fun completeOnce() {
            if (completed.compareAndSet(false, true)) {
                onComplete()
            }
        }
        fun notifyAndComplete(msg: String?) {
            if (msg == null) {
                if (completed.compareAndSet(false, true)) {
                    runCatching { server.execute { onComplete() } }
                }
                return
            }
            ServerSessionGuard.runWithSessionCheck(
                runtime = ServerSessionGuard.minecraftRuntime(server),
                playerUuid = playerUuid,
                expectedSession = player,
                onValidSession = { active -> active.sendSystemMessage(Component.literal(msg)) },
                onInvalidSession = {}
            ) { _, _ ->
                completeOnce()
            }
        }
        try {
            val (coinCount, totalCoins) = service.claimAllAvailableCoinSettlements(playerUuid)
            val itemSettlements = service.listAvailableSettlementsForOwner(playerUuid, kindFilter = SettlementKind.ITEM)

            if (coinCount == 0 && itemSettlements.isEmpty()) {
                notifyAndComplete("[Bazaar] 수령 가능한 정산 내역이 없습니다.")
                return@launch
            }

            if (itemSettlements.isEmpty()) {
                notifyAndComplete("[Bazaar] 정산 일괄 수령 완료: 코인 ${coinCount}건 (+${totalCoins} 코인)")
                return@launch
            }

            val summary = BazaarSettlementDelivery.executeItemClaimBatches(
                playerUuid = playerUuid,
                itemSettlements = itemSettlements,
                isShuttingDown = { SuitCoreRuntime.isShuttingDown },
                checkZeroCapacityItems = { batchItemIds ->
                    awaitOnValidatedSession(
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
                },
                reserveBatch = { eligibleIds -> service.reserveItemSettlementsBatch(playerUuid, eligibleIds) },
                insertBatch = { reservations ->
                    awaitOnValidatedSession(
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
                },
                finishBatch = { completions -> service.finishItemDeliveriesBatch(completions) }
            )

            if (summary.sessionValid && !SuitCoreRuntime.isShuttingDown) {
                notifyAndComplete(BazaarSettlementDelivery.formatClaimAllOutcomeMessage(coinCount, totalCoins, summary))
            } else {
                notifyAndComplete(null)
            }
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: IllegalStateException) {
            notifyAndComplete("[Bazaar] ${ex.message ?: "일괄 수령이 일시적으로 제한되었습니다."}")
        } catch (ex: Exception) {
            SuitCoreRuntime.logger.error("claimAllSettlements failed for {}", playerUuid, ex)
            notifyAndComplete("[Bazaar] 일괄 수령 중 오류가 발생했습니다.")
        } finally {
            releaseInFlight(playerUuid)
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

    BazaarSettlementDelivery.deliverReservedSettlement(
        server = server,
        service = service,
        player = player,
        playerUuid = playerUuid,
        reservation = reservation,
        templateProvider = { BazaarItemResolver.createTemplateStack(reservation.itemId) },
        onlyNotifyIfSameSession = false,
        errorPrefix = "정산 확정 기록 중 오류가 발생했습니다.",
        logLabel = "finishItemDelivery",
        onComplete = onComplete
    ) { insertResult, completion ->
        when {
            insertResult.inserted == 0 ->
                "[Bazaar] 인벤토리 공간이 없어 정산 #$settlementId 수령을 보류했습니다."
            insertResult.remainder > 0 ->
                "[Bazaar] 정산 #$settlementId 부분 수령: ${reservation.itemId} ${insertResult.inserted}개 지급 (잔여 ${insertResult.remainder}개는 정산 #${completion?.remainderSettlementId ?: "-"}으로 보존)"
            else ->
                "[Bazaar] 정산 #$settlementId 수령 완료: ${reservation.itemId} ${insertResult.inserted}개"
        }
    }
}
