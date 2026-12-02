package prd.minecraft.suit.gui

import eu.pb4.sgui.api.elements.GuiElementBuilder
import eu.pb4.sgui.api.gui.SimpleGui
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.minecraft.ChatFormatting
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.inventory.MenuType
import net.minecraft.world.item.Items
import prd.minecraft.suit.Suit
import prd.minecraft.suit.bazaar.BazaarCoordinator
import prd.minecraft.suit.bazaar.BazaarItemResolver
import prd.minecraft.suit.bazaar.BazaarSettlementRecord
import prd.minecraft.suit.bazaar.SettlementKind
import prd.minecraft.suit.bazaar.SettlementStatus
import prd.minecraft.suit.exosuit.SuitCombatModeController

/**
 * Server-side sgui Settlement Inbox / Trade Log UI (`/bazaar history`).
 *
 * UX Spec (`.agent/specs/feature_bazaar_consistency.md`):
 * - Displays item, quantity/coins, reason, order/trade reference, timestamp, and state.
 * - Completed (DELIVERED) entries remain visible as history.
 * - Clicking an AVAILABLE entry claims that single entry; dedicated button claims all deliverable entries.
 */
class BazaarSettlementGui private constructor(
    private val viewer: ServerPlayer
) : SimpleGui(MenuType.GENERIC_9x6, viewer, false) {

    private var settlements: List<BazaarSettlementRecord> = emptyList()
    private var page: Int = 0
    private var refreshGeneration: Long = 0L
    private var lastRefreshMs: Long = 0L

    init {
        title = Component.literal("Suit Bazaar - 정산함 & 거래 내역")
        renderLoading()
        refreshAsync(bypassCooldown = true)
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
        val nowMs = System.currentTimeMillis()
        if (!bypassCooldown && (nowMs - lastRefreshMs) < REFRESH_COOLDOWN_MS) {
            return
        }
        lastRefreshMs = nowMs

        val service = BazaarCoordinator.serviceOrNull()
        if (service == null) {
            viewer.sendSystemMessage(Component.literal("[Bazaar] 데이터베이스가 아직 준비되지 않았습니다."))
            if (isOpen) close()
            return
        }
        val server = viewer.level().server
        val playerUuid = viewer.uuid
        val gen = ++refreshGeneration

        Suit.ioScope.launch {
            try {
                val rows = service.listSettlementsForOwner(playerUuid, newestFirst = true, limit = 225)
                BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, viewer) {
                    if (!isOpen || gen != refreshGeneration) return@runOnValidatedPlayer
                    settlements = rows
                    renderPage()
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                Suit.logger.error("Failed to load BazaarSettlementGui for {}", playerUuid, ex)
                BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, viewer) {
                    if (!isOpen || gen != refreshGeneration) return@runOnValidatedPlayer
                    viewer.sendSystemMessage(Component.literal("[Bazaar] 정산 내역을 불러오지 못했습니다."))
                    close()
                }
            }
        }
    }

    private fun renderPage() {
        for (slot in 0 until 54) clearSlot(slot)
        val pageSize = 45
        val totalPages = ((settlements.size + pageSize - 1) / pageSize).coerceAtLeast(1)
        page = page.coerceIn(0, totalPages - 1)

        val availableCount = settlements.count { it.status == SettlementStatus.AVAILABLE }
        title = Component.literal("정산함 (미수령 ${availableCount}건 | ${page + 1}/$totalPages)")

        val slice = settlements.drop(page * pageSize).take(pageSize)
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

        if (page > 0) {
            setSlot(
                45,
                GuiElementBuilder(Items.ARROW)
                    .setName(Component.literal("이전 페이지").withStyle(ChatFormatting.YELLOW))
                    .setCallback(Runnable {
                        page--
                        renderPage()
                    })
                    .build()
            )
        }

        setSlot(
            47,
            GuiElementBuilder(Items.EMERALD_BLOCK)
                .setName(Component.literal("모두 수령 (${availableCount}건)").withStyle(ChatFormatting.GREEN))
                .addLoreLine(Component.literal("현재 수령 가능한 모든 코인·아이템 정산을 수령합니다.").withStyle(ChatFormatting.GRAY))
                .setCallback(Runnable {
                    BazaarCoordinator.claimAllSettlements(viewer) {
                        if (isOpen) refreshAsync(bypassCooldown = true)
                    }
                })
                .build()
        )

        setSlot(
            49,
            GuiElementBuilder(Items.SUNFLOWER)
                .setName(Component.literal("새로고침").withStyle(ChatFormatting.YELLOW))
                .setCallback(Runnable { refreshAsync() })
                .build()
        )

        setSlot(
            51,
            GuiElementBuilder(Items.COMPASS)
                .setName(Component.literal("마켓으로 이동").withStyle(ChatFormatting.AQUA))
                .setCallback(Runnable { BazaarMarketGui.openFor(viewer) })
                .build()
        )

        if (page + 1 < totalPages) {
            setSlot(
                53,
                GuiElementBuilder(Items.ARROW)
                    .setName(Component.literal("다음 페이지").withStyle(ChatFormatting.YELLOW))
                    .setCallback(Runnable {
                        page++
                        renderPage()
                    })
                    .build()
            )
        }
    }

    private fun buildSettlementElement(record: BazaarSettlementRecord) =
        run {
            val iconItem = when (record.kind) {
                SettlementKind.COIN -> Items.GOLD_INGOT
                SettlementKind.ITEM -> record.itemId?.let { BazaarItemResolver.resolveItem(it) } ?: Items.CHEST
            }

            val titleText = when (record.kind) {
                SettlementKind.COIN -> "#${record.id} 코인 +${record.coinAmount}"
                SettlementKind.ITEM -> "#${record.id} ${record.itemId ?: "item"} x${record.itemAmount}"
            }

            val statusColor = when (record.status) {
                SettlementStatus.AVAILABLE -> ChatFormatting.GREEN
                SettlementStatus.DELIVERING -> ChatFormatting.YELLOW
                SettlementStatus.DELIVERED -> ChatFormatting.GRAY
            }

            val builder = GuiElementBuilder(iconItem)
                .setName(Component.literal(titleText).withStyle(statusColor))
                .addLoreLine(Component.literal("상태: ${record.status}").withStyle(statusColor))
                .addLoreLine(Component.literal("사유: ${record.reason}").withStyle(ChatFormatting.AQUA))
                .addLoreLine(
                    Component.literal("참조: 주문 #${record.orderId ?: "-"} / 체결 #${record.tradeId ?: "-"}")
                        .withStyle(ChatFormatting.GRAY)
                )
                .addLoreLine(
                    Component.literal("시각: ${BazaarMarketGui.TIMESTAMP_FORMATTER.format(record.createdAt)}")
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
                    BazaarCoordinator.claimSingleSettlement(viewer, record.id) {
                        if (isOpen) refreshAsync(bypassCooldown = true)
                    }
                })
            } else if (record.status == SettlementStatus.DELIVERING) {
                builder.addLoreLine(Component.literal("지급 처리 중 (자동 재지급 금지)").withStyle(ChatFormatting.RED))
            } else {
                builder.addLoreLine(Component.literal("수령 완료 기록").withStyle(ChatFormatting.DARK_GRAY))
            }

            builder.build()
        }

    companion object {
        private const val REFRESH_COOLDOWN_MS: Long = 1_000L

        fun openFor(player: ServerPlayer) {
            if (SuitCombatModeController.isInCombatMode(player.uuid)) {
                SuitCombatModeController.exitCombatMode(player, notify = false)
            }
            BazaarSettlementGui(player).open()
        }
    }
}

