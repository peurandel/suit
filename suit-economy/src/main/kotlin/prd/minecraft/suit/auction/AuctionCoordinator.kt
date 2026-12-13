package prd.minecraft.suit.auction

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import net.minecraft.ChatFormatting
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.network.chat.Component
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.InteractionHand
import net.minecraft.world.item.ItemStack
import prd.minecraft.suit.bazaar.BazaarCoordinator
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.gui.SuitGuiApi
import prd.minecraft.suit.core.inventory.InventoryDelivery
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.thread.ServerSessionGuard
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Coordinates Non-Fungible Auction House flows between Minecraft's server thread and [SuitCoreRuntime.ioScope]
 * (`INV-THR-001 ~ 003`, `INV-AUC-001 ~ 003`, `INV-CNC-003 ~ 005`).
 */
object AuctionCoordinator {
    private val inFlightPlayers = ConcurrentHashMap.newKeySet<UUID>()

    fun isPlayerInFlight(playerUuid: UUID): Boolean = inFlightPlayers.contains(playerUuid)

    fun tryAcquireInFlight(playerUuid: UUID): Boolean = inFlightPlayers.add(playerUuid)

    fun releaseInFlight(playerUuid: UUID) {
        inFlightPlayers.remove(playerUuid)
    }

    fun clearInFlightForShutdown() {
        inFlightPlayers.clear()
    }

    internal sealed interface ListErrorProbeOutcome {
        data class AlreadyCommitted(val committed: AuctionListingRecord) : ListErrorProbeOutcome
        data object ConfirmedRolledBack : ListErrorProbeOutcome
        data class IndeterminateDbUnreachable(val error: Exception) : ListErrorProbeOutcome
    }

    internal suspend fun probeListErrorOutcome(
        service: AuctionService,
        sellerUuid: UUID,
        idempotencyKey: UUID
    ): ListErrorProbeOutcome = try {
        val committed = service.findByIdempotencyKey(sellerUuid, idempotencyKey)
        if (committed != null) ListErrorProbeOutcome.AlreadyCommitted(committed)
        else ListErrorProbeOutcome.ConfirmedRolledBack
    } catch (ce: CancellationException) {
        throw ce
    } catch (ex: Exception) {
        ListErrorProbeOutcome.IndeterminateDbUnreachable(ex)
    }

    fun serviceOrNull(): AuctionService? {
        val handle = DatabaseManager.handleOrNull() ?: return null
        return AuctionService(handle)
    }

    fun submitListingFromMainHand(
        player: ServerPlayer,
        expectedItemSnapshot: ItemStack,
        mode: AuctionListingMode,
        startingPrice: Long,
        binPrice: Long?,
        duration: AuctionDurationBucket,
        requestShowroom: Boolean,
        onComplete: () -> Unit = {}
    ) {
        if (SuitCoreRuntime.isShuttingDown || !ServerSessionGuard.isLivePlayer(player)) {
            player.sendSystemMessage(Component.literal("[Auction] 현재 경매를 등록할 수 없는 상태입니다.").withStyle(ChatFormatting.RED))
            return
        }
        if (SuitGuiApi.reevaluateContainerAccess(player) != SuitGuiApi.ZoneContainerAccessState.ALLOW_FULL) {
            player.sendSystemMessage(Component.literal("[Auction] 현재 보안 구역 상태에서는 경매를 등록할 수 없습니다.").withStyle(ChatFormatting.RED))
            return
        }
        val hand = player.mainHandItem
        if (hand.isEmpty ||
            !ItemStack.isSameItemSameComponents(hand, expectedItemSnapshot) ||
            hand.count != expectedItemSnapshot.count
        ) {
            player.sendSystemMessage(Component.literal("[Auction] 오른손에 들고 있던 등록 대상 아이템이 변경되었습니다.").withStyle(ChatFormatting.RED))
            return
        }
        val service = serviceOrNull() ?: run {
            player.sendSystemMessage(Component.literal("[Auction] 데이터베이스가 아직 준비되지 않았습니다.").withStyle(ChatFormatting.RED))
            return
        }
        if (!tryAcquireInFlight(player.uuid)) {
            player.sendSystemMessage(Component.literal("[Auction] 이전 경매 요청을 처리 중입니다. 잠시 후 다시 시도하세요.").withStyle(ChatFormatting.YELLOW))
            return
        }

        val capturedCopy = hand.copy()
        val itemId = BuiltInRegistries.ITEM.getKey(capturedCopy.item).toString().lowercase()
        val lookup = player.level().registryAccess()
        val server = player.level().server
        val playerUuid = player.uuid
        val bazaarService = BazaarCoordinator.serviceOrNull()

        SuitCoreRuntime.ioScope.launch {
            try {
                val isActiveBazaar = try {
                    bazaarService?.let {
                        val dbHandle = DatabaseManager.handleOrNull()
                        dbHandle?.readOnlyJdbc { conn ->
                            conn.prepareStatement("SELECT active FROM bazaar_items WHERE item_id = ?").use { st ->
                                st.setString(1, itemId)
                                st.executeQuery().use { rs -> rs.next() && rs.getBoolean("active") }
                            }
                        } ?: false
                    } ?: false
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    false
                }

                val (verdict, payloadBytes) = AuctionEligibilityGuard.evaluateItemStack(
                    stack = capturedCopy,
                    lookup = lookup,
                    isActiveBazaarItem = isActiveBazaar
                )
                if (!verdict.allowed || payloadBytes == null) {
                    notifyPlayer(server, playerUuid, player, "[Auction] 등록 거부: ${verdict.rejectReason}", ChatFormatting.RED) {
                        onComplete()
                    }
                    return@launch
                }

                try {
                    service.enforceTradingAllowed(playerUuid)
                } catch (ex: IllegalStateException) {
                    notifyPlayer(
                        server,
                        playerUuid,
                        player,
                        "[Auction] ${ex.message ?: "경매 거래가 일시적으로 제한되었습니다."}",
                        ChatFormatting.RED
                    ) { onComplete() }
                    return@launch
                }

                // Atomically verify & take held item on server thread before PostgreSQL commit.
                val (sessionOk, tookItem) = awaitOnValidatedSession(
                    server = server,
                    playerUuid = playerUuid,
                    expectedPlayer = player,
                    onValidSession = { live ->
                        if (SuitCoreRuntime.isShuttingDown ||
                            SuitGuiApi.reevaluateContainerAccess(live) != SuitGuiApi.ZoneContainerAccessState.ALLOW_FULL
                        ) {
                            live.sendSystemMessage(Component.literal("[Auction] 현재 보안 상태에서 등록할 수 없습니다.").withStyle(ChatFormatting.RED))
                            false
                        } else {
                            val liveHand = live.mainHandItem
                            if (liveHand.isEmpty ||
                                !ItemStack.isSameItemSameComponents(liveHand, capturedCopy) ||
                                liveHand.count != capturedCopy.count
                            ) {
                                live.sendSystemMessage(Component.literal("[Auction] 등록 중 손에 든 아이템이 변경되어 취소되었습니다.").withStyle(ChatFormatting.RED))
                                false
                            } else {
                                live.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY)
                                live.inventory.setChanged()
                                live.inventoryMenu.broadcastChanges()
                                true
                            }
                        }
                    },
                    onInvalidSession = { false }
                )
                if (!sessionOk || !tookItem) {
                    notifyPlayer(server, playerUuid, player, null, ChatFormatting.GRAY) { onComplete() }
                    return@launch
                }

                val idempotencyKey = UUID.randomUUID()
                val req = AuctionListRequest(
                    sellerUuid = playerUuid,
                    idempotencyKey = idempotencyKey,
                    category = verdict.category,
                    listingMode = mode,
                    itemId = itemId,
                    itemCount = capturedCopy.count,
                    itemDisplayName = verdict.displayName,
                    itemPayloadBytes = payloadBytes,
                    specSummaryJson = verdict.specSummaryJson,
                    suitLoadoutCode = verdict.suitLoadoutCode,
                    cosmeticHintJson = verdict.cosmeticHintJson,
                    startingPrice = startingPrice,
                    binPrice = binPrice,
                    duration = duration,
                    requestShowroom = requestShowroom
                )

                val result = try {
                    service.listItem(req)
                } catch (ce: CancellationException) {
                    SuitCoreRuntime.logger.warn(
                        "Auction listItem cancelled during shutdown for {} (idempotencyKey={}); skipping auto-return to prevent duplication",
                        playerUuid, idempotencyKey
                    )
                    throw ce
                } catch (ex: Exception) {
                    when (val probe = probeListErrorOutcome(service, playerUuid, idempotencyKey)) {
                        is ListErrorProbeOutcome.AlreadyCommitted -> {
                            notifyPlayer(
                                server, playerUuid, player,
                                "[Auction] 경매 #${probe.committed.listingId} 이(가) 정상 등록 확인되었습니다.",
                                ChatFormatting.GREEN
                            ) { onComplete() }
                        }
                        ListErrorProbeOutcome.ConfirmedRolledBack -> {
                            returnEscrowedStackSafely(server, service, req, player, playerUuid, capturedCopy, "DB 오류로 롤백되어 아이템을 반환했습니다.") {
                                onComplete()
                            }
                        }
                        is ListErrorProbeOutcome.IndeterminateDbUnreachable -> {
                            SuitCoreRuntime.logger.error(
                                "CRITICAL: Indeterminate auction listItem error for {} (key={}); withholding auto-return",
                                playerUuid, idempotencyKey, probe.error
                            )
                            notifyPlayer(
                                server, playerUuid, player,
                                "[Auction] DB 연결 불안정으로 등록 결과를 확인할 수 없습니다. 중복 방지를 위해 자동 반환을 보류했으니 관리자에게 key=$idempotencyKey 를 문의하세요.",
                                ChatFormatting.RED
                            ) { onComplete() }
                        }
                    }
                    return@launch
                }

                if (result.success && result.data != null) {
                    notifyPlayer(
                        server, playerUuid, player,
                        "[Auction] ${result.message}",
                        ChatFormatting.GREEN
                    ) { onComplete() }
                } else {
                    returnEscrowedStackSafely(server, service, req, player, playerUuid, capturedCopy, result.message) {
                        onComplete()
                    }
                }
            } finally {
                releaseInFlight(playerUuid)
            }
        }
    }

    private suspend fun returnEscrowedStackSafely(
        server: MinecraftServer,
        service: AuctionService,
        request: AuctionListRequest,
        player: ServerPlayer,
        playerUuid: UUID,
        stackCopy: ItemStack,
        reason: String,
        onDone: () -> Unit
    ) {
        val (valid, insertedAll) = awaitOnValidatedSession(
            server = server,
            playerUuid = playerUuid,
            expectedPlayer = player,
            onValidSession = { live ->
                if (!InventoryDelivery.canFitAll(live.inventory, stackCopy, stackCopy.count)) {
                    false
                } else {
                    val res = InventoryDelivery.insertUpTo(live.inventory, stackCopy, stackCopy.count)
                    live.inventoryMenu.broadcastChanges()
                    if (res.remainder == 0) {
                        live.sendSystemMessage(
                            Component.literal("[Auction] 등록 실패($reason) — 아이템을 인벤토리로 반환했습니다.")
                                .withStyle(ChatFormatting.YELLOW)
                        )
                        onDone()
                        true
                    } else {
                        false
                    }
                }
            },
            onInvalidSession = { false }
        )
        if (!valid || !insertedAll) {
            val fallbackDeliveryId = try {
                service.persistFallbackCancelReturn(request, UUID.randomUUID())
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error(
                    "CRITICAL: Failed to return OR persist fallback auction listing item (player={}, item={}, validSession={}, insertedAll={}, reason={})",
                    playerUuid, BuiltInRegistries.ITEM.getKey(stackCopy.item), valid, insertedAll, reason, ex
                )
                null
            }
            if (fallbackDeliveryId != null) {
                SuitCoreRuntime.logger.warn(
                    "Persisted fallback auction delivery #{} for {} after listing failure ({})",
                    fallbackDeliveryId, playerUuid, reason
                )
                if (valid) {
                    notifyPlayer(
                        server,
                        playerUuid,
                        player,
                        "[Auction] 등록 실패($reason) — 인벤토리가 가득 차 '/claim' 정산함(#$fallbackDeliveryId)으로 안전 보관했습니다.",
                        ChatFormatting.YELLOW
                    ) { onDone() }
                } else {
                    runCatching { server.execute { onDone() } }
                }
            } else {
                if (valid) {
                    notifyPlayer(
                        server,
                        playerUuid,
                        player,
                        "[Auction] 등록 실패($reason) 중 인벤토리 반환에 실패했습니다. 관리자에게 문의하세요.",
                        ChatFormatting.RED
                    ) { onDone() }
                } else {
                    runCatching { server.execute { onDone() } }
                }
            }
        }
    }

    fun placeBid(player: ServerPlayer, listingId: Long, bidAmount: Long, onComplete: () -> Unit = {}) {
        if (SuitCoreRuntime.isShuttingDown || !ServerSessionGuard.isLivePlayer(player)) return
        val service = serviceOrNull() ?: return
        if (!tryAcquireInFlight(player.uuid)) {
            player.sendSystemMessage(Component.literal("[Auction] 이전 경매 요청을 처리 중입니다.").withStyle(ChatFormatting.YELLOW))
            return
        }
        val server = player.level().server
        val playerUuid = player.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val res = service.placeBid(listingId, playerUuid, bidAmount)
                notifyPlayer(
                    server, playerUuid, player,
                    "[Auction] ${res.message}",
                    if (res.success) ChatFormatting.GREEN else ChatFormatting.RED
                ) { onComplete() }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Auction placeBid failed ({}, listing={})", playerUuid, listingId, ex)
                notifyPlayer(server, playerUuid, player, "[Auction] 입찰 처리 중 오류가 발생했습니다.", ChatFormatting.RED) { onComplete() }
            } finally {
                releaseInFlight(playerUuid)
            }
        }
    }

    fun buyNow(player: ServerPlayer, listingId: Long, onComplete: () -> Unit = {}) {
        if (SuitCoreRuntime.isShuttingDown || !ServerSessionGuard.isLivePlayer(player)) return
        val service = serviceOrNull() ?: return
        if (!tryAcquireInFlight(player.uuid)) {
            player.sendSystemMessage(Component.literal("[Auction] 이전 경매 요청을 처리 중입니다.").withStyle(ChatFormatting.YELLOW))
            return
        }
        val server = player.level().server
        val playerUuid = player.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val res = service.buyNow(listingId, playerUuid)
                notifyPlayer(
                    server, playerUuid, player,
                    "[Auction] ${res.message}",
                    if (res.success) ChatFormatting.GREEN else ChatFormatting.RED
                ) { onComplete() }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Auction buyNow failed ({}, listing={})", playerUuid, listingId, ex)
                notifyPlayer(server, playerUuid, player, "[Auction] 즉시구매 처리 중 오류가 발생했습니다.", ChatFormatting.RED) { onComplete() }
            } finally {
                releaseInFlight(playerUuid)
            }
        }
    }

    fun cancelListing(player: ServerPlayer, listingId: Long, onComplete: () -> Unit = {}) {
        if (SuitCoreRuntime.isShuttingDown || !ServerSessionGuard.isLivePlayer(player)) return
        val service = serviceOrNull() ?: return
        if (!tryAcquireInFlight(player.uuid)) {
            player.sendSystemMessage(Component.literal("[Auction] 이전 경매 요청을 처리 중입니다.").withStyle(ChatFormatting.YELLOW))
            return
        }
        val server = player.level().server
        val playerUuid = player.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val res = service.cancelListing(listingId, playerUuid)
                notifyPlayer(
                    server, playerUuid, player,
                    "[Auction] ${res.message}",
                    if (res.success) ChatFormatting.YELLOW else ChatFormatting.RED
                ) { onComplete() }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Auction cancelListing failed ({}, listing={})", playerUuid, listingId, ex)
                notifyPlayer(server, playerUuid, player, "[Auction] 경매 취소 처리 중 오류가 발생했습니다.", ChatFormatting.RED) { onComplete() }
            } finally {
                releaseInFlight(playerUuid)
            }
        }
    }

    fun claimAllAuctionDeliveries(player: ServerPlayer, onComplete: () -> Unit = {}) {
        if (SuitCoreRuntime.isShuttingDown || !ServerSessionGuard.isLivePlayer(player)) {
            onComplete()
            return
        }
        val service = serviceOrNull() ?: run {
            player.sendSystemMessage(Component.literal("[Auction] 데이터베이스가 아직 준비되지 않았습니다.").withStyle(ChatFormatting.RED))
            onComplete()
            return
        }
        if (!tryAcquireInFlight(player.uuid)) {
            player.sendSystemMessage(Component.literal("[Auction] 이전 경매 수령을 처리 중입니다.").withStyle(ChatFormatting.YELLOW))
            onComplete()
            return
        }

        val server = player.level().server
        val playerUuid = player.uuid
        val lookup = player.level().registryAccess()

        SuitCoreRuntime.ioScope.launch {
            try {
                val (coinCount, totalCoins) = service.claimAllCoinDeliveries(playerUuid)
                val items = service.listAvailableItemDeliveries(playerUuid)
                var deliveredItems = 0
                var deferredItems = 0
                var sessionValid = true
                var dbConfirmFailed = false

                for ((index, rec) in items.withIndex()) {
                    if (SuitCoreRuntime.isShuttingDown || !sessionValid) {
                        deferredItems += (items.size - index)
                        break
                    }
                    val bytes = rec.itemPayloadBytes ?: continue
                    val template = AuctionItemCodec.decodeStack(bytes, lookup)
                    if (template.isEmpty) {
                        SuitCoreRuntime.logger.error("Failed to decode auction delivery #{} item {}", rec.deliveryId, rec.itemId)
                        deferredItems++
                        continue
                    }

                    // Server-thread inventory capacity precheck BEFORE AVAILABLE -> DELIVERING transition.
                    val (capValid, canFit) = awaitOnValidatedSession(
                        server = server,
                        playerUuid = playerUuid,
                        expectedPlayer = player,
                        onValidSession = { live ->
                            !SuitCoreRuntime.isShuttingDown &&
                                InventoryDelivery.canFitAll(live.inventory, template, template.count)
                        },
                        onInvalidSession = { false }
                    )
                    if (!capValid) {
                        sessionValid = false
                        deferredItems += (items.size - index)
                        break
                    }
                    if (!canFit) {
                        deferredItems++
                        continue
                    }

                    val reservation = service.reserveItemDelivery(playerUuid, rec.deliveryId) ?: continue
                    if (SuitCoreRuntime.isShuttingDown) {
                        service.finishItemDelivery(reservation.deliveryId, reservation.deliveryToken, delivered = false)
                        deferredItems += (items.size - index)
                        break
                    }

                    val (stillValid, insertedAll) = awaitOnValidatedSession(
                        server = server,
                        playerUuid = playerUuid,
                        expectedPlayer = player,
                        onValidSession = { live ->
                            if (SuitCoreRuntime.isShuttingDown) {
                                false
                            } else {
                                val stackToGive = AuctionItemCodec.decodeStack(reservation.itemPayloadBytes, lookup)
                                if (stackToGive.isEmpty || !InventoryDelivery.canFitAll(live.inventory, stackToGive, stackToGive.count)) {
                                    false
                                } else {
                                    val res = InventoryDelivery.insertUpTo(live.inventory, stackToGive, stackToGive.count)
                                    live.inventoryMenu.broadcastChanges()
                                    res.remainder == 0
                                }
                            }
                        },
                        onInvalidSession = { false }
                    )

                    var acked = false
                    var lastErr: Exception? = null
                    for (attempt in 1..3) {
                        try {
                            acked = service.finishItemDelivery(reservation.deliveryId, reservation.deliveryToken, delivered = insertedAll)
                            lastErr = null
                            break
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (ex: Exception) {
                            lastErr = ex
                            if (attempt < 3) delay(attempt * 150L)
                        }
                    }
                    if (lastErr != null || !acked) {
                        SuitCoreRuntime.logger.error(
                            "CRITICAL: finishItemDelivery failed (deliveryId={}, token={}, insertedAll={}, acked={})",
                            reservation.deliveryId, reservation.deliveryToken, insertedAll, acked, lastErr
                        )
                        dbConfirmFailed = true
                        break
                    }
                    if (insertedAll) deliveredItems++ else deferredItems++
                    if (!stillValid) {
                        sessionValid = false
                        deferredItems += (items.size - index - 1)
                        break
                    }
                }

                if (sessionValid && !SuitCoreRuntime.isShuttingDown) {
                    val summaryMsg = when {
                        dbConfirmFailed -> "[Auction] 경매 물품 확정 기록 중 오류가 발생했습니다. 중복 방지를 위해 자동 재지급이 보류되었으니 관리자에게 문의하세요."
                        coinCount == 0 && deliveredItems == 0 && deferredItems == 0 -> "[Auction] 수령 가능한 경매 코인·아이템이 없습니다."
                        else -> buildString {
                            append("[Auction] 경매 수령 완료: 코인 ${coinCount}건 (+${totalCoins} 코인), 아이템 ${deliveredItems}건")
                            if (deferredItems > 0) append(" (인벤토리 공간 부족 보류 ${deferredItems}건)")
                        }
                    }
                    val color = if (dbConfirmFailed) ChatFormatting.RED else if (coinCount > 0 || deliveredItems > 0) ChatFormatting.GREEN else ChatFormatting.YELLOW
                    notifyPlayer(server, playerUuid, player, summaryMsg, color) { onComplete() }
                } else {
                    runCatching { server.execute { onComplete() } }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: IllegalStateException) {
                notifyPlayer(server, playerUuid, player, "[Auction] ${ex.message ?: "경매 정산 수령이 일시적으로 제한되었습니다."}", ChatFormatting.RED) { onComplete() }
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("claimAllAuctionDeliveries failed for {}", playerUuid, ex)
                notifyPlayer(server, playerUuid, player, "[Auction] 경매 정산 수령 중 오류가 발생했습니다.", ChatFormatting.RED) { onComplete() }
            } finally {
                releaseInFlight(playerUuid)
            }
        }
    }

    internal fun configSnapshot(): AuctionConfigSnapshot =
        DynamicParameterRegistry.snapshot().auctionConfig

    private fun notifyPlayer(
        server: MinecraftServer,
        playerUuid: UUID,
        expectedPlayer: ServerPlayer,
        message: String?,
        color: ChatFormatting,
        onDone: () -> Unit
    ) {
        ServerSessionGuard.runWithSessionCheck(
            runtime = ServerSessionGuard.minecraftRuntime(server),
            playerUuid = playerUuid,
            expectedSession = expectedPlayer,
            onValidSession = { live ->
                if (message != null) {
                    live.sendSystemMessage(Component.literal(message).withStyle(color))
                }
            },
            onInvalidSession = {}
        ) { _, _ ->
            onDone()
        }
    }

    private suspend fun <R> awaitOnValidatedSession(
        server: MinecraftServer,
        playerUuid: UUID,
        expectedPlayer: ServerPlayer,
        onValidSession: (ServerPlayer) -> R,
        onInvalidSession: () -> R
    ): Pair<Boolean, R> {
        val deferred = CompletableDeferred<Pair<Boolean, R>>()
        ServerSessionGuard.runWithSessionCheck(
            runtime = ServerSessionGuard.minecraftRuntime(server),
            playerUuid = playerUuid,
            expectedSession = expectedPlayer,
            onValidSession = { active ->
                try {
                    onValidSession(active)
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
        ) { valid, res ->
            deferred.complete(valid to res)
        }
        return deferred.await()
    }
}
