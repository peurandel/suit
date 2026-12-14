package prd.minecraft.suit.mothership

import eu.pb4.sgui.api.elements.GuiElementBuilder
import eu.pb4.sgui.api.gui.SimpleGui
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.minecraft.ChatFormatting
import net.minecraft.network.chat.Component
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.inventory.MenuType
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.authz.AuthzSubject
import prd.minecraft.suit.core.authz.SuitAuthzEngine
import prd.minecraft.suit.core.economy.SuitEconomyApi
import prd.minecraft.suit.core.gui.SuitGuiApi
import prd.minecraft.suit.core.gui.SuitGuiLayout
import prd.minecraft.suit.core.gui.SuitUiSounds
import prd.minecraft.suit.core.inventory.InventoryDelivery
import prd.minecraft.suit.core.module.getCapabilities
import prd.minecraft.suit.core.module.getCapability
import prd.minecraft.suit.core.persistence.MAX_STALE_AUDIT_MINUTES
import prd.minecraft.suit.core.persistence.MothershipTreasuryPort
import prd.minecraft.suit.core.persistence.PlanetarySecurityPolicyPort
import prd.minecraft.suit.core.persistence.StaleDeliveryEntry
import prd.minecraft.suit.core.persistence.StaleResolutionAction
import prd.minecraft.suit.core.persistence.StaleResolutionOutcome
import prd.minecraft.suit.core.persistence.StarterSupplyOffer
import prd.minecraft.suit.core.persistence.StarterSupplyProviderPort
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.database.UserRepository
import prd.minecraft.suit.database.jdbcConnection
import prd.minecraft.suit.thread.ServerSessionGuard
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal data class StarterSupplyReservation(
    val deliveryId: UUID,
    val deliveryToken: UUID,
    val buyerUuid: UUID,
    val offerId: String,
    val priceCoins: Long
)

/**
 * Day-1 Mothership starter equipment supply shop (`/hub supply`, gated by `mothership.starter_supply.enabled`, `ADR-028`).
 * Uses a 2-phase zero-inflation delivery ledger (`mothership_starter_deliveries`, `V6`, `INV-CONS-001`, `INV-CNC-003`, `INV-CNC-005`):
 * - Phase 1 debits `users` and reserves a `DELIVERING` row without crediting treasury yet.
 * - Phase 2A credits `mothership_treasury` ONLY after server-thread inventory insertion confirms `remainder == 0` (`DELIVERED`).
 * - Phase 2B atomically refunds `users` from the `DELIVERING` reservation without touching treasury (`REFUNDED`).
 */
object MothershipStarterSupplyGui {
    private val inFlightPurchases = ConcurrentHashMap.newKeySet<UUID>()

    fun isEnabled(): Boolean =
        DynamicParameterRegistry.snapshot().booleanOr("mothership.starter_supply.enabled", true)

    fun clearInFlightForShutdown() {
        inFlightPurchases.clear()
    }

    internal fun checkPurchaseSanctionReason(playerUuid: UUID): String? {
        val subj = AuthzSubject.user(playerUuid)
        if (SuitAuthzEngine.check(subj, "server", "global", "banned")) {
            return "서비스 이용 제한 상태에서는 모선 보급소를 이용할 수 없습니다."
        }
        if (SuitAuthzEngine.check(subj, "server", "global", "trade_frozen")) {
            return "거래 제한 상태에서는 모선 보급소를 이용할 수 없습니다."
        }
        if (SuitAuthzEngine.check(subj, "mothership", "main", "exiled")) {
            return "모선 추방 상태에서는 모선 보급소를 이용할 수 없습니다."
        }
        val secPort = SuitCoreRuntime.capabilities.getCapability<PlanetarySecurityPolicyPort>()
        if (secPort != null && secPort.isOrbitalSecurityActive() && secPort.isTradeSanctioned(playerUuid)) {
            return "보안 등급 제재 상태에서는 모선 보급소를 이용할 수 없습니다."
        }
        return null
    }

    fun open(player: ServerPlayer) {
        if (SuitCoreRuntime.isShuttingDown || !ServerSessionGuard.isLivePlayer(player)) return
        if (!isEnabled()) {
            SuitUiSounds.playError(player)
            player.sendSystemMessage(Component.literal("[모선 보급소] 현재 초기 보급품 상점이 비활성화되어 있습니다.").withStyle(ChatFormatting.YELLOW))
            return
        }
        checkPurchaseSanctionReason(player.uuid)?.let { msg ->
            SuitUiSounds.playError(player)
            player.sendSystemMessage(Component.literal("[모선 보급소] $msg").withStyle(ChatFormatting.RED))
            return
        }
        val handle = DatabaseManager.handleOrNull() ?: run {
            player.sendSystemMessage(Component.literal("[모선 보급소] 서버 저장소가 준비되지 않았습니다.").withStyle(ChatFormatting.RED))
            return
        }
        val offers = SuitCoreRuntime.capabilities.getCapabilities<StarterSupplyProviderPort>()
            .flatMap { it.listOffers() }
            .sortedWith(compareBy<StarterSupplyOffer> { it.category }.thenBy { it.priceCoins }.thenBy { it.displayName })

        val server = player.level().server
        val playerUuid = player.uuid
        SuitCoreRuntime.ioScope.launch {
            val balance = try {
                UserRepository(handle).findByUuid(playerUuid)?.balance ?: 0L
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                0L
            }
            ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) { live ->
                if (!ServerSessionGuard.isLivePlayer(live) || SuitCoreRuntime.isShuttingDown || !isEnabled()) return@runOnValidatedPlayer
                openWithBalance(live, offers, balance, handle)
            }
        }
    }

    private fun openWithBalance(
        player: ServerPlayer,
        offers: List<StarterSupplyOffer>,
        balance: Long,
        handle: DatabaseHandle
    ) {
        SuitGuiApi.prepareGuiOpen(player, "suit_mothership_starter_supply")
        val gui = object : SimpleGui(MenuType.GENERIC_9x4, player, false) {
            init {
                setLockPlayerInventory(true)
                title = Component.literal("모선 보급품 상점 (${String.format("%,d", balance)} 코인)")
                if (offers.isEmpty()) {
                    setSlot(
                        13,
                        GuiElementBuilder(Items.BARRIER)
                            .setName(Component.literal("등록된 보급품이 없습니다").withStyle(ChatFormatting.GRAY))
                            .build()
                    )
                } else {
                    for ((idx, offer) in offers.take(27).withIndex()) {
                        setSlot(
                            idx,
                            GuiElementBuilder(offer.icon())
                                .setName(Component.literal(offer.displayName).withStyle(ChatFormatting.AQUA))
                                .addLoreLine(Component.literal("분류: ${offer.category}").withStyle(ChatFormatting.DARK_AQUA))
                                .addLoreLine(Component.literal(offer.description).withStyle(ChatFormatting.GRAY))
                                .addLoreLine(
                                    Component.literal("가격: ${String.format("%,d", offer.priceCoins)} 코인 (클릭 구매)")
                                        .withStyle(if (balance >= offer.priceCoins) ChatFormatting.GREEN else ChatFormatting.RED)
                                )
                                .setCallback(Runnable {
                                    SuitUiSounds.playClick(player)
                                    close()
                                    purchaseOffer(player, offer, handle)
                                })
                                .build()
                        )
                    }
                }
                SuitGuiLayout.renderBottomBar(
                    gui = this,
                    centerItem = GuiElementBuilder(Items.GOLD_INGOT)
                        .setName(Component.literal("내 잔고: ${String.format("%,d", balance)} 코인").withStyle(ChatFormatting.GOLD))
                        .addLoreLine(Component.literal("구매 대금은 모선 공공 재무고로 귀속됩니다.").withStyle(ChatFormatting.GRAY)),
                    onClose = {
                        SuitUiSounds.playClick(player)
                        close()
                    }
                )
            }

            override fun onTick() {
                if (SuitCoreRuntime.isShuttingDown || !ServerSessionGuard.isLivePlayer(player) || !isEnabled()) {
                    close()
                    return
                }
                super.onTick()
            }
        }
        gui.open()
    }

    private fun purchaseOffer(
        player: ServerPlayer,
        offer: StarterSupplyOffer,
        handle: DatabaseHandle
    ) {
        if (SuitCoreRuntime.isShuttingDown || !ServerSessionGuard.isLivePlayer(player)) return
        if (!isEnabled()) {
            SuitUiSounds.playError(player)
            player.sendSystemMessage(Component.literal("[모선 보급소] 보급품 상점이 비활성화되었습니다.").withStyle(ChatFormatting.YELLOW))
            return
        }
        checkPurchaseSanctionReason(player.uuid)?.let { msg ->
            SuitUiSounds.playError(player)
            player.sendSystemMessage(Component.literal("[모선 보급소] $msg").withStyle(ChatFormatting.RED))
            return
        }
        val playerUuid = player.uuid
        if (!inFlightPurchases.add(playerUuid)) {
            player.sendSystemMessage(Component.literal("[모선 보급소] 이미 구매 요청을 처리하고 있습니다.").withStyle(ChatFormatting.YELLOW))
            return
        }
        val previewStack = runCatching { offer.createStack(player) }.getOrElse { ItemStack.EMPTY }
        if (previewStack.isEmpty || !InventoryDelivery.canFitAll(player.inventory, previewStack, previewStack.count)) {
            inFlightPurchases.remove(playerUuid)
            SuitUiSounds.playError(player)
            player.sendSystemMessage(Component.literal("[모선 보급소] 인벤토리 공간이 부족해 구매할 수 없습니다.").withStyle(ChatFormatting.RED))
            return
        }

        val playerName = player.name.string
        val server = player.level().server
        val price = offer.priceCoins.coerceAtLeast(1L)
        val offerId = offer.id
        val offerDisplayName = offer.displayName
        val treasuryPort = SuitCoreRuntime.capabilities.getCapability<MothershipTreasuryPort>()

        SuitCoreRuntime.ioScope.launch {
            var handoffToServer = false
            try {
                val reservation = reservePurchase(
                    handle = handle,
                    buyerUuid = playerUuid,
                    buyerName = playerName,
                    offerId = offerId,
                    priceCoins = price
                )
                if (reservation == null) {
                    ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) { live ->
                        SuitUiSounds.playError(live)
                        live.sendSystemMessage(
                            Component.literal("[모선 보급소] 잔고가 부족합니다. (필요: ${String.format("%,d", price)} 코인)")
                                .withStyle(ChatFormatting.RED)
                        )
                    }
                    return@launch
                }

                handoffToServer = true
                var serverCallbackInvoked = false
                try {
                    ServerSessionGuard.runWithSessionCheck(
                        runtime = ServerSessionGuard.minecraftRuntime(server),
                        playerUuid = playerUuid,
                        expectedSession = player,
                        onValidSession = { live ->
                            serverCallbackInvoked = true
                            try {
                                val stack = offer.createStack(live)
                                val canFit = ServerSessionGuard.isLivePlayer(live) &&
                                    !stack.isEmpty &&
                                    InventoryDelivery.canFitAll(live.inventory, stack, stack.count)
                                val insertRes = if (canFit) {
                                    InventoryDelivery.insertUpTo(live.inventory, stack, stack.count)
                                } else {
                                    null
                                }
                                if (insertRes != null && insertRes.remainder == 0) {
                                    confirmDeliveryAsync(
                                        handle = handle,
                                        treasuryPort = treasuryPort,
                                        reservation = reservation,
                                        offerDisplayName = offerDisplayName,
                                        server = server,
                                        expectedPlayer = live
                                    )
                                } else {
                                    if (insertRes != null && insertRes.inserted > 0) {
                                        InventoryDelivery.removeExact(live.inventory, stack, insertRes.inserted)
                                    }
                                    SuitUiSounds.playError(live)
                                    live.sendSystemMessage(
                                        Component.literal("[모선 보급소] 인벤토리 공간이 부족해 구매를 취소하고 전액 환불합니다.")
                                            .withStyle(ChatFormatting.YELLOW)
                                    )
                                    refundOnDeliveryFailureAsync(handle, reservation, "인벤토리 공간 부족")
                                }
                            } catch (ex: Exception) {
                                SuitCoreRuntime.logger.error("Failed server-thread starter supply delivery for {}", playerUuid, ex)
                                refundOnDeliveryFailureAsync(handle, reservation, "지급 오류")
                            }
                        },
                        onInvalidSession = {
                            serverCallbackInvoked = true
                            refundOnDeliveryFailureAsync(handle, reservation, "세션 종료")
                        },
                        onResult = { _, _ -> }
                    )
                } catch (ex: Exception) {
                    if (!serverCallbackInvoked) {
                        refundOnDeliveryFailureAsync(handle, reservation, "서버 스케줄 실패")
                    }
                    throw ex
                }
            } catch (ce: CancellationException) {
                if (!handoffToServer) inFlightPurchases.remove(playerUuid)
                throw ce
            } catch (ex: Exception) {
                if (!handoffToServer) inFlightPurchases.remove(playerUuid)
                SuitCoreRuntime.logger.error("Failed starter supply DB purchase {} for {}", offerId, playerUuid, ex)
                ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) { live ->
                    live.sendSystemMessage(Component.literal("[모선 보급소] 구매 처리 중 오류가 발생했습니다.").withStyle(ChatFormatting.RED))
                }
            } finally {
                if (!handoffToServer) {
                    inFlightPurchases.remove(playerUuid)
                }
            }
        }
    }

    private fun confirmDeliveryAsync(
        handle: DatabaseHandle,
        treasuryPort: MothershipTreasuryPort?,
        reservation: StarterSupplyReservation,
        offerDisplayName: String,
        server: MinecraftServer,
        expectedPlayer: ServerPlayer
    ) {
        SuitCoreRuntime.ioScope.launch {
            try {
                val confirmed = withContext(NonCancellable) {
                    confirmDeliveredAndCreditTreasury(
                        handle = handle,
                        treasuryPort = treasuryPort,
                        reservation = reservation,
                        reason = "초기 보급품 구매: ${reservation.offerId}"
                    )
                }
                if (confirmed) {
                    ServerSessionGuard.runOnValidatedPlayer(server, reservation.buyerUuid, expectedPlayer) { live ->
                        SuitUiSounds.playSuccess(live)
                        live.sendSystemMessage(
                            Component.literal("[모선 보급소] '$offerDisplayName' 구매 완료! (-${String.format("%,d", reservation.priceCoins)} 코인)")
                                .withStyle(ChatFormatting.GREEN)
                        )
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error(
                    "CRITICAL: delivered item in-memory but failed to confirm starter supply reservation {} for {}",
                    reservation.deliveryId, reservation.buyerUuid, ex
                )
            } finally {
                inFlightPurchases.remove(reservation.buyerUuid)
            }
        }
    }

    private fun refundOnDeliveryFailureAsync(
        handle: DatabaseHandle,
        reservation: StarterSupplyReservation,
        reason: String
    ) {
        SuitCoreRuntime.ioScope.launch {
            try {
                withContext(NonCancellable) {
                    refundReservedPurchase(handle, reservation)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error(
                    "CRITICAL: failed to refund {} coins for starter supply delivery {} ({}, {})",
                    reservation.priceCoins, reservation.deliveryId, reservation.offerId, reason, ex
                )
            } finally {
                inFlightPurchases.remove(reservation.buyerUuid)
            }
        }
    }

    internal suspend fun reservePurchase(
        handle: DatabaseHandle,
        buyerUuid: UUID,
        buyerName: String?,
        offerId: String,
        priceCoins: Long,
        nowOverride: Instant? = null
    ): StarterSupplyReservation? {
        require(priceCoins > 0L) { "priceCoins must be positive" }
        return handle.dbQuery {
            val conn = jdbcConnection()
            SuitEconomyApi.ensureUserRow(conn, buyerUuid, buyerName)
            val cur = SuitEconomyApi.lockBalanceForNoKeyUpdate(conn, buyerUuid) ?: return@dbQuery null
            if (cur < priceCoins) return@dbQuery null
            SuitEconomyApi.tryDebitLocked(conn, buyerUuid, priceCoins) ?: return@dbQuery null
            val deliveryId = UUID.randomUUID()
            val token = UUID.randomUUID()
            val reservedAt = Timestamp.from(nowOverride ?: Instant.now())
            conn.prepareStatement(
                """
                INSERT INTO mothership_starter_deliveries (
                    delivery_id, buyer_uuid, offer_id, price_coins,
                    delivery_status, delivery_token, delivery_reserved_at, resolved_at, created_at
                ) VALUES (?, ?, ?, ?, 'DELIVERING', ?, ?, NULL, ?)
                """.trimIndent()
            ).use { st ->
                st.setObject(1, deliveryId)
                st.setObject(2, buyerUuid)
                st.setString(3, offerId.take(64))
                st.setLong(4, priceCoins)
                st.setObject(5, token)
                st.setTimestamp(6, reservedAt)
                st.setTimestamp(7, reservedAt)
                st.executeUpdate()
            }
            StarterSupplyReservation(
                deliveryId = deliveryId,
                deliveryToken = token,
                buyerUuid = buyerUuid,
                offerId = offerId,
                priceCoins = priceCoins
            )
        }
    }

    internal suspend fun confirmDeliveredAndCreditTreasury(
        handle: DatabaseHandle,
        treasuryPort: MothershipTreasuryPort?,
        reservation: StarterSupplyReservation,
        reason: String,
        nowOverride: Instant? = null
    ): Boolean = handle.dbQuery {
        val conn = jdbcConnection()
        treasuryPort?.lockMainTreasuryInConnection(conn)
        val nowTs = Timestamp.from(nowOverride ?: Instant.now())
        val updated = conn.prepareStatement(
            """
            UPDATE mothership_starter_deliveries
            SET delivery_status = 'DELIVERED',
                delivery_token = NULL,
                delivery_reserved_at = NULL,
                resolved_at = ?
            WHERE delivery_id = ?
              AND delivery_status = 'DELIVERING'
              AND delivery_token = ?
            """.trimIndent()
        ).use { st ->
            st.setTimestamp(1, nowTs)
            st.setObject(2, reservation.deliveryId)
            st.setObject(3, reservation.deliveryToken)
            st.executeUpdate()
        }
        if (updated == 1 && treasuryPort != null) {
            treasuryPort.depositInConnection(
                conn = conn,
                sourceTag = "STARTER_SUPPLY",
                amount = reservation.priceCoins,
                actorUuid = reservation.buyerUuid,
                referenceId = reservation.deliveryId,
                reason = reason.take(255)
            )
        }
        updated == 1
    }

    internal suspend fun refundReservedPurchase(
        handle: DatabaseHandle,
        reservation: StarterSupplyReservation,
        nowOverride: Instant? = null
    ): Boolean = handle.dbQuery {
        val conn = jdbcConnection()
        SuitEconomyApi.ensureUserRow(conn, reservation.buyerUuid)
        SuitEconomyApi.lockBalanceForNoKeyUpdate(conn, reservation.buyerUuid)
        val nowTs = Timestamp.from(nowOverride ?: Instant.now())
        val updated = conn.prepareStatement(
            """
            UPDATE mothership_starter_deliveries
            SET delivery_status = 'REFUNDED',
                delivery_token = NULL,
                delivery_reserved_at = NULL,
                resolved_at = ?
            WHERE delivery_id = ?
              AND delivery_status = 'DELIVERING'
              AND delivery_token = ?
            """.trimIndent()
        ).use { st ->
            st.setTimestamp(1, nowTs)
            st.setObject(2, reservation.deliveryId)
            st.setObject(3, reservation.deliveryToken)
            st.executeUpdate()
        }
        if (updated == 1) {
            SuitEconomyApi.creditLocked(conn, reservation.buyerUuid, reservation.priceCoins)
        }
        updated == 1
    }

    internal suspend fun findStaleDeliveries(
        handle: DatabaseHandle,
        staleThresholdMinutes: Long,
        nowOverride: Instant? = null
    ): List<StaleDeliveryEntry> {
        val clamped = staleThresholdMinutes.coerceIn(0L, MAX_STALE_AUDIT_MINUTES)
        val cutoff = Timestamp.from((nowOverride ?: Instant.now()).minusSeconds(clamped * 60L))
        return handle.readOnlyJdbc { conn ->
            conn.prepareStatement(
                """
                SELECT delivery_id, buyer_uuid, offer_id, price_coins, delivery_reserved_at
                FROM mothership_starter_deliveries
                WHERE delivery_status = 'DELIVERING'
                  AND delivery_reserved_at IS NOT NULL
                  AND delivery_reserved_at < ?
                ORDER BY delivery_reserved_at ASC
                LIMIT 200
                """.trimIndent()
            ).use { st ->
                st.setTimestamp(1, cutoff)
                st.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            val id = rs.getObject("delivery_id", UUID::class.java)
                            val buyer = rs.getObject("buyer_uuid", UUID::class.java)
                            val offer = rs.getString("offer_id")
                            val coins = rs.getLong("price_coins")
                            val reservedAt = rs.getTimestamp("delivery_reserved_at")?.toInstant()
                            add(
                                StaleDeliveryEntry(
                                    domain = "mothership-starter-supply",
                                    summary = "starterDelivery=$id | buyer=$buyer | offer=$offer | coins=$coins | reservedAt=$reservedAt",
                                    recordKey = id.toString(),
                                    reservedAt = reservedAt
                                )
                            )
                        }
                    }
                }
            }
        }
    }

    internal suspend fun resolveStaleDelivery(
        handle: DatabaseHandle,
        treasuryPort: MothershipTreasuryPort?,
        deliveryId: UUID,
        action: StaleResolutionAction,
        actorUuid: UUID?,
        reason: String,
        minAgeMinutes: Long,
        nowOverride: Instant? = null
    ): StaleResolutionOutcome {
        val clamped = minAgeMinutes.coerceIn(0L, MAX_STALE_AUDIT_MINUTES)
        val now = nowOverride ?: Instant.now()
        val cutoff = Timestamp.from(now.minusSeconds(clamped * 60L))
        val nowTs = Timestamp.from(now)
        val meta = handle.readOnlyJdbc { conn ->
            conn.prepareStatement(
                "SELECT buyer_uuid, offer_id, price_coins FROM mothership_starter_deliveries WHERE delivery_id = ?"
            ).use { st ->
                st.setObject(1, deliveryId)
                st.executeQuery().use { rs ->
                    if (rs.next()) {
                        Triple(
                            rs.getObject("buyer_uuid", UUID::class.java),
                            rs.getString("offer_id"),
                            rs.getLong("price_coins")
                        )
                    } else null
                }
            }
        } ?: return StaleResolutionOutcome(false, "모선 보급 지급건 [$deliveryId]를 찾을 수 없습니다.")

        val resolved = handle.dbQuery {
            val conn = jdbcConnection()
            when (action) {
                StaleResolutionAction.CONFIRM_DELIVERED -> {
                    SuitEconomyApi.ensureUserRow(conn, actorUuid ?: meta.first)
                    treasuryPort?.lockMainTreasuryInConnection(conn)
                    val updatedRow = conn.prepareStatement(
                        """
                        UPDATE mothership_starter_deliveries
                        SET delivery_status = 'DELIVERED',
                            delivery_token = NULL,
                            delivery_reserved_at = NULL,
                            resolved_at = ?
                        WHERE delivery_id = ?
                          AND delivery_status = 'DELIVERING'
                          AND delivery_reserved_at IS NOT NULL
                          AND delivery_reserved_at <= ?
                        RETURNING buyer_uuid, offer_id, price_coins
                        """.trimIndent()
                    ).use { st ->
                        st.setTimestamp(1, nowTs)
                        st.setObject(2, deliveryId)
                        st.setTimestamp(3, cutoff)
                        st.executeQuery().use { rs ->
                            if (rs.next()) {
                                Triple(
                                    rs.getObject("buyer_uuid", UUID::class.java),
                                    rs.getString("offer_id"),
                                    rs.getLong("price_coins")
                                )
                            } else null
                        }
                    } ?: return@dbQuery false
                    treasuryPort?.depositInConnection(
                        conn = conn,
                        sourceTag = "STARTER_SUPPLY",
                        amount = updatedRow.third,
                        actorUuid = actorUuid ?: updatedRow.first,
                        referenceId = deliveryId,
                        reason = "보급 지급 수동 확정($reason): ${updatedRow.second}".take(255)
                    )
                    true
                }

                StaleResolutionAction.REOPEN_AVAILABLE -> {
                    SuitEconomyApi.ensureUserRow(conn, meta.first)
                    SuitEconomyApi.lockBalanceForNoKeyUpdate(conn, meta.first)
                    val updatedRow = conn.prepareStatement(
                        """
                        UPDATE mothership_starter_deliveries
                        SET delivery_status = 'REFUNDED',
                            delivery_token = NULL,
                            delivery_reserved_at = NULL,
                            resolved_at = ?
                        WHERE delivery_id = ?
                          AND delivery_status = 'DELIVERING'
                          AND delivery_reserved_at IS NOT NULL
                          AND delivery_reserved_at <= ?
                        RETURNING buyer_uuid, price_coins
                        """.trimIndent()
                    ).use { st ->
                        st.setTimestamp(1, nowTs)
                        st.setObject(2, deliveryId)
                        st.setTimestamp(3, cutoff)
                        st.executeQuery().use { rs ->
                            if (rs.next()) {
                                rs.getObject("buyer_uuid", UUID::class.java) to rs.getLong("price_coins")
                            } else null
                        }
                    } ?: return@dbQuery false
                    SuitEconomyApi.creditLocked(conn, updatedRow.first, updatedRow.second)
                    true
                }
            }
        }

        return if (resolved) {
            val label = if (action == StaleResolutionAction.CONFIRM_DELIVERED) "DELIVERED + 국고 정산" else "REFUNDED (구매자 전액 환불)"
            StaleResolutionOutcome(true, "모선 보급 지급 $deliveryId -> $label 처리 완료")
        } else {
            StaleResolutionOutcome(false, "조건(DELIVERING + 최소 경과 ${clamped}분)을 만족하는 모선 보급 지급 $deliveryId 가 없습니다.")
        }
    }
}
