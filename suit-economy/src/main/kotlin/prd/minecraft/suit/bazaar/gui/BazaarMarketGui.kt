package prd.minecraft.suit.bazaar.gui

import eu.pb4.sgui.api.ClickType
import eu.pb4.sgui.api.elements.GuiElementBuilder
import eu.pb4.sgui.api.gui.SimpleGui
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.minecraft.ChatFormatting
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.inventory.MenuType
import net.minecraft.world.item.Item
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import prd.minecraft.suit.bazaar.BazaarCoordinator
import prd.minecraft.suit.bazaar.BazaarItemRecord
import prd.minecraft.suit.bazaar.BazaarItemResolver
import prd.minecraft.suit.bazaar.BazaarReadGuard
import prd.minecraft.suit.bazaar.OrderBookSummary
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.gui.SuitGuiApi
import prd.minecraft.suit.core.gui.SuitSignInputGui
import prd.minecraft.suit.core.inventory.InventoryDelivery
import prd.minecraft.suit.thread.ServerSessionGuard
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

data class GuiPageWindow<T>(
    val items: List<T>,
    val page: Int,
    val totalPages: Int
)

/**
 * Server-side sgui Bazaar Market UI (`/bazaar`).
 *
 * - Hypixel-style 9x6 catalog: dynamic left-column category tabs (scrollable by page) +
 *   7x5 right item grid (scrollable by page) + shared `SuitSignInputGui` search.
 * - Instant Trade detail: `x1 / x64 / x128 / x256 / custom SignGui` for Buy & Sell plus
 *   `Sell All Owned` for instant sell, preserving ±5% slippage guards and `INV-INST-001 ~ 005`.
 * - Loads market summaries asynchronously on `SuitCoreRuntime.ioScope` (`INV-THR-001`) and
 *   renders strictly on the server thread after session validation (`INV-THR-002`, `INV-THR-003`).
 */
class BazaarMarketGui private constructor(
    private val viewer: ServerPlayer,
    initialCategory: String = CATEGORY_ALL,
    initialCategoryPage: Int = 0,
    initialSearchQuery: String = "",
    initialItemPage: Int = 0,
    private val initialSelectedItemId: String? = null
) : SimpleGui(MenuType.GENERIC_9x6, viewer, false) {

    private var entries: List<Pair<BazaarItemRecord, OrderBookSummary>> = emptyList()
    private var selectedCategory: String = initialCategory
    private var categoryPage: Int = initialCategoryPage
    private var searchQuery: String = initialSearchQuery
    private var itemPage: Int = initialItemPage
    private var selectedItem: Pair<BazaarItemRecord, OrderBookSummary>? = null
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

    private fun applyLoadedEntries(loaded: List<Pair<BazaarItemRecord, OrderBookSummary>>) {
        val targetItemId = selectedItem?.first?.itemId ?: initialSelectedItemId
        entries = loaded
        selectedItem = targetItemId?.let { id -> loaded.firstOrNull { it.first.itemId == id } }
        val categories = extractCategories(loaded)
        if (selectedCategory != CATEGORY_ALL && categories.none { it.equals(selectedCategory, ignoreCase = true) }) {
            selectedCategory = CATEGORY_ALL
            categoryPage = 0
        }
        renderCurrentView()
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
        if (!bypassCooldown) {
            val cached = BazaarReadGuard.getCachedMarketSnapshot(nowMs)
            if (cached != null) {
                applyLoadedEntries(cached)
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
                val withSummaries = BazaarReadGuard.loadOrFetchMarketSnapshot(bypassCache = bypassCooldown) {
                    service.listActiveItemsWithOrderBookSummaries()
                }
                BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, viewer) {
                    if (!isOpen || gen != refreshGeneration) return@runOnValidatedPlayer
                    applyLoadedEntries(withSummaries)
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

        val categories = extractCategories(entries)
        val catWindow = pageSlice(categories, categoryPage, CATEGORIES_PER_PAGE)
        categoryPage = catWindow.page

        val filtered = filterEntries(entries, selectedCategory, searchQuery)
        val itemWindow = pageSlice(filtered, itemPage, ITEMS_PER_PAGE)
        itemPage = itemWindow.page

        val searchTag = if (searchQuery.isNotBlank()) " | 검색:$searchQuery" else ""
        val catDisplay = categoryDisplayName(selectedCategory)
        title = Component.literal("Bazaar - $catDisplay$searchTag (${itemWindow.page + 1}/${itemWindow.totalPages})")

        // Col 0: dynamic scrollable category tabs (slots 0, 9, 18, 27, 36)
        catWindow.items.forEachIndexed { idx, catKey ->
            val slot = CATEGORY_SLOTS[idx]
            val selected = catKey.equals(selectedCategory, ignoreCase = true)
            val count = if (catKey == CATEGORY_ALL) entries.size else entries.count { it.first.category.equals(catKey, ignoreCase = true) }
            val builder = GuiElementBuilder(categoryIconFor(catKey))
                .setName(
                    Component.literal(categoryDisplayName(catKey))
                        .withStyle(if (selected) ChatFormatting.AQUA else ChatFormatting.WHITE)
                )
                .addLoreLine(Component.literal("등록 품목: ${count}종").withStyle(ChatFormatting.GRAY))
                .addLoreLine(
                    Component.literal(if (selected) "현재 선택됨" else "클릭하여 필터 적용")
                        .withStyle(if (selected) ChatFormatting.GREEN else ChatFormatting.YELLOW)
                )
                .setCallback(Runnable {
                    selectedCategory = catKey
                    itemPage = 0
                    renderCatalogView()
                })
            if (selected) builder.glow()
            setSlot(slot, builder.build())
        }

        // Col 1: vertical divider pane (slots 1, 10, 19, 28, 37)
        val divider = GuiElementBuilder(Items.GLASS_PANE)
            .setName(Component.literal("카테고리: $catDisplay").withStyle(ChatFormatting.DARK_GRAY))
            .build()
        for (slot in DIVIDER_SLOTS) setSlot(slot, divider)

        // Cols 2..8 x Rows 0..4: 35-slot filtered item grid
        if (itemWindow.items.isEmpty()) {
            setSlot(
                23,
                GuiElementBuilder(Items.BARRIER)
                    .setName(
                        Component.literal(
                            if (searchQuery.isNotBlank()) "검색 결과가 없습니다: '$searchQuery'"
                            else "표시할 바자 품목이 없습니다."
                        ).withStyle(ChatFormatting.RED)
                    )
                    .addLoreLine(
                        Component.literal(
                            if (searchQuery.isNotBlank()) "하단 검색 버튼 우클릭으로 검색어를 초기화하세요."
                            else "관리자: /bazaar admin register <item> <name> [category]"
                        ).withStyle(ChatFormatting.GRAY)
                    )
                    .build()
            )
        } else {
            itemWindow.items.forEachIndexed { idx, (item, summary) ->
                val guiSlot = ITEM_GRID_SLOTS[idx]
                val iconItem = BazaarItemResolver.resolveItem(item.itemId) ?: Items.PAPER
                val buyText = summary.bestBuyPrice?.let { "$it 코인 (${summary.totalBuyVolume}개)" } ?: "주문 없음"
                val sellText = summary.bestSellPrice?.let { "$it 코인 (${summary.totalSellVolume}개)" } ?: "매물 없음"

                setSlot(
                    guiSlot,
                    GuiElementBuilder(iconItem)
                        .setName(Component.literal(item.displayName).withStyle(ChatFormatting.AQUA))
                        .addLoreLine(Component.literal("ID: ${item.itemId}").withStyle(ChatFormatting.DARK_GRAY))
                        .addLoreLine(Component.literal("카테고리: ${categoryDisplayName(item.category)}").withStyle(ChatFormatting.GRAY))
                        .addLoreLine(Component.literal("최저 매도가 (즉시구매): $sellText").withStyle(ChatFormatting.GREEN))
                        .addLoreLine(Component.literal("최고 매수가 (즉시판매): $buyText").withStyle(ChatFormatting.GOLD))
                        .addLoreLine(Component.literal("클릭하여 즉시 거래 열기").withStyle(ChatFormatting.YELLOW))
                        .setCallback(Runnable {
                            selectedItem = item to summary
                            renderCurrentView()
                        })
                        .build()
                )
            }
        }

        renderCatalogBottomBar(catWindow = catWindow, itemWindow = itemWindow)
    }

    private fun renderCatalogBottomBar(
        catWindow: GuiPageWindow<String>,
        itemWindow: GuiPageWindow<Pair<BazaarItemRecord, OrderBookSummary>>
    ) {
        // Slot 45: Category page scroll (Left = next, Right = previous)
        val catHasMultiple = catWindow.totalPages > 1
        setSlot(
            45,
            GuiElementBuilder(if (catHasMultiple) Items.SPECTRAL_ARROW else Items.GLASS_PANE)
                .setName(
                    Component.literal("카테고리 페이지 (${catWindow.page + 1}/${catWindow.totalPages})")
                        .withStyle(if (catHasMultiple) ChatFormatting.AQUA else ChatFormatting.DARK_GRAY)
                )
                .addLoreLine(
                    Component.literal(
                        if (catHasMultiple) "좌클릭: 다음 카테고리 목록 | 우클릭: 이전 목록"
                        else "모든 카테고리가 현재 화면에 표시 중입니다."
                    ).withStyle(ChatFormatting.GRAY)
                )
                .setCallback { _, clickType, _, _ ->
                    if (!catHasMultiple) return@setCallback
                    categoryPage = if (clickType == ClickType.MOUSE_RIGHT || clickType == ClickType.MOUSE_RIGHT_SHIFT) {
                        if (categoryPage > 0) categoryPage - 1 else catWindow.totalPages - 1
                    } else {
                        (categoryPage + 1) % catWindow.totalPages
                    }
                    renderCatalogView()
                }
                .build()
        )

        // Slot 46: Item Search via shared SuitSignInputGui
        val searchBuilder = GuiElementBuilder(Items.OAK_SIGN)
            .setName(
                Component.literal(
                    if (searchQuery.isBlank()) "아이템 검색 (표지판 입력)"
                    else "검색 중: \"$searchQuery\""
                ).withStyle(if (searchQuery.isBlank()) ChatFormatting.YELLOW else ChatFormatting.GREEN)
            )
            .addLoreLine(Component.literal("좌클릭: 이름 또는 ID 검색어 입력").withStyle(ChatFormatting.GRAY))
            .addLoreLine(
                Component.literal(
                    if (searchQuery.isNotBlank()) "우클릭: 검색어 초기화" else "현재 선택 카테고리 내에서 검색합니다."
                ).withStyle(ChatFormatting.DARK_GRAY)
            )
            .setCallback { _, clickType, _, _ ->
                if (searchQuery.isNotBlank() && (clickType == ClickType.MOUSE_RIGHT || clickType == ClickType.MOUSE_RIGHT_SHIFT)) {
                    searchQuery = ""
                    itemPage = 0
                    renderCatalogView()
                } else {
                    openSearchSignPrompt()
                }
            }
        if (searchQuery.isNotBlank()) searchBuilder.glow()
        setSlot(46, searchBuilder.build())

        // Slot 47: Item previous page
        if (itemWindow.page > 0) {
            setSlot(
                47,
                GuiElementBuilder(Items.ARROW)
                    .setName(Component.literal("품목 이전 페이지 (${itemWindow.page}/${itemWindow.totalPages})").withStyle(ChatFormatting.YELLOW))
                    .setCallback(Runnable {
                        itemPage--
                        renderCatalogView()
                    })
                    .build()
            )
        }

        // Slot 48..50: Settlement, Refresh, Close
        renderSharedUtilityButtons()

        // Slot 51: Item next page
        if (itemWindow.page + 1 < itemWindow.totalPages) {
            setSlot(
                51,
                GuiElementBuilder(Items.ARROW)
                    .setName(Component.literal("품목 다음 페이지 (${itemWindow.page + 2}/${itemWindow.totalPages})").withStyle(ChatFormatting.YELLOW))
                    .setCallback(Runnable {
                        itemPage++
                        renderCatalogView()
                    })
                    .build()
            )
        }
    }

    private fun renderItemTradeView(item: BazaarItemRecord, summary: OrderBookSummary) {
        for (slot in 0 until 54) clearSlot(slot)
        title = Component.literal("Bazaar - ${item.displayName}")

        val resolvedItem = BazaarItemResolver.resolveItem(item.itemId)
        val iconItem = resolvedItem ?: Items.PAPER
        val templateStack = resolvedItem?.let { ItemStack(it, 1) } ?: ItemStack.EMPTY
        val ownedCount = if (!templateStack.isEmpty) InventoryDelivery.countMatching(viewer.inventory, templateStack) else 0
        val freeCapacity = if (!templateStack.isEmpty) InventoryDelivery.calculateCapacity(viewer.inventory, templateStack) else 0

        val buyText = summary.bestBuyPrice?.let { "$it 코인 (${summary.totalBuyVolume}개)" } ?: "주문 없음"
        val sellText = summary.bestSellPrice?.let { "$it 코인 (${summary.totalSellVolume}개)" } ?: "매물 없음"

        // Slot 13: Item summary card + live inventory holdings & capacity
        setSlot(
            13,
            GuiElementBuilder(iconItem)
                .setName(Component.literal(item.displayName).withStyle(ChatFormatting.AQUA))
                .addLoreLine(Component.literal("ID: ${item.itemId} | ${categoryDisplayName(item.category)}").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("최저 매도가 (즉시구매): $sellText").withStyle(ChatFormatting.GREEN))
                .addLoreLine(Component.literal("최고 매수가 (즉시판매): $buyText").withStyle(ChatFormatting.GOLD))
                .addLoreLine(Component.literal("내 보유량: ${ownedCount}개 | 구매 수용 가능: ${freeCapacity}개").withStyle(ChatFormatting.AQUA))
                .addLoreLine(Component.literal("지정가 주문: /bazaar order buy|sell ${item.itemId} <수량> <단가>").withStyle(ChatFormatting.DARK_GRAY))
                .build()
        )

        // Row 2: Instant Buy (x1, x64, x128, x256, custom SignGui)
        val buyCap = summary.bestSellPrice?.let { computeBuySlippageCap(it) }
        for ((qty, slot) in BUY_AMOUNTS) {
            val builder = if (buyCap != null) {
                GuiElementBuilder(Items.EMERALD, qty.coerceAtMost(64))
                    .setName(Component.literal("즉시 구매 x$qty").withStyle(ChatFormatting.GREEN))
                    .addLoreLine(Component.literal("최저 매도가: $sellText").withStyle(ChatFormatting.GRAY))
                    .addLoreLine(Component.literal("슬리피지 보호 상한: 최대 $buyCap 코인/개 (+5%)").withStyle(ChatFormatting.YELLOW))
                    .addLoreLine(Component.literal("36칸 인벤토리 수용량 사전 검사 적용 (현재 ${freeCapacity}개 가능)").withStyle(ChatFormatting.DARK_GRAY))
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

        // Slot 23: Instant Buy Custom Quantity via SuitSignInputGui
        setSlot(
            23,
            if (buyCap != null) {
                GuiElementBuilder(Items.OAK_SIGN)
                    .setName(Component.literal("즉시 구매 — 직접 수량 입력").withStyle(ChatFormatting.GREEN))
                    .addLoreLine(Component.literal("표지판에 원하는 구매 수량을 입력합니다.").withStyle(ChatFormatting.GRAY))
                    .addLoreLine(Component.literal("현재 36칸 수용 가능: 최대 ${freeCapacity}개").withStyle(ChatFormatting.AQUA))
                    .addLoreLine(Component.literal("슬리피지 보호 상한: 최대 $buyCap 코인/개 (+5%)").withStyle(ChatFormatting.YELLOW))
                    .setCallback(Runnable {
                        openCustomBuySignPrompt(item, buyCap, freeCapacity)
                    })
                    .build()
            } else {
                GuiElementBuilder(Items.GLASS_PANE)
                    .setName(Component.literal("즉시 구매 직접 입력 (매물 없음)").withStyle(ChatFormatting.DARK_GRAY))
                    .build()
            }
        )

        // Row 3: Instant Sell (x1, x64, x128, x256, custom SignGui, Sell All Owned)
        val sellFloor = summary.bestBuyPrice?.let { computeSellSlippageFloor(it) }
        for ((qty, slot) in SELL_AMOUNTS) {
            val builder = if (sellFloor != null) {
                GuiElementBuilder(Items.GOLD_INGOT, qty.coerceAtMost(64))
                    .setName(Component.literal("즉시 판매 x$qty").withStyle(ChatFormatting.GOLD))
                    .addLoreLine(Component.literal("최고 매수가: $buyText").withStyle(ChatFormatting.GRAY))
                    .addLoreLine(Component.literal("슬리피지 보호 하한: 최소 $sellFloor 코인/개 (-5%)").withStyle(ChatFormatting.YELLOW))
                    .addLoreLine(Component.literal("체결분만 소비, 미체결분 즉시 반환 (보유 ${ownedCount}개)").withStyle(ChatFormatting.DARK_GRAY))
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

        // Slot 32: Instant Sell Custom Quantity via SuitSignInputGui
        setSlot(
            32,
            if (sellFloor != null) {
                GuiElementBuilder(Items.OAK_SIGN)
                    .setName(Component.literal("즉시 판매 — 직접 수량 입력").withStyle(ChatFormatting.GOLD))
                    .addLoreLine(Component.literal("표지판에 원하는 판매 수량을 입력합니다.").withStyle(ChatFormatting.GRAY))
                    .addLoreLine(Component.literal("현재 인벤토리 보유량: ${ownedCount}개").withStyle(ChatFormatting.AQUA))
                    .addLoreLine(Component.literal("슬리피지 보호 하한: 최소 $sellFloor 코인/개 (-5%)").withStyle(ChatFormatting.YELLOW))
                    .setCallback(Runnable {
                        openCustomSellSignPrompt(item, sellFloor, ownedCount)
                    })
                    .build()
            } else {
                GuiElementBuilder(Items.GLASS_PANE)
                    .setName(Component.literal("즉시 판매 직접 입력 (매수 주문 없음)").withStyle(ChatFormatting.DARK_GRAY))
                    .build()
            }
        )

        // Slot 33: Sell All Owned
        setSlot(
            33,
            if (sellFloor != null && ownedCount > 0) {
                GuiElementBuilder(Items.GOLD_BLOCK)
                    .setName(Component.literal("보유 전량 즉시 판매 (${ownedCount}개)").withStyle(ChatFormatting.GOLD))
                    .addLoreLine(Component.literal("인벤토리의 모든 ${item.displayName}(${ownedCount}개)를 즉시 판매합니다.").withStyle(ChatFormatting.GRAY))
                    .addLoreLine(Component.literal("슬리피지 보호 하한: 최소 $sellFloor 코인/개 (-5%)").withStyle(ChatFormatting.YELLOW))
                    .addLoreLine(Component.literal("미체결 잔여분은 안전 반환됩니다 (INV-INST-005).").withStyle(ChatFormatting.DARK_GRAY))
                    .setCallback(Runnable {
                        // Re-count live inventory on click so stale UI counts never over-request.
                        val liveOwned = if (!templateStack.isEmpty) {
                            InventoryDelivery.countMatching(viewer.inventory, templateStack)
                        } else {
                            0
                        }
                        if (liveOwned <= 0) {
                            viewer.sendSystemMessage(
                                Component.literal("[Bazaar] 판매할 ${item.displayName} 아이템을 보유하고 있지 않습니다.")
                                    .withStyle(ChatFormatting.RED)
                            )
                            renderItemTradeView(item, summary)
                            return@Runnable
                        }
                        BazaarCoordinator.instantSell(viewer, item.itemId, liveOwned, minUnitPrice = sellFloor) {
                            if (isOpen) refreshAsync(bypassCooldown = true)
                        }
                    })
                    .build()
            } else {
                GuiElementBuilder(Items.GLASS_PANE)
                    .setName(
                        Component.literal(
                            if (sellFloor == null) "보유 전량 판매 (매수 주문 없음)" else "보유 전량 판매 (보유 0개)"
                        ).withStyle(ChatFormatting.DARK_GRAY)
                    )
                    .build()
            }
        )

        // Detail bottom bar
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
        renderSharedUtilityButtons()
    }

    private fun renderSharedUtilityButtons() {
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
    }

    private fun openSearchSignPrompt() {
        val cat = selectedCategory
        val catPg = categoryPage
        val prevQuery = searchQuery
        SuitSignInputGui.promptText(
            player = viewer,
            promptLines = listOf("▲▲▲▲▲▲▲▲▲▲", "검색어를 입력하세요", "(비우면 검색 해제)"),
            initialValue = prevQuery,
            maxLength = 32,
            onSubmit = { activePlayer, query ->
                reopen(activePlayer, cat, catPg, query, 0, null)
            },
            onCancel = { activePlayer ->
                reopen(activePlayer, cat, catPg, "", 0, null)
            }
        )
    }

    private fun openCustomBuySignPrompt(item: BazaarItemRecord, buyCap: Long, freeCapacity: Int) {
        val cat = selectedCategory
        val catPg = categoryPage
        val query = searchQuery
        val pg = itemPage
        SuitSignInputGui.promptInt(
            player = viewer,
            promptLines = listOf("▲▲▲▲▲▲▲▲▲▲", "구매 수량 입력", "최대 수용: ${freeCapacity}개"),
            min = 1,
            max = MAX_CUSTOM_TRADE_QTY,
            onSubmit = { activePlayer, qty ->
                val reopened = reopen(activePlayer, cat, catPg, query, pg, item.itemId)
                BazaarCoordinator.instantBuy(activePlayer, item.itemId, qty, maxUnitPrice = buyCap) {
                    if (reopened?.isOpen == true) reopened.refreshAsync(bypassCooldown = true)
                }
            },
            onCancel = { activePlayer ->
                reopen(activePlayer, cat, catPg, query, pg, item.itemId)
            }
        )
    }

    private fun openCustomSellSignPrompt(item: BazaarItemRecord, sellFloor: Long, ownedCount: Int) {
        val cat = selectedCategory
        val catPg = categoryPage
        val query = searchQuery
        val pg = itemPage
        SuitSignInputGui.promptInt(
            player = viewer,
            promptLines = listOf("▲▲▲▲▲▲▲▲▲▲", "판매 수량 입력", "보유량: ${ownedCount}개"),
            min = 1,
            max = MAX_CUSTOM_TRADE_QTY,
            onSubmit = { activePlayer, qty ->
                val reopened = reopen(activePlayer, cat, catPg, query, pg, item.itemId)
                BazaarCoordinator.instantSell(activePlayer, item.itemId, qty, minUnitPrice = sellFloor) {
                    if (reopened?.isOpen == true) reopened.refreshAsync(bypassCooldown = true)
                }
            },
            onCancel = { activePlayer ->
                reopen(activePlayer, cat, catPg, query, pg, item.itemId)
            }
        )
    }

    companion object {
        const val CATEGORY_ALL: String = "__ALL__"
        const val CATEGORIES_PER_PAGE: Int = 5
        const val ITEMS_PER_PAGE: Int = 35
        const val MAX_CUSTOM_TRADE_QTY: Int = 2304 * 16 // Reasonable upper bound; INV-INST-001 enforces live 36-slot capacity

        internal val CATEGORY_SLOTS: IntArray = intArrayOf(0, 9, 18, 27, 36)
        internal val DIVIDER_SLOTS: IntArray = intArrayOf(1, 10, 19, 28, 37)
        internal val ITEM_GRID_SLOTS: IntArray = IntArray(ITEMS_PER_PAGE) { idx ->
            val row = idx / 7
            val col = (idx % 7) + 2
            row * 9 + col
        }

        private val BUY_SLIPPAGE_FACTOR = BigDecimal("1.05")
        private val SELL_SLIPPAGE_FACTOR = BigDecimal("0.95")
        internal val BUY_AMOUNTS = listOf(1 to 19, 64 to 20, 128 to 21, 256 to 22)
        internal val SELL_AMOUNTS = listOf(1 to 28, 64 to 29, 128 to 30, 256 to 31)

        internal val TIMESTAMP_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss 'UTC'").withZone(ZoneOffset.UTC)

        fun extractCategories(entries: List<Pair<BazaarItemRecord, OrderBookSummary>>): List<String> {
            val dynamic = entries.asSequence()
                .map { it.first.category.trim().uppercase() }
                .filter { it.isNotEmpty() }
                .distinct()
                .sorted()
                .toList()
            return listOf(CATEGORY_ALL) + dynamic
        }

        fun filterEntries(
            entries: List<Pair<BazaarItemRecord, OrderBookSummary>>,
            selectedCategory: String,
            searchQuery: String
        ): List<Pair<BazaarItemRecord, OrderBookSummary>> {
            val q = searchQuery.trim()
            return entries.filter { (item, _) ->
                val catMatches = selectedCategory == CATEGORY_ALL ||
                    item.category.equals(selectedCategory, ignoreCase = true)
                val queryMatches = q.isEmpty() ||
                    item.displayName.contains(q, ignoreCase = true) ||
                    item.itemId.contains(q, ignoreCase = true) ||
                    item.category.contains(q, ignoreCase = true)
                catMatches && queryMatches
            }
        }

        fun <T> pageSlice(items: List<T>, requestedPage: Int, pageSize: Int): GuiPageWindow<T> {
            require(pageSize > 0) { "pageSize must be positive" }
            val totalPages = ((items.size + pageSize - 1) / pageSize).coerceAtLeast(1)
            val clampedPage = requestedPage.coerceIn(0, totalPages - 1)
            val start = clampedPage * pageSize
            val end = minOf(start + pageSize, items.size)
            val slice = if (start < end) items.subList(start, end) else emptyList()
            return GuiPageWindow(items = slice, page = clampedPage, totalPages = totalPages)
        }

        fun categoryDisplayName(categoryKey: String): String = when (categoryKey.uppercase()) {
            CATEGORY_ALL -> "전체 (ALL)"
            "GENERAL" -> "일반 (GENERAL)"
            "ORES", "MINING", "MINERAL" -> "광물·채굴"
            "COMBAT", "WEAPON", "AMMO" -> "전투·무장"
            "PARTS", "EXOSUIT", "SUIT" -> "슈트·부품"
            "FUEL", "ENERGY", "INDUSTRY" -> "연료·산업"
            "BUILDING", "BLOCKS" -> "건축·블록"
            "FARMING", "FOOD", "CONSUMABLE" -> "농사·소모품"
            else -> categoryKey
        }

        private fun categoryIconFor(categoryKey: String): Item = when (categoryKey.uppercase()) {
            CATEGORY_ALL -> Items.NETHER_STAR
            "ORES", "MINING", "MINERAL" -> Items.DIAMOND_PICKAXE
            "COMBAT", "WEAPON", "AMMO" -> Items.CROSSBOW
            "PARTS", "EXOSUIT", "SUIT" -> Items.NETHERITE_CHESTPLATE
            "FUEL", "ENERGY", "INDUSTRY" -> Items.BLAZE_POWDER
            "BUILDING", "BLOCKS" -> Items.BRICKS
            "FARMING", "FOOD", "CONSUMABLE" -> Items.GOLDEN_APPLE
            "GENERAL" -> Items.CHEST
            else -> Items.BOOK
        }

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
            reopen(player, CATEGORY_ALL, 0, "", 0, null)
        }

        private fun reopen(
            player: ServerPlayer,
            category: String,
            categoryPage: Int,
            searchQuery: String,
            itemPage: Int,
            selectedItemId: String?
        ): BazaarMarketGui? {
            if (SuitCoreRuntime.isShuttingDown) {
                player.sendSystemMessage(Component.literal("[Bazaar] 서버 종료 중에는 마켓을 열 수 없습니다."))
                return null
            }
            if (!ServerSessionGuard.isLivePlayer(player)) return null
            if (BazaarCoordinator.serviceOrNull() == null) {
                player.sendSystemMessage(Component.literal("[Bazaar] 데이터베이스가 아직 준비되지 않았습니다."))
                return null
            }
            SuitGuiApi.prepareGuiOpen(player, "bazaar_market")
            val gui = BazaarMarketGui(
                viewer = player,
                initialCategory = category,
                initialCategoryPage = categoryPage,
                initialSearchQuery = searchQuery,
                initialItemPage = itemPage,
                initialSelectedItemId = selectedItemId
            )
            gui.open()
            return gui
        }
    }
}
