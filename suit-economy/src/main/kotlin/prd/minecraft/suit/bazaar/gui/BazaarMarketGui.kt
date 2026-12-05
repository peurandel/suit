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
import prd.minecraft.suit.bazaar.BazaarCoordinator
import prd.minecraft.suit.bazaar.BazaarItemRecord
import prd.minecraft.suit.bazaar.BazaarItemResolver
import prd.minecraft.suit.bazaar.BazaarReadGuard
import prd.minecraft.suit.bazaar.OrderBookSummary
import prd.minecraft.suit.thread.ServerSessionGuard
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * Server-side sgui Bazaar Market UI (`/bazaar`).
 * Loads active items and order-book summaries asynchronously on SuitCoreRuntime.ioScope (INV-THR-001)
 * and renders/opens strictly on the server thread after revalidating player session (INV-THR-002, INV-THR-003).
 */
class BazaarMarketGui private constructor(
    private val viewer: ServerPlayer
) : SimpleGui(MenuType.GENERIC_9x6, viewer, false) {

    private var entries: List<Pair<BazaarItemRecord, OrderBookSummary>> = emptyList()
    private var selectedItem: Pair<BazaarItemRecord, OrderBookSummary>? = null
    private var page: Int = 0
    private var refreshGeneration: Long = 0L

    init {
        title = Component.literal("Suit Bazaar - 마켓")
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
                .setName(Component.literal("마켓 데이터를 불러오는 중...").withStyle(ChatFormatting.YELLOW))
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
            viewer.sendSystemMessage(Component.literal("[Bazaar] 데이터베이스가 아직 준비되지 않았습니다."))
            if (isOpen) close()
            return
        }
        val nowMs = BazaarReadGuard.monotonicMillis()
        // M-07 / BUG-06: Serve brief TTL market summary cache directly without consuming a DB connection.
        if (!bypassCooldown) {
            val cached = BazaarReadGuard.getCachedMarketSnapshot(nowMs)
            if (cached != null) {
                val liveSelectedId = selectedItem?.first?.itemId
                entries = cached
                selectedItem = liveSelectedId?.let { id -> cached.firstOrNull { it.first.itemId == id } }
                renderCurrentView()
                return
            }
        }
        val playerUuid = viewer.uuid
        if (!BazaarReadGuard.tryAcquireRead(
                playerUuid = playerUuid,
                nowMs = nowMs,
                bypassCooldown = bypassCooldown,
                bucket = BazaarReadGuard.ReadBucket.MARKET
            )
        ) {
            if (entries.isEmpty()) {
                viewer.sendSystemMessage(Component.literal("[Bazaar] 잠시 후 다시 시도하세요 (조회 쿨다운)."))
                if (isOpen) close()
            }
            return
        }
        val server = viewer.level().server
        val gen = ++refreshGeneration

        SuitCoreRuntime.ioScope.launch {
            try {
                // BUG-06 / OPT-04: Global single-flight coalescing + single LEFT JOIN GROUP BY read-only query.
                val withSummaries = BazaarReadGuard.loadOrFetchMarketSnapshot(bypassCache = bypassCooldown) {
                    service.listActiveItemsWithOrderBookSummaries()
                }
                BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, viewer) {
                    if (!isOpen || gen != refreshGeneration) return@runOnValidatedPlayer
                    val liveSelectedId = selectedItem?.first?.itemId
                    entries = withSummaries
                    selectedItem = liveSelectedId?.let { id -> withSummaries.firstOrNull { it.first.itemId == id } }
                    renderCurrentView()
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to load BazaarMarketGui for {}", playerUuid, ex)
                BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, viewer) {
                    if (!isOpen || gen != refreshGeneration) return@runOnValidatedPlayer
                    viewer.sendSystemMessage(Component.literal("[Bazaar] 마켓 정보를 불러오지 못했습니다."))
                    close()
                }
            } finally {
                BazaarReadGuard.releaseRead(playerUuid, BazaarReadGuard.ReadBucket.MARKET)
            }
        }
    }

    private fun renderCurrentView() {
        val focused = selectedItem
        if (focused != null) {
            renderItemTradeView(focused.first, focused.second)
        } else {
            renderCatalogView()
        }
    }

    private fun renderCatalogView() {
        for (slot in 0 until 54) clearSlot(slot)

        val pageSize = 45
        val totalPages = ((entries.size + pageSize - 1) / pageSize).coerceAtLeast(1)
        page = page.coerceIn(0, totalPages - 1)
        title = Component.literal("Suit Bazaar - 마켓 (페이지 ${page + 1}/$totalPages)")
        val start = page * pageSize
        val end = minOf(start + pageSize, entries.size)
        val slice = if (start < end) entries.subList(start, end) else emptyList()

        if (slice.isEmpty()) {
            setSlot(
                22,
                GuiElementBuilder(Items.BARRIER)
                    .setName(Component.literal("등록된 바자 품목이 없습니다.").withStyle(ChatFormatting.RED))
                    .addLoreLine(Component.literal("관리자: /bazaar admin register <item> <name>").withStyle(ChatFormatting.GRAY))
                    .build()
            )
        } else {
            slice.forEachIndexed { idx, (item, summary) ->
                val iconItem = BazaarItemResolver.resolveItem(item.itemId) ?: Items.PAPER
                val buyText = summary.bestBuyPrice?.let { "$it 코인 (${summary.totalBuyVolume}개)" } ?: "주문 없음"
                val sellText = summary.bestSellPrice?.let { "$it 코인 (${summary.totalSellVolume}개)" } ?: "매물 없음"

                setSlot(
                    idx,
                    GuiElementBuilder(iconItem)
                        .setName(Component.literal(item.displayName).withStyle(ChatFormatting.AQUA))
                        .addLoreLine(Component.literal("ID: ${item.itemId}").withStyle(ChatFormatting.DARK_GRAY))
                        .addLoreLine(Component.literal("카테고리: ${item.category}").withStyle(ChatFormatting.GRAY))
                        .addLoreLine(Component.literal("최저 매도가 (즉시구매): $sellText").withStyle(ChatFormatting.GREEN))
                        .addLoreLine(Component.literal("최고 매수가 (즉시판매): $buyText").withStyle(ChatFormatting.GOLD))
                        .addLoreLine(Component.literal("클릭하여 빠른 거래 열기").withStyle(ChatFormatting.YELLOW))
                        .setCallback(Runnable {
                            selectedItem = item to summary
                            renderCurrentView()
                        })
                        .build()
                )
            }
        }

        renderBottomBar(totalPages = totalPages, inDetailView = false)
    }

    private fun renderItemTradeView(item: BazaarItemRecord, summary: OrderBookSummary) {
        for (slot in 0 until 54) clearSlot(slot)
        title = Component.literal("Suit Bazaar - ${item.displayName}")

        val iconItem = BazaarItemResolver.resolveItem(item.itemId) ?: Items.PAPER
        val buyText = summary.bestBuyPrice?.let { "$it 코인 (${summary.totalBuyVolume}개)" } ?: "주문 없음"
        val sellText = summary.bestSellPrice?.let { "$it 코인 (${summary.totalSellVolume}개)" } ?: "매물 없음"

        // Center item summary card
        setSlot(
            13,
            GuiElementBuilder(iconItem)
                .setName(Component.literal(item.displayName).withStyle(ChatFormatting.AQUA))
                .addLoreLine(Component.literal("ID: ${item.itemId}").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("최저 매도가 (즉시구매): $sellText").withStyle(ChatFormatting.GREEN))
                .addLoreLine(Component.literal("최고 매수가 (즉시판매): $buyText").withStyle(ChatFormatting.GOLD))
                .addLoreLine(Component.literal("지정가 주문: /bazaar order buy|sell ${item.itemId} <수량> <단가>").withStyle(ChatFormatting.DARK_GRAY))
                .build()
        )

        // Instant Buy buttons (x1, x16, x64) with M-2 slippage protection cap
        val buyCap = summary.bestSellPrice?.let { computeBuySlippageCap(it) }
        for ((qty, slot) in BUY_AMOUNTS) {
            val builder = if (buyCap != null) {
                GuiElementBuilder(Items.EMERALD, qty.coerceAtMost(64))
                    .setName(Component.literal("즉시 구매 x$qty").withStyle(ChatFormatting.GREEN))
                    .addLoreLine(Component.literal("최저 매도가: $sellText").withStyle(ChatFormatting.GRAY))
                    .addLoreLine(Component.literal("슬리피지 보호 상한: 최대 $buyCap 코인/개 (+5%)").withStyle(ChatFormatting.YELLOW))
                    .addLoreLine(Component.literal("36칸 인벤토리 수용량 사전 검사 적용").withStyle(ChatFormatting.DARK_GRAY))
                    .setCallback(Runnable {
                        BazaarCoordinator.instantBuy(viewer, item.itemId, qty, maxUnitPrice = buyCap) {
                            if (isOpen) refreshAsync(bypassCooldown = true)
                        }
                    })
            } else {
                GuiElementBuilder(Items.GLASS_PANE, qty.coerceAtMost(64))
                    .setName(Component.literal("즉시 구매 x$qty (매물 없음)").withStyle(ChatFormatting.DARK_GRAY))
                    .addLoreLine(Component.literal("현재 활성 매도 주문이 없습니다.").withStyle(ChatFormatting.GRAY))
            }
            setSlot(slot, builder.build())
        }

        // Instant Sell buttons (x1, x16, x64) with M-2 slippage protection floor
        val sellFloor = summary.bestBuyPrice?.let { computeSellSlippageFloor(it) }
        for ((qty, slot) in SELL_AMOUNTS) {
            val builder = if (sellFloor != null) {
                GuiElementBuilder(Items.GOLD_INGOT, qty.coerceAtMost(64))
                    .setName(Component.literal("즉시 판매 x$qty").withStyle(ChatFormatting.GOLD))
                    .addLoreLine(Component.literal("최고 매수가: $buyText").withStyle(ChatFormatting.GRAY))
                    .addLoreLine(Component.literal("슬리피지 보호 하한: 최소 $sellFloor 코인/개 (-5%)").withStyle(ChatFormatting.YELLOW))
                    .addLoreLine(Component.literal("체결분만 소비, 미체결분 즉시 반환").withStyle(ChatFormatting.DARK_GRAY))
                    .setCallback(Runnable {
                        BazaarCoordinator.instantSell(viewer, item.itemId, qty, minUnitPrice = sellFloor) {
                            if (isOpen) refreshAsync(bypassCooldown = true)
                        }
                    })
            } else {
                GuiElementBuilder(Items.GLASS_PANE, qty.coerceAtMost(64))
                    .setName(Component.literal("즉시 판매 x$qty (매수 주문 없음)").withStyle(ChatFormatting.DARK_GRAY))
                    .addLoreLine(Component.literal("현재 활성 매수 주문이 없습니다.").withStyle(ChatFormatting.GRAY))
            }
            setSlot(slot, builder.build())
        }

        renderBottomBar(totalPages = 1, inDetailView = true)
    }

    private fun renderBottomBar(totalPages: Int, inDetailView: Boolean) {
        if (inDetailView) {
            setSlot(
                45,
                GuiElementBuilder(Items.ARROW)
                    .setName(Component.literal("목록으로 돌아가기").withStyle(ChatFormatting.YELLOW))
                    .setCallback(Runnable {
                        selectedItem = null
                        renderCurrentView()
                    })
                    .build()
            )
        } else if (page > 0) {
            setSlot(
                45,
                GuiElementBuilder(Items.ARROW)
                    .setName(Component.literal("이전 페이지").withStyle(ChatFormatting.YELLOW))
                    .setCallback(Runnable {
                        page--
                        renderCurrentView()
                    })
                    .build()
            )
        }

        setSlot(
            48,
            GuiElementBuilder(Items.CHEST)
                .setName(Component.literal("정산함 / 거래 내역 열기").withStyle(ChatFormatting.AQUA))
                .addLoreLine(Component.literal("/bazaar history").withStyle(ChatFormatting.GRAY))
                .setCallback(Runnable {
                    BazaarSettlementGui.openFor(viewer)
                })
                .build()
        )

        setSlot(
            49,
            GuiElementBuilder(Items.SUNFLOWER)
                .setName(Component.literal("새로고침").withStyle(ChatFormatting.GREEN))
                .setCallback(Runnable {
                    refreshAsync()
                })
                .build()
        )

        setSlot(
            50,
            GuiElementBuilder(Items.BARRIER)
                .setName(Component.literal("닫기").withStyle(ChatFormatting.RED))
                .setCallback(Runnable { close() })
                .build()
        )

        if (!inDetailView && page + 1 < totalPages) {
            setSlot(
                53,
                GuiElementBuilder(Items.ARROW)
                    .setName(Component.literal("다음 페이지").withStyle(ChatFormatting.YELLOW))
                    .setCallback(Runnable {
                        page++
                        renderCurrentView()
                    })
                    .build()
            )
        }
    }

    companion object {
        private val BUY_SLIPPAGE_FACTOR = BigDecimal("1.05")
        private val SELL_SLIPPAGE_FACTOR = BigDecimal("0.95")
        private val BUY_AMOUNTS = listOf(1 to 20, 16 to 21, 64 to 22)
        private val SELL_AMOUNTS = listOf(1 to 29, 16 to 30, 64 to 31)

        internal val TIMESTAMP_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss 'UTC'").withZone(ZoneOffset.UTC)

        fun computeBuySlippageCap(displayedBestSell: Long): Long {
            require(displayedBestSell > 0L) { "displayedBestSell must be positive" }
            val scaled = BigDecimal.valueOf(displayedBestSell)
                .multiply(BUY_SLIPPAGE_FACTOR)
                .setScale(0, RoundingMode.CEILING)
            return if (scaled > BigDecimal.valueOf(Long.MAX_VALUE)) Long.MAX_VALUE
            else scaled.toLong().coerceAtLeast(displayedBestSell)
        }

        fun computeSellSlippageFloor(displayedBestBuy: Long): Long {
            require(displayedBestBuy > 0L) { "displayedBestBuy must be positive" }
            val scaled = BigDecimal.valueOf(displayedBestBuy)
                .multiply(SELL_SLIPPAGE_FACTOR)
                .setScale(0, RoundingMode.FLOOR)
            return scaled.toLong().coerceIn(1L, displayedBestBuy)
        }

        fun openFor(player: ServerPlayer) {
            if (SuitCoreRuntime.isShuttingDown) {
                player.sendSystemMessage(Component.literal("[Bazaar] 서버 종료 중에는 마켓을 열 수 없습니다."))
                return
            }
            if (!ServerSessionGuard.isLivePlayer(player)) return
            if (BazaarCoordinator.serviceOrNull() == null) {
                player.sendSystemMessage(Component.literal("[Bazaar] 데이터베이스가 아직 준비되지 않았습니다."))
                return
            }
            SuitGuiApi.prepareGuiOpen(player, "bazaar_market")
            BazaarMarketGui(player).open()
        }
    }
}
