package prd.minecraft.suit.mothership

import eu.pb4.sgui.api.elements.GuiElementBuilder
import eu.pb4.sgui.api.gui.SimpleGui
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.minecraft.ChatFormatting
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.inventory.MenuType
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.economy.SuitEconomyApi
import prd.minecraft.suit.core.gui.SuitGuiApi
import prd.minecraft.suit.core.gui.SuitGuiLayout
import prd.minecraft.suit.core.gui.SuitUiSounds
import prd.minecraft.suit.core.inventory.InventoryDelivery
import prd.minecraft.suit.core.module.getCapabilities
import prd.minecraft.suit.core.module.getCapability
import prd.minecraft.suit.core.persistence.MothershipTreasuryPort
import prd.minecraft.suit.core.persistence.StarterSupplyOffer
import prd.minecraft.suit.core.persistence.StarterSupplyProviderPort
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.database.UserRepository
import prd.minecraft.suit.database.jdbcConnection
import prd.minecraft.suit.thread.ServerSessionGuard
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Day-1 Mothership starter equipment supply shop (`/hub supply`, gated by `mothership.starter_supply.enabled`, `ADR-028`).
 * All sales debit PostgreSQL `users` and credit `mothership_treasury` atomically (zero inflation, `INV-CONS-001`),
 * and refund coins atomically if the server-thread delivery fails due to disconnect or concurrent inventory fill.
 */
object MothershipStarterSupplyGui {
    private val inFlightPurchases = ConcurrentHashMap.newKeySet<UUID>()

    fun isEnabled(): Boolean =
        DynamicParameterRegistry.snapshot().booleanOr("mothership.starter_supply.enabled", true)

    fun open(player: ServerPlayer) {
        if (!isEnabled()) {
            SuitUiSounds.playError(player)
            player.sendSystemMessage(Component.literal("[모선 보급소] 현재 초기 보급품 상점이 비활성화되어 있습니다.").withStyle(ChatFormatting.YELLOW))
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
            } catch (_: Exception) {
                0L
            }
            ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) { live ->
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
                        .addLoreLine(Component.literal("구매 대금은 모선 공공 재무고로 귀속됩니다.").withStyle(ChatFormatting.GRAY))
                )
            }
        }
        gui.open()
    }

    private fun purchaseOffer(
        player: ServerPlayer,
        offer: StarterSupplyOffer,
        handle: DatabaseHandle
    ) {
        if (!isEnabled()) {
            SuitUiSounds.playError(player)
            player.sendSystemMessage(Component.literal("[모선 보급소] 보급품 상점이 비활성화되었습니다.").withStyle(ChatFormatting.YELLOW))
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

        val server = player.level().server
        val price = offer.priceCoins.coerceAtLeast(1L)
        val treasuryPort = SuitCoreRuntime.capabilities.getCapability<MothershipTreasuryPort>()

        SuitCoreRuntime.ioScope.launch {
            try {
                val debited = handle.dbQuery {
                    val conn = jdbcConnection()
                    SuitEconomyApi.ensureUserRow(conn, playerUuid, player.name.string)
                    val cur = SuitEconomyApi.lockBalanceForNoKeyUpdate(conn, playerUuid) ?: return@dbQuery false
                    if (cur < price) return@dbQuery false
                    SuitEconomyApi.tryDebitLocked(conn, playerUuid, price) ?: return@dbQuery false
                    treasuryPort?.depositInConnection(
                        conn = conn,
                        sourceTag = "STARTER_SUPPLY",
                        amount = price,
                        actorUuid = playerUuid,
                        referenceId = null,
                        reason = "초기 보급품 구매: ${offer.id}"
                    )
                    true
                }
                if (!debited) {
                    inFlightPurchases.remove(playerUuid)
                    ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) { live ->
                        SuitUiSounds.playError(live)
                        live.sendSystemMessage(
                            Component.literal("[모선 보급소] 잔고가 부족합니다. (필요: ${String.format("%,d", price)} 코인)")
                                .withStyle(ChatFormatting.RED)
                        )
                    }
                    return@launch
                }

                ServerSessionGuard.runWithSessionCheck(
                    runtime = ServerSessionGuard.minecraftRuntime(server),
                    playerUuid = playerUuid,
                    expectedSession = player,
                    onValidSession = { live ->
                        try {
                            val stack = offer.createStack(live)
                            val canFit = !stack.isEmpty && InventoryDelivery.canFitAll(live.inventory, stack, stack.count)
                            val insertRes = if (canFit) {
                                InventoryDelivery.insertUpTo(live.inventory, stack, stack.count)
                            } else {
                                null
                            }
                            if (insertRes != null && insertRes.remainder == 0) {
                                SuitUiSounds.playSuccess(live)
                                live.sendSystemMessage(
                                    Component.literal("[모선 보급소] '${offer.displayName}' 구매 완료! (-${String.format("%,d", price)} 코인)")
                                        .withStyle(ChatFormatting.GREEN)
                                )
                                inFlightPurchases.remove(playerUuid)
                            } else {
                                if (insertRes != null && insertRes.inserted > 0) {
                                    // Partial insertion shouldn't happen after canFitAll, but restore safely just in case.
                                    InventoryDelivery.removeExact(live.inventory, stack, insertRes.inserted)
                                }
                                SuitUiSounds.playError(live)
                                live.sendSystemMessage(
                                    Component.literal("[모선 보급소] 인벤토리 공간이 부족해 구매를 취소하고 전액 환불합니다.")
                                        .withStyle(ChatFormatting.YELLOW)
                                )
                                refundOnDeliveryFailureAsync(handle, treasuryPort, playerUuid, price, offer.id, "인벤토리 공간 부족")
                            }
                        } catch (ex: Exception) {
                            SuitCoreRuntime.logger.error("Failed server-thread starter supply delivery for {}", playerUuid, ex)
                            refundOnDeliveryFailureAsync(handle, treasuryPort, playerUuid, price, offer.id, "지급 오류")
                        }
                    },
                    onInvalidSession = {
                        refundOnDeliveryFailureAsync(handle, treasuryPort, playerUuid, price, offer.id, "세션 종료")
                    },
                    onResult = { _, _ -> }
                )
            } catch (ce: CancellationException) {
                inFlightPurchases.remove(playerUuid)
                throw ce
            } catch (ex: Exception) {
                inFlightPurchases.remove(playerUuid)
                SuitCoreRuntime.logger.error("Failed starter supply DB purchase {} for {}", offer.id, playerUuid, ex)
                ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) { live ->
                    live.sendSystemMessage(Component.literal("[모선 보급소] 구매 처리 중 오류가 발생했습니다.").withStyle(ChatFormatting.RED))
                }
            }
        }
    }

    private fun refundOnDeliveryFailureAsync(
        handle: DatabaseHandle,
        treasuryPort: MothershipTreasuryPort?,
        playerUuid: UUID,
        price: Long,
        offerId: String,
        reason: String
    ) {
        SuitCoreRuntime.ioScope.launch {
            try {
                handle.dbQuery {
                    val conn = jdbcConnection()
                    SuitEconomyApi.ensureUserRow(conn, playerUuid)
                    SuitEconomyApi.lockBalanceForNoKeyUpdate(conn, playerUuid)
                    // Reverse treasury credit when treasury SPI is mounted so total coin conservation holds (`INV-CONS-001`).
                    treasuryPort?.lockMainTreasuryInConnection(conn)
                    SuitEconomyApi.creditLocked(conn, playerUuid, price)
                    if (treasuryPort != null) {
                        conn.prepareStatement(
                            "UPDATE mothership_treasury SET balance = GREATEST(0, balance - ?), updated_at = NOW() WHERE treasury_id = 'MAIN'"
                        ).use { st ->
                            st.setLong(1, price)
                            st.executeUpdate()
                        }
                        conn.prepareStatement(
                            """
                            INSERT INTO mothership_treasury_ledger (
                                treasury_id, delta, balance_after, source_tag, reference_id, actor_uuid, reason
                            ) SELECT 'MAIN', ?, balance, 'STARTER_REFUND', NULL, ?, ?
                            FROM mothership_treasury WHERE treasury_id = 'MAIN'
                            """.trimIndent()
                        ).use { st ->
                            st.setLong(1, -price)
                            st.setObject(2, playerUuid)
                            st.setString(3, "보급품 구매 실패 환불($reason): $offerId".take(255))
                            st.executeUpdate()
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("CRITICAL: failed to refund {} coins to {} for starter supply {}", price, playerUuid, offerId, ex)
            } finally {
                inFlightPurchases.remove(playerUuid)
            }
        }
    }
}
