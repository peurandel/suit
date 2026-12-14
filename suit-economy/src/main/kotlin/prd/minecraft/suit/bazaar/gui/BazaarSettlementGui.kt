package prd.minecraft.suit.bazaar.gui

import eu.pb4.sgui.api.elements.GuiElementBuilder
import eu.pb4.sgui.api.gui.SimpleGui
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.minecraft.ChatFormatting
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.inventory.MenuType
import net.minecraft.world.item.Items
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.gui.SuitGuiApi
import prd.minecraft.suit.core.gui.SuitGuiLayout
import prd.minecraft.suit.core.gui.SuitUiSounds
import prd.minecraft.suit.bazaar.BazaarCoordinator
import prd.minecraft.suit.bazaar.BazaarItemResolver
import prd.minecraft.suit.bazaar.BazaarReadGuard
import prd.minecraft.suit.bazaar.BazaarSettlementRecord
import prd.minecraft.suit.bazaar.SettlementKind
import prd.minecraft.suit.bazaar.SettlementReason
import prd.minecraft.suit.bazaar.SettlementStatus
import prd.minecraft.suit.thread.ServerSessionGuard
import prd.minecraft.suit.bazaar.claimAllSettlements
import prd.minecraft.suit.bazaar.claimSingleSettlement
import prd.minecraft.suit.bazaar.listSettlementsForInbox

/**
 * Server-side sgui Settlement Inbox / Trade Log UI (`/bazaar history`).
 */
class BazaarSettlementGui private constructor(
    private val viewer: ServerPlayer
) : SimpleGui(MenuType.GENERIC_9x6, viewer, false) {

    private var settlements: List<BazaarSettlementRecord> = emptyList()
    private var totalAvailableCount: Int = 0
    private var page: Int = 0
    private var refreshGeneration: Long = 0L

    init {
        setLockPlayerInventory(true)
        title = Component.literal("Suit 바자 — 정산함 & 거래 내역")
        renderLoading()
    }

    override fun onOpen() {
        super.onOpen()
        refreshAsync(bypassCooldown = false)
    }

    private fun renderLoading() {
        for (slot in 0 until 54) clearSlot(slot)
        setSlot(
            22,
            GuiElementBuilder(Items.CLOCK)
                .setName(Component.literal("정산 내역을 불러오는 중...").withStyle(ChatFormatting.YELLOW))
                .build()
        )
    }

    private fun refreshAsync(bypassCooldown: Boolean = false) {
        if (SuitCoreRuntime.isShuttingDown) {
            if (isOpen) close()
            return
        }
        val service = BazaarCoordinator.serviceOrNull()
        if (service == null) {
            viewer.sendSystemMessage(Component.literal("[바자] 서버 저장소가 아직 준비되지 않았습니다.").withStyle(ChatFormatting.RED))
            if (isOpen) close()
            return
        }
        val playerUuid = viewer.uuid
        if (!BazaarReadGuard.tryAcquireRead(
                playerUuid = playerUuid,
                bypassCooldown = bypassCooldown,
                bucket = BazaarReadGuard.ReadBucket.SETTLEMENT
            )
        ) {
            if (settlements.isEmpty()) {
                SuitUiSounds.playError(viewer)
                viewer.sendSystemMessage(Component.literal("[바자] 잠시 후 다시 시도하세요.").withStyle(ChatFormatting.YELLOW))
                if (isOpen) close()
            }
            return
        }
        val server = viewer.level().server
        val gen = ++refreshGeneration

        SuitCoreRuntime.ioScope.launch {
            try {
                val (rows, exactAvailableCount) = service.listSettlementsForInbox(playerUuid, limit = 225)
                BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, viewer) {
                    if (!isOpen || gen != refreshGeneration) return@runOnValidatedPlayer
                    settlements = rows
                    totalAvailableCount = exactAvailableCount
                    renderPage()
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to load BazaarSettlementGui for {}", playerUuid, ex)
                BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, viewer) {
                    if (!isOpen || gen != refreshGeneration) return@runOnValidatedPlayer
                    viewer.sendSystemMessage(Component.literal("[바자] 정산 내역을 불러오지 못했습니다.").withStyle(ChatFormatting.RED))
                    close()
                }
            } finally {
                BazaarReadGuard.releaseRead(playerUuid, BazaarReadGuard.ReadBucket.SETTLEMENT)
            }
        }
    }

    private fun renderPage() {
        for (slot in 0 until 54) clearSlot(slot)
        val pageSize = 45
        val totalPages = ((settlements.size + pageSize - 1) / pageSize).coerceAtLeast(1)
        page = page.coerceIn(0, totalPages - 1)

        val availableCount = totalAvailableCount
        title = Component.literal("정산함 (미수령 ${availableCount}건 | ${page + 1}/$totalPages)")

        val start = page * pageSize
        val end = minOf(start + pageSize, settlements.size)
        val slice = if (start < end) settlements.subList(start, end) else emptyList()
        if (slice.isEmpty()) {
            setSlot(
                22,
                GuiElementBuilder(Items.PAPER)
                    .setName(Component.literal("정산 내역이 없습니다.").withStyle(ChatFormatting.GRAY))
                    .build()
            )
        } else {
            slice.forEachIndexed { idx, record ->
                setSlot(idx, buildSettlementElement(record))
            }
        }

        SuitGuiLayout.renderBottomBar(
            gui = this,
            page = page,
            totalPages = totalPages,
            backLabel = "바자 마켓으로",
            onBack = {
                SuitUiSounds.playClick(viewer)
                BazaarMarketGui.openFor(viewer)
            },
            extraLeft = GuiElementBuilder(if (availableCount > 0) Items.EMERALD_BLOCK else Items.COAL_BLOCK)
                .setName(Component.literal("모두 수령 (${availableCount}건)").withStyle(if (availableCount > 0) ChatFormatting.GREEN else ChatFormatting.GRAY))
                .addLoreLine(Component.literal("수령 가능한 코인·아이템 정산을 한 번에 수령합니다.").withStyle(ChatFormatting.GRAY))
                .apply {
                    if (availableCount > 0) glow()
                }
                .setCallback(Runnable {
                    SuitUiSounds.playClick(viewer)
                    BazaarCoordinator.claimAllSettlements(viewer) {
                        if (isOpen) refreshAsync(bypassCooldown = true)
                    }
                }),
            onPrev = {
                SuitUiSounds.playClick(viewer)
                page--
                renderPage()
            },
            onNext = {
                SuitUiSounds.playClick(viewer)
                page++
                renderPage()
            },
            extraRight = GuiElementBuilder(Items.SUNFLOWER)
                .setName(Component.literal("새로고침").withStyle(ChatFormatting.YELLOW))
                .setCallback(Runnable {
                    SuitUiSounds.playClick(viewer)
                    refreshAsync()
                }),
            onClose = {
                SuitUiSounds.playClick(viewer)
                close()
            }
        )
    }

    private fun buildSettlementElement(record: BazaarSettlementRecord) =
        run {
            val iconItem = when (record.kind) {
                SettlementKind.COIN -> Items.GOLD_INGOT
                SettlementKind.ITEM -> record.itemId?.let { BazaarItemResolver.resolveItem(it) } ?: Items.CHEST
            }

            val titleText = when (record.kind) {
                SettlementKind.COIN -> "#${record.id} 코인 +${String.format("%,d", record.coinAmount)}"
                SettlementKind.ITEM -> "#${record.id} ${record.itemId ?: "아이템"} x${record.itemAmount}"
            }

            val (statusColor, statusLabel) = when (record.status) {
                SettlementStatus.AVAILABLE -> ChatFormatting.GREEN to "수령 가능"
                SettlementStatus.DELIVERING -> ChatFormatting.YELLOW to "지급 확인 중"
                SettlementStatus.DELIVERED -> ChatFormatting.GRAY to "수령 완료"
            }

            val reasonLabel = when (record.reason) {
                SettlementReason.MAKER_SELL_PROCEEDS -> "지정가 매도 대금"
                SettlementReason.MAKER_BUY_ITEMS -> "지정가 매수 물품"
                SettlementReason.CANCEL_BUY_REFUND -> "매수 주문 취소 환불"
                SettlementReason.CANCEL_SELL_RETURN -> "매도 주문 취소 반환"
                SettlementReason.EXPIRE_BUY_REFUND -> "기간 만료 매수 환불"
                SettlementReason.EXPIRE_SELL_RETURN -> "기간 만료 매도 반환"
                SettlementReason.PRICE_IMPROVEMENT_REFUND -> "단가 차액 환불"
                SettlementReason.INSTANT_BUY_REMAINDER -> "즉시 구매 미지급분"
                SettlementReason.INSTANT_SELL_RETURN -> "즉시 판매 미거래 반환"
            }

            val builder = GuiElementBuilder(iconItem)
                .setName(Component.literal(titleText).withStyle(statusColor))
                .addLoreLine(Component.literal("상태: $statusLabel").withStyle(statusColor))
                .addLoreLine(Component.literal("사유: $reasonLabel").withStyle(ChatFormatting.AQUA))
                .addLoreLine(
                    Component.literal("참조: 주문 #${record.orderId ?: "-"} / 거래 #${record.tradeId ?: "-"}")
                        .withStyle(ChatFormatting.GRAY)
                )
                .addLoreLine(
                    Component.literal("시각: ${BazaarMarketGui.KST_TIMESTAMP_FORMATTER.format(record.createdAt)}")
                        .withStyle(ChatFormatting.DARK_GRAY)
                )

            if (record.kind == SettlementKind.ITEM && record.initialItemAmount != record.itemAmount) {
                builder.addLoreLine(
                    Component.literal("원본 수량: ${record.initialItemAmount}개 (분할 원본: #${record.parentSettlementId ?: "-"})")
                        .withStyle(ChatFormatting.DARK_GRAY)
                )
            }

            if (record.status == SettlementStatus.AVAILABLE) {
                builder.glow()
                builder.addLoreLine(Component.literal("클릭하여 수령").withStyle(ChatFormatting.YELLOW))
                builder.setCallback(Runnable {
                    SuitUiSounds.playClick(viewer)
                    BazaarCoordinator.claimSingleSettlement(viewer, record.id) {
                        if (isOpen) refreshAsync(bypassCooldown = true)
                    }
                })
            } else if (record.status == SettlementStatus.DELIVERING) {
                builder.addLoreLine(Component.literal("지급 처리 확인 중 (자동 재지급 금지)").withStyle(ChatFormatting.RED))
            } else {
                builder.addLoreLine(Component.literal("수령 완료 기록").withStyle(ChatFormatting.DARK_GRAY))
            }

            builder.build()
        }

    companion object {
        fun openFor(player: ServerPlayer) {
            if (SuitCoreRuntime.isShuttingDown) {
                player.sendSystemMessage(Component.literal("[바자] 서버 종료 중에는 정산함을 열 수 없습니다.").withStyle(ChatFormatting.RED))
                return
            }
            if (!ServerSessionGuard.isLivePlayer(player)) return
            if (BazaarCoordinator.serviceOrNull() == null) {
                player.sendSystemMessage(Component.literal("[바자] 서버 저장소가 아직 준비되지 않았습니다.").withStyle(ChatFormatting.RED))
                return
            }
            SuitGuiApi.prepareGuiOpen(player, "bazaar_settlement")
            BazaarSettlementGui(player).open()
        }
    }
}

