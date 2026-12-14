package prd.minecraft.suit.bazaar.gui

import eu.pb4.sgui.api.elements.GuiElementBuilder
import eu.pb4.sgui.api.gui.SimpleGui
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.minecraft.ChatFormatting
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.inventory.MenuType
import net.minecraft.world.item.Item
import net.minecraft.world.item.Items
import prd.minecraft.suit.bazaar.BazaarCoordinator
import prd.minecraft.suit.bazaar.BazaarItemRecord
import prd.minecraft.suit.bazaar.BazaarItemResolver
import prd.minecraft.suit.bazaar.BazaarOrderRecord
import prd.minecraft.suit.bazaar.BazaarReadGuard
import prd.minecraft.suit.bazaar.OrderBookSummary
import prd.minecraft.suit.bazaar.OrderSide
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.gui.SuitGuiApi
import prd.minecraft.suit.core.gui.SuitGuiLayout
import prd.minecraft.suit.core.gui.SuitInputGui
import prd.minecraft.suit.core.gui.SuitUiSounds
import prd.minecraft.suit.core.inventory.InventoryDelivery
import prd.minecraft.suit.database.UserRepository
import prd.minecraft.suit.thread.ServerSessionGuard
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import prd.minecraft.suit.bazaar.cancelOrder
import prd.minecraft.suit.bazaar.instantBuy
import prd.minecraft.suit.bazaar.instantSell
import prd.minecraft.suit.bazaar.listActiveItemsWithOrderBookSummaries
import prd.minecraft.suit.bazaar.listActiveOrdersForOwner
import prd.minecraft.suit.bazaar.placeBuyOrder
import prd.minecraft.suit.bazaar.placeSellOrder

/**
 * Hypixel-style server-side `sgui` Bazaar Market UI (`/bazaar`, `ADR-022`, `ADR-028`).
 */
class BazaarMarketGui private constructor(
    private val viewer: ServerPlayer,
    initialCategory: String = CATEGORY_ALL,
    initialSearch: String? = null,
    initialItemId: String? = null,
    initialPage: Int = 0,
    initialMyOrdersMode: Boolean = false,
    private val initialBypassCooldown: Boolean = false
) : SimpleGui(MenuType.GENERIC_9x6, viewer, false) {

    private var entries: List<Pair<BazaarItemRecord, OrderBookSummary>> = emptyList()
    private var myOrders: List<BazaarOrderRecord> = emptyList()
    private var playerBalance: Long? = null
    private var selectedCategory: String = initialCategory
    private var searchQuery: String? = initialSearch?.trim()?.takeIf { it.isNotEmpty() }
    private var selectedItemId: String? = initialItemId
    private var selectedItem: Pair<BazaarItemRecord, OrderBookSummary>? = null
    private var myOrdersMode: Boolean = initialMyOrdersMode
    private var page: Int = initialPage.coerceAtLeast(0)
    private var refreshGeneration: Long = 0L

    init {
        setLockPlayerInventory(true)
        title = Component.literal("Suit 바자 — 통합 거래소")
        renderLoading()
    }

    override fun onOpen() {
        super.onOpen()
        if (myOrdersMode) {
            refreshMyOrdersAsync(bypassCooldown = initialBypassCooldown)
        } else {
            refreshAsync(bypassCooldown = initialBypassCooldown)
        }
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

    private fun refreshBalanceOnlyAsync() {
        val service = BazaarCoordinator.serviceOrNull() ?: return
        if (SuitCoreRuntime.isShuttingDown) return
        val playerUuid = viewer.uuid
        val server = viewer.level().server
        val gen = refreshGeneration
        SuitCoreRuntime.ioScope.launch {
            try {
                val bal = UserRepository(service.db).findByUuid(playerUuid)?.balance ?: 0L
                BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, viewer) {
                    if (!isOpen || gen != refreshGeneration) return@runOnValidatedPlayer
                    playerBalance = bal
                    renderCurrentView()
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.debug("Bazaar balance lookup failed for {}", playerUuid, ex)
            }
        }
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
        val nowMs = BazaarReadGuard.monotonicMillis()
        if (!bypassCooldown) {
            val cached = BazaarReadGuard.getCachedMarketSnapshot(nowMs)
            if (cached != null) {
                applyLoadedEntries(cached)
                if (playerBalance == null) refreshBalanceOnlyAsync()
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
                val withSummaries = BazaarReadGuard.loadOrFetchMarketSnapshot(bypassCache = bypassCooldown) {
                    service.listActiveItemsWithOrderBookSummaries()
                }
                val bal = runCatching { UserRepository(service.db).findByUuid(playerUuid)?.balance ?: 0L }.getOrNull()
                BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, viewer) {
                    if (!isOpen || gen != refreshGeneration) return@runOnValidatedPlayer
                    if (bal != null) playerBalance = bal
                    applyLoadedEntries(withSummaries)
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to load BazaarMarketGui for {}", playerUuid, ex)
                BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, viewer) {
                    if (!isOpen || gen != refreshGeneration) return@runOnValidatedPlayer
                    viewer.sendSystemMessage(Component.literal("[바자] 마켓 정보를 불러오지 못했습니다.").withStyle(ChatFormatting.RED))
                    close()
                }
            } finally {
                BazaarReadGuard.releaseRead(playerUuid, BazaarReadGuard.ReadBucket.MARKET)
            }
        }
    }

    private fun refreshMyOrdersAsync(
        bypassCooldown: Boolean = false,
        enterMyOrdersMode: Boolean = false
    ) {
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
                bucket = BazaarReadGuard.ReadBucket.DEFAULT
            )
        ) {
            SuitUiSounds.playError(viewer)
            viewer.sendSystemMessage(Component.literal("[바자] 잠시 후 다시 시도하세요.").withStyle(ChatFormatting.YELLOW))
            return
        }
        if (enterMyOrdersMode) {
            selectedItem = null
            selectedItemId = null
            myOrdersMode = true
            page = 0
        }
        val server = viewer.level().server
        val gen = ++refreshGeneration
        renderLoading()

        SuitCoreRuntime.ioScope.launch {
            try {
                val orders = service.listActiveOrdersForOwner(playerUuid, limit = 100)
                val bal = runCatching { UserRepository(service.db).findByUuid(playerUuid)?.balance ?: 0L }.getOrNull()
                BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, viewer) {
                    if (!isOpen || gen != refreshGeneration) return@runOnValidatedPlayer
                    if (bal != null) playerBalance = bal
                    myOrders = orders
                    renderCurrentView()
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to load my orders for {}", playerUuid, ex)
                BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, viewer) {
                    if (!isOpen || gen != refreshGeneration) return@runOnValidatedPlayer
                    viewer.sendSystemMessage(Component.literal("[바자] 주문 목록을 불러오지 못했습니다.").withStyle(ChatFormatting.RED))
                    myOrdersMode = false
                    renderCurrentView()
                }
            } finally {
                BazaarReadGuard.releaseRead(playerUuid, BazaarReadGuard.ReadBucket.DEFAULT)
            }
        }
    }

    private fun applyLoadedEntries(loaded: List<Pair<BazaarItemRecord, OrderBookSummary>>) {
        val targetId = selectedItem?.first?.itemId ?: selectedItemId
        entries = loaded
        selectedItem = targetId?.let { id -> loaded.firstOrNull { it.first.itemId == id } }
        selectedItemId = selectedItem?.first?.itemId
        renderCurrentView()
    }

    private fun reopenSameContext(bypassCooldown: Boolean = false) {
        openFor(
            player = viewer,
            initialCategory = selectedCategory,
            initialSearch = searchQuery,
            initialItemId = selectedItem?.first?.itemId ?: selectedItemId,
            initialPage = page,
            initialMyOrdersMode = myOrdersMode,
            bypassCooldown = bypassCooldown
        )
    }

    private fun renderCurrentView() {
        val focused = selectedItem
        when {
            myOrdersMode -> renderMyOrdersView()
            focused != null -> renderItemTradeView(focused.first, focused.second)
            else -> renderCatalogView()
        }
    }

    private fun renderCatalogView() {
        for (slot in 0 until 54) clearSlot(slot)

        for (tab in CATEGORY_TABS) {
            val count = filterEntries(entries, tab.id, searchQuery).size
            val isSelected = selectedCategory == tab.id
            val builder = GuiElementBuilder(tab.icon)
                .setName(
                    Component.literal(tab.displayName)
                        .withStyle(if (isSelected) ChatFormatting.AQUA else ChatFormatting.WHITE)
                )
                .addLoreLine(Component.literal("품목 수: ${count}종").withStyle(ChatFormatting.GRAY))
                .addLoreLine(
                    Component.literal(if (isSelected) "▶ 현재 선택된 카테고리" else "클릭하여 카테고리 전환")
                        .withStyle(if (isSelected) ChatFormatting.GREEN else ChatFormatting.YELLOW)
                )
                .setCallback(Runnable {
                    if (selectedCategory != tab.id) {
                        SuitUiSounds.playClick(viewer)
                        selectedCategory = tab.id
                        page = 0
                        renderCurrentView()
                    }
                })
            if (isSelected) builder.glow()
            setSlot(tab.slot, builder.build())
        }

        val divider = GuiElementBuilder(Items.GLASS_PANE)
            .setName(Component.literal(" ").withStyle(ChatFormatting.DARK_GRAY))
            .build()
        for (slot in DIVIDER_SLOTS) setSlot(slot, divider)

        val filtered = filterEntries(entries, selectedCategory, searchQuery)
        val pageSize = CATALOG_GRID_SLOTS.size
        val totalPages = ((filtered.size + pageSize - 1) / pageSize).coerceAtLeast(1)
        page = page.coerceIn(0, totalPages - 1)
        val searchSuffix = searchQuery?.let { " | 검색: $it" }.orEmpty()
        title = Component.literal("Suit 바자 (${page + 1}/$totalPages$searchSuffix)")

        val start = page * pageSize
        val end = minOf(start + pageSize, filtered.size)
        val slice = if (start < end) filtered.subList(start, end) else emptyList()

        if (slice.isEmpty()) {
            val emptyTitle = if (searchQuery != null) "검색 결과가 없습니다." else "이 카테고리에 등록된 품목이 없습니다."
            setSlot(
                23,
                GuiElementBuilder(Items.BARRIER)
                    .setName(Component.literal(emptyTitle).withStyle(ChatFormatting.RED))
                    .addLoreLine(
                        Component.literal(
                            if (searchQuery != null) "하단 검색 버튼(우클릭)으로 검색어를 초기화하세요."
                            else "운영진이 품목을 등록하면 여기에 표시됩니다."
                        ).withStyle(ChatFormatting.GRAY)
                    )
                    .build()
            )
        } else {
            slice.forEachIndexed { idx, (item, summary) ->
                val gridSlot = CATALOG_GRID_SLOTS[idx]
                val iconItem = BazaarItemResolver.resolveItem(item.itemId) ?: Items.PAPER
                val buyText = summary.bestBuyPrice?.let { "${String.format("%,d", it)} 코인 (${summary.totalBuyVolume}개)" } ?: "주문 없음"
                val sellText = summary.bestSellPrice?.let { "${String.format("%,d", it)} 코인 (${summary.totalSellVolume}개)" } ?: "매물 없음"

                setSlot(
                    gridSlot,
                    GuiElementBuilder(iconItem)
                        .setName(Component.literal(item.displayName).withStyle(ChatFormatting.AQUA))
                        .addLoreLine(Component.literal("품목 코드: ${item.itemId}").withStyle(ChatFormatting.DARK_GRAY))
                        .addLoreLine(Component.literal("최저 매도가 (즉시구매): $sellText").withStyle(ChatFormatting.GREEN))
                        .addLoreLine(Component.literal("최고 매수가 (즉시판매): $buyText").withStyle(ChatFormatting.GOLD))
                        .addLoreLine(Component.literal("클릭하여 상세 거래 열기").withStyle(ChatFormatting.YELLOW))
                        .setCallback(Runnable {
                            SuitUiSounds.playClick(viewer)
                            selectedItem = item to summary
                            selectedItemId = item.itemId
                            renderCurrentView()
                        })
                        .build()
                )
            }
        }

        // Row 4 utility bar: My Orders & Settlements
        setSlot(
            39,
            GuiElementBuilder(Items.BOOK)
                .setName(Component.literal("내 활성 주문 관리").withStyle(ChatFormatting.GOLD))
                .addLoreLine(Component.literal("진행 중인 매수/매도 주문 및 만료 일시 확인").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("클릭하여 주문 취소 가능").withStyle(ChatFormatting.YELLOW))
                .setCallback(Runnable {
                    SuitUiSounds.playClick(viewer)
                    refreshMyOrdersAsync(bypassCooldown = false, enterMyOrdersMode = true)
                })
                .build()
        )
        setSlot(
            41,
            GuiElementBuilder(Items.CHEST)
                .setName(Component.literal("정산함 / 거래 내역 열기").withStyle(ChatFormatting.AQUA))
                .addLoreLine(Component.literal("미수령 코인·아이템 정산 및 최근 거래 이력").withStyle(ChatFormatting.GRAY))
                .setCallback(Runnable {
                    SuitUiSounds.playClick(viewer)
                    BazaarSettlementGui.openFor(viewer)
                })
                .build()
        )

        val searchTitle = searchQuery?.let { "품목 검색 중: \"$it\"" } ?: "품목 검색 (표지판 입력)"
        val balText = playerBalance?.let { "${String.format("%,d", it)} 코인" } ?: "조회 중..."
        SuitGuiLayout.renderBottomBar(
            gui = this,
            page = page,
            totalPages = totalPages,
            extraLeft = GuiElementBuilder(Items.OAK_SIGN)
                .setName(Component.literal(searchTitle).withStyle(ChatFormatting.AQUA))
                .addLoreLine(Component.literal("좌클릭: 이름/코드/분류 검색 입력").withStyle(ChatFormatting.YELLOW))
                .addLoreLine(Component.literal("우클릭: 검색어 초기화").withStyle(ChatFormatting.GRAY))
                .setCallback { _, clickType, _, _ ->
                    SuitUiSounds.playClick(viewer)
                    if (clickType.isRight) {
                        if (searchQuery != null) {
                            searchQuery = null
                            page = 0
                            renderCurrentView()
                        }
                    } else {
                        SuitInputGui.promptText(
                            player = viewer,
                            promptLines = listOf("^^^^^^^^^^^^^^^", "검색어 입력 (이름/코드)", "빈칸 완료 시 유지"),
                            maxLength = 24,
                            onSubmit = { query ->
                                if (query.isNotBlank()) {
                                    searchQuery = query
                                    page = 0
                                }
                                reopenSameContext(bypassCooldown = false)
                            },
                            onCancel = { reopenSameContext(bypassCooldown = false) }
                        )
                    }
                },
            centerItem = GuiElementBuilder(Items.GOLD_INGOT)
                .setName(Component.literal("보유 잔고: $balText (${page + 1}/$totalPages)").withStyle(ChatFormatting.GOLD)),
            onPrev = {
                SuitUiSounds.playClick(viewer)
                page--
                renderCurrentView()
            },
            onNext = {
                SuitUiSounds.playClick(viewer)
                page++
                renderCurrentView()
            },
            extraRight = GuiElementBuilder(Items.SUNFLOWER)
                .setName(Component.literal("새로고침").withStyle(ChatFormatting.GREEN))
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

    private fun renderMyOrdersView() {
        for (slot in 0 until 54) clearSlot(slot)
        val pageSize = 36
        val totalPages = ((myOrders.size + pageSize - 1) / pageSize).coerceAtLeast(1)
        page = page.coerceIn(0, totalPages - 1)
        title = Component.literal("내 활성 주문 (${myOrders.size}건 · ${page + 1}/$totalPages)")

        setSlot(
            4,
            GuiElementBuilder(Items.BOOK)
                .setName(Component.literal("진행 중인 내 지정가 주문 (${myOrders.size}건)").withStyle(ChatFormatting.GOLD))
                .addLoreLine(Component.literal("주문 클릭 시 즉시 취소하고 미거래 코인/아이템을 정산함으로 반환합니다.").withStyle(ChatFormatting.GRAY))
                .build()
        )

        if (myOrders.isEmpty()) {
            setSlot(
                22,
                GuiElementBuilder(Items.PAPER)
                    .setName(Component.literal("현재 활성화된 주문이 없습니다.").withStyle(ChatFormatting.GRAY))
                    .build()
            )
        } else {
            val now = Instant.now()
            val itemsById = entries.associate { it.first.itemId to it.first }
            val start = page * pageSize
            val end = minOf(start + pageSize, myOrders.size)
            val slice = myOrders.subList(start, end)
            for ((idx, o) in slice.withIndex()) {
                val itemRec = itemsById[o.itemId]
                val iconItem = BazaarItemResolver.resolveItem(o.itemId) ?: Items.PAPER
                val sideLabel = if (o.side == OrderSide.BUY) "매수" else "매도"
                val sideColor = if (o.side == OrderSide.BUY) ChatFormatting.GREEN else ChatFormatting.GOLD
                val remaining = o.remainingAmount
                val expSummary = formatExpirySummary(now, o.expiresAt)

                setSlot(
                    9 + idx,
                    GuiElementBuilder(iconItem)
                        .setName(Component.literal("#${o.id} [$sideLabel] ${itemRec?.displayName ?: o.itemId}").withStyle(sideColor))
                        .addLoreLine(Component.literal("단가: ${String.format("%,d", o.unitPrice)} 코인").withStyle(ChatFormatting.AQUA))
                        .addLoreLine(Component.literal("진행: ${o.filledAmount}/${o.initialAmount}개 (남은 ${remaining}개)").withStyle(ChatFormatting.YELLOW))
                        .addLoreLine(Component.literal("만료: $expSummary").withStyle(ChatFormatting.GRAY))
                        .addLoreLine(Component.literal("클릭하여 주문 취소").withStyle(ChatFormatting.RED))
                        .setCallback(Runnable {
                            SuitUiSounds.playClick(viewer)
                            BazaarCoordinator.cancelOrder(viewer, o.id) {
                                if (isOpen && myOrdersMode) {
                                    refreshMyOrdersAsync(bypassCooldown = true)
                                }
                            }
                        })
                        .build()
                )
            }
        }

        val balText = playerBalance?.let { "${String.format("%,d", it)} 코인" } ?: "조회 중..."
        SuitGuiLayout.renderBottomBar(
            gui = this,
            page = page,
            totalPages = totalPages,
            backLabel = "바자 마켓으로",
            onBack = {
                SuitUiSounds.playClick(viewer)
                myOrdersMode = false
                page = 0
                if (entries.isEmpty()) {
                    renderLoading()
                    refreshAsync(bypassCooldown = true)
                } else {
                    renderCurrentView()
                }
            },
            extraLeft = GuiElementBuilder(Items.CHEST)
                .setName(Component.literal("정산함 열기").withStyle(ChatFormatting.AQUA))
                .setCallback(Runnable {
                    SuitUiSounds.playClick(viewer)
                    BazaarSettlementGui.openFor(viewer)
                }),
            centerItem = GuiElementBuilder(Items.GOLD_INGOT)
                .setName(Component.literal("보유 잔고: $balText").withStyle(ChatFormatting.GOLD)),
            onPrev = {
                SuitUiSounds.playClick(viewer)
                page--
                renderCurrentView()
            },
            onNext = {
                SuitUiSounds.playClick(viewer)
                page++
                renderCurrentView()
            },
            extraRight = GuiElementBuilder(Items.SUNFLOWER)
                .setName(Component.literal("새로고침").withStyle(ChatFormatting.GREEN))
                .setCallback(Runnable {
                    SuitUiSounds.playClick(viewer)
                    refreshMyOrdersAsync(bypassCooldown = false)
                }),
            onClose = {
                SuitUiSounds.playClick(viewer)
                close()
            }
        )
    }

    private fun renderItemTradeView(item: BazaarItemRecord, summary: OrderBookSummary) {
        for (slot in 0 until 54) clearSlot(slot)
        title = Component.literal("Suit 바자 — ${item.displayName}")

        val iconItem = BazaarItemResolver.resolveItem(item.itemId) ?: Items.PAPER
        val template = BazaarItemResolver.createTemplateStack(item.itemId)
        val heldCount = if (template != null) InventoryDelivery.countMatching(viewer.inventory, template) else 0
        val maxStack = iconItem.defaultMaxStackSize.coerceIn(1, 64)
        val max36Capacity = maxInstantBuyCapacity(maxStack)
        val buyText = summary.bestBuyPrice?.let { "${String.format("%,d", it)} 코인 (${summary.totalBuyVolume}개)" } ?: "주문 없음"
        val sellText = summary.bestSellPrice?.let { "${String.format("%,d", it)} 코인 (${summary.totalSellVolume}개)" } ?: "매물 없음"
        val spreadText = if (summary.bestSellPrice != null && summary.bestBuyPrice != null) {
            "${String.format("%,d", summary.bestSellPrice - summary.bestBuyPrice)} 코인"
        } else {
            "-"
        }
        val balText = playerBalance?.let { "${String.format("%,d", it)} 코인" } ?: "조회 중..."

        setSlot(
            13,
            GuiElementBuilder(iconItem)
                .setName(Component.literal(item.displayName).withStyle(ChatFormatting.AQUA))
                .addLoreLine(Component.literal("최저 매도가 (즉시구매): $sellText").withStyle(ChatFormatting.GREEN))
                .addLoreLine(Component.literal("최고 매수가 (즉시판매): $buyText").withStyle(ChatFormatting.GOLD))
                .addLoreLine(Component.literal("내 잔고: $balText | 인벤 보유: ${heldCount}개").withStyle(ChatFormatting.YELLOW))
                .addLoreLine(Component.literal("가격차: $spreadText | 1회 최대 수용: ${max36Capacity}개").withStyle(ChatFormatting.DARK_GRAY))
                .build()
        )

        // Row 2 (19..24): Instant Buy x1, x16, x64, x128, x256, Custom Sign
        val buyCap = summary.bestSellPrice?.let { computeBuySlippageCap(it) }
        for ((qty, slot) in BUY_AMOUNTS) {
            val btnIcon = if (qty >= 128) Items.EMERALD_BLOCK else Items.EMERALD
            val builder = if (buyCap != null) {
                GuiElementBuilder(btnIcon, qty.coerceAtMost(64))
                    .setName(Component.literal("즉시 구매 x$qty").withStyle(ChatFormatting.GREEN))
                    .addLoreLine(Component.literal("최저 매도가: $sellText").withStyle(ChatFormatting.GRAY))
                    .addLoreLine(Component.literal("가격 변동 보호 상한: 개당 최대 ${String.format("%,d", buyCap)} 코인 (+5%)").withStyle(ChatFormatting.YELLOW))
                    .addLoreLine(Component.literal("인벤토리 공간 사전 검사 적용 (최대 ${max36Capacity}개)").withStyle(ChatFormatting.DARK_GRAY))
                    .setCallback(Runnable {
                        SuitUiSounds.playClick(viewer)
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
        setSlot(
            24,
            if (buyCap != null) {
                GuiElementBuilder(Items.OAK_SIGN)
                    .setName(Component.literal("즉시 구매 — 수량 직접 입력").withStyle(ChatFormatting.AQUA))
                    .addLoreLine(Component.literal("표지판에 1..${max36Capacity} 입력 (+5% 보호)").withStyle(ChatFormatting.YELLOW))
                    .addLoreLine(Component.literal("인벤토리 수용량 사전 검사 적용").withStyle(ChatFormatting.GRAY))
                    .setCallback(Runnable {
                        SuitUiSounds.playClick(viewer)
                        SuitInputGui.promptPositiveInt(
                            player = viewer,
                            label = "구매 수량",
                            min = 1,
                            max = max36Capacity,
                            extraHint = "즉시 구매 (1..$max36Capacity)",
                            onSubmit = { qty ->
                                BazaarCoordinator.instantBuy(viewer, item.itemId, qty, maxUnitPrice = buyCap) {
                                    reopenSameContext(bypassCooldown = true)
                                }
                            },
                            onCancel = { reopenSameContext(bypassCooldown = false) }
                        )
                    })
                    .build()
            } else {
                GuiElementBuilder(Items.GLASS_PANE)
                    .setName(Component.literal("즉시 구매 — 직접 입력 (매물 없음)").withStyle(ChatFormatting.DARK_GRAY))
                    .build()
            }
        )

        // Row 3 (28..34): Instant Sell x1..x256, Custom Sign (33), Sell All (34)
        val sellFloor = summary.bestBuyPrice?.let { computeSellSlippageFloor(it) }
        for ((qty, slot) in SELL_AMOUNTS) {
            val btnIcon = if (qty >= 128) Items.GOLD_BLOCK else Items.GOLD_INGOT
            val builder = if (sellFloor != null) {
                GuiElementBuilder(btnIcon, qty.coerceAtMost(64))
                    .setName(Component.literal("즉시 판매 x$qty").withStyle(ChatFormatting.GOLD))
                    .addLoreLine(Component.literal("최고 매수가: $buyText").withStyle(ChatFormatting.GRAY))
                    .addLoreLine(Component.literal("가격 변동 보호 하한: 개당 최소 ${String.format("%,d", sellFloor)} 코인 (-5%)").withStyle(ChatFormatting.YELLOW))
                    .addLoreLine(Component.literal("거래 성사분만 차감, 남은 수량 즉시 반환").withStyle(ChatFormatting.DARK_GRAY))
                    .setCallback(Runnable {
                        SuitUiSounds.playClick(viewer)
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
        setSlot(
            33,
            if (sellFloor != null) {
                GuiElementBuilder(Items.OAK_SIGN)
                    .setName(Component.literal("즉시 판매 — 수량 직접 입력").withStyle(ChatFormatting.GOLD))
                    .addLoreLine(Component.literal("표지판에 1..${max36Capacity} 입력 (-5% 보호)").withStyle(ChatFormatting.YELLOW))
                    .addLoreLine(Component.literal("거래 성사분만 차감, 남은 수량 즉시 반환").withStyle(ChatFormatting.GRAY))
                    .setCallback(Runnable {
                        SuitUiSounds.playClick(viewer)
                        SuitInputGui.promptPositiveInt(
                            player = viewer,
                            label = "판매 수량",
                            min = 1,
                            max = max36Capacity,
                            extraHint = "즉시 판매 (1..$max36Capacity)",
                            onSubmit = { qty ->
                                BazaarCoordinator.instantSell(viewer, item.itemId, qty, minUnitPrice = sellFloor) {
                                    reopenSameContext(bypassCooldown = true)
                                }
                            },
                            onCancel = { reopenSameContext(bypassCooldown = false) }
                        )
                    })
                    .build()
            } else {
                GuiElementBuilder(Items.GLASS_PANE)
                    .setName(Component.literal("즉시 판매 — 직접 입력 (매수 주문 없음)").withStyle(ChatFormatting.DARK_GRAY))
                    .build()
            }
        )
        setSlot(
            34,
            if (sellFloor != null && heldCount > 0) {
                GuiElementBuilder(Items.CHEST_MINECART)
                    .setName(Component.literal("보유량 전량 매도 (${heldCount}개)").withStyle(ChatFormatting.GOLD))
                    .addLoreLine(Component.literal("인벤토리 보유분 전체를 즉시 매도합니다.").withStyle(ChatFormatting.GRAY))
                    .addLoreLine(Component.literal("최소 단가 ${String.format("%,d", sellFloor)} 코인 보장").withStyle(ChatFormatting.YELLOW))
                    .setCallback(Runnable {
                        SuitUiSounds.playClick(viewer)
                        BazaarCoordinator.instantSell(viewer, item.itemId, heldCount, minUnitPrice = sellFloor) {
                            if (isOpen) refreshAsync(bypassCooldown = true)
                        }
                    })
                    .build()
            } else {
                GuiElementBuilder(Items.GLASS_PANE)
                    .setName(
                        Component.literal(
                            if (sellFloor == null) "전량 매도 (매수 주문 없음)" else "전량 매도 (보유 0개)"
                        ).withStyle(ChatFormatting.DARK_GRAY)
                    )
                    .build()
            }
        )

        // Row 4 (39, 41): 2-step Limit Orders via SuitInputGui
        val buyOrderHint = summary.bestBuyPrice?.let { price ->
            val suggested = if (price < MAX_LIMIT_ORDER_UNIT_PRICE) price + 1 else MAX_LIMIT_ORDER_UNIT_PRICE
            "추천: $suggested 코인"
        } ?: "개당 단가 (코인)"
        setSlot(
            39,
            GuiElementBuilder(Items.HOPPER)
                .setName(Component.literal("지정가 매수 주문 등록 (표지판 2단계)").withStyle(ChatFormatting.GREEN))
                .addLoreLine(Component.literal("1단계 수량 → 2단계 단가 입력 후 매수 예치금 보관").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("현재 최고 매수가: $buyText").withStyle(ChatFormatting.YELLOW))
                .setCallback(Runnable {
                    SuitUiSounds.playClick(viewer)
                    SuitInputGui.promptPositiveInt(
                        player = viewer,
                        label = "매수 수량",
                        min = 1,
                        max = MAX_LIMIT_ORDER_QUANTITY,
                        extraHint = "지정가 매수 수량",
                        onSubmit = { qty ->
                            SuitInputGui.promptPositiveLong(
                                player = viewer,
                                label = "매수 단가",
                                min = 1L,
                                max = MAX_LIMIT_ORDER_UNIT_PRICE,
                                extraHint = buyOrderHint,
                                onSubmit = { unitPrice ->
                                    BazaarCoordinator.placeBuyOrder(viewer, item.itemId, qty, unitPrice) {
                                        reopenSameContext(bypassCooldown = true)
                                    }
                                },
                                onCancel = { reopenSameContext(bypassCooldown = false) }
                            )
                        },
                        onCancel = { reopenSameContext(bypassCooldown = false) }
                    )
                })
                .build()
        )

        val sellOrderHint = summary.bestSellPrice?.let { "추천: ${(it - 1).coerceAtLeast(1)} 코인" } ?: "개당 단가 (코인)"
        setSlot(
            41,
            GuiElementBuilder(Items.DISPENSER)
                .setName(Component.literal("지정가 매도 주문 등록 (표지판 2단계)").withStyle(ChatFormatting.GOLD))
                .addLoreLine(Component.literal("1단계 수량 → 2단계 단가 입력 후 물품 안전 보관").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("현재 최저 매도가: $sellText").withStyle(ChatFormatting.YELLOW))
                .setCallback(Runnable {
                    SuitUiSounds.playClick(viewer)
                    SuitInputGui.promptPositiveInt(
                        player = viewer,
                        label = "매도 수량",
                        min = 1,
                        max = max36Capacity,
                        extraHint = "지정가 매도 수량",
                        onSubmit = { qty ->
                            SuitInputGui.promptPositiveLong(
                                player = viewer,
                                label = "매도 단가",
                                min = 1L,
                                max = MAX_LIMIT_ORDER_UNIT_PRICE,
                                extraHint = sellOrderHint,
                                onSubmit = { unitPrice ->
                                    BazaarCoordinator.placeSellOrder(viewer, item.itemId, qty, unitPrice) {
                                        reopenSameContext(bypassCooldown = true)
                                    }
                                },
                                onCancel = { reopenSameContext(bypassCooldown = false) }
                            )
                        },
                        onCancel = { reopenSameContext(bypassCooldown = false) }
                    )
                })
                .build()
        )

        SuitGuiLayout.renderBottomBar(
            gui = this,
            backLabel = "카테고리 목록으로 돌아가기",
            onBack = {
                SuitUiSounds.playClick(viewer)
                selectedItem = null
                selectedItemId = null
                renderCurrentView()
            },
            extraLeft = GuiElementBuilder(Items.BOOK)
                .setName(Component.literal("내 활성 주문 보기").withStyle(ChatFormatting.GOLD))
                .setCallback(Runnable {
                    SuitUiSounds.playClick(viewer)
                    refreshMyOrdersAsync(bypassCooldown = false, enterMyOrdersMode = true)
                }),
            centerItem = GuiElementBuilder(Items.CHEST)
                .setName(Component.literal("정산함 / 거래 내역 열기").withStyle(ChatFormatting.AQUA))
                .setCallback(Runnable {
                    SuitUiSounds.playClick(viewer)
                    BazaarSettlementGui.openFor(viewer)
                }),
            extraRight = GuiElementBuilder(Items.SUNFLOWER)
                .setName(Component.literal("새로고침").withStyle(ChatFormatting.GREEN))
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

    companion object {
        const val CATEGORY_ALL: String = "ALL"
        const val CATEGORY_EXOSUIT_PARTS: String = "EXOSUIT_PARTS"
        const val CATEGORY_AMMO_FUEL: String = "AMMO_FUEL"
        const val CATEGORY_MATERIALS: String = "MATERIALS"
        const val CATEGORY_GENERAL: String = "GENERAL"

        private const val MAX_LIMIT_ORDER_QUANTITY: Int = 100_000
        private const val MAX_LIMIT_ORDER_UNIT_PRICE: Long = 100_000_000_000L

        internal data class CategoryTab(
            val id: String,
            val slot: Int,
            val icon: Item,
            val displayName: String
        )

        internal val DEDICATED_CATEGORIES: Set<String> = setOf(
            CATEGORY_EXOSUIT_PARTS,
            CATEGORY_AMMO_FUEL,
            CATEGORY_MATERIALS
        )

        internal val CATEGORY_TABS: List<CategoryTab> by lazy {
            listOf(
                CategoryTab(CATEGORY_ALL, 0, Items.NETHER_STAR, "전체 품목"),
                CategoryTab(CATEGORY_EXOSUIT_PARTS, 9, Items.NETHERITE_CHESTPLATE, "외골격 부품"),
                CategoryTab(CATEGORY_AMMO_FUEL, 18, Items.REDSTONE, "무장 · 탄약 · 연료"),
                CategoryTab(CATEGORY_MATERIALS, 27, Items.IRON_INGOT, "원자재 · 합금"),
                CategoryTab(CATEGORY_GENERAL, 36, Items.CHEST, "일반 · 기타")
            )
        }

        internal val DIVIDER_SLOTS: List<Int> = listOf(1, 10, 19, 28, 37)

        internal val CATALOG_GRID_SLOTS: List<Int> = (0 until 4).flatMap { row ->
            (2..8).map { col -> row * 9 + col }
        }

        private val BUY_SLIPPAGE_FACTOR = BigDecimal("1.05")
        private val SELL_SLIPPAGE_FACTOR = BigDecimal("0.95")
        internal val BUY_AMOUNTS = listOf(1 to 19, 16 to 20, 64 to 21, 128 to 22, 256 to 23)
        internal val SELL_AMOUNTS = listOf(1 to 28, 16 to 29, 64 to 30, 128 to 31, 256 to 32)

        internal val TIMESTAMP_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss 'UTC'").withZone(ZoneOffset.UTC)

        internal val KST_TIMESTAMP_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'KST'").withZone(ZoneId.of("Asia/Seoul"))

        internal fun formatExpirySummary(now: Instant, expiresAt: Instant?): String {
            if (expiresAt == null) return "기한 없음"
            val rem = Duration.between(now, expiresAt)
            if (rem.isNegative || rem.isZero) return "만료 대기 중"
            val days = rem.toDays()
            val hours = rem.toHours() % 24L
            val rel = when {
                days > 0L -> "약 ${days}일 ${hours}시간 남음"
                hours > 0L -> "약 ${hours}시간 남음"
                else -> "1시간 이내 만료"
            }
            return "${KST_TIMESTAMP_FORMATTER.format(expiresAt)} ($rel)"
        }

        fun maxInstantBuyCapacity(maxStackSize: Int): Int =
            maxStackSize.coerceIn(1, 64) * 36

        fun filterEntries(
            entries: List<Pair<BazaarItemRecord, OrderBookSummary>>,
            selectedCategory: String,
            searchQuery: String?
        ): List<Pair<BazaarItemRecord, OrderBookSummary>> {
            val catUpper = selectedCategory.uppercase()
            val query = searchQuery?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            return entries.filter { (item, _) ->
                val itemCat = item.category.trim().uppercase()
                val categoryMatches = when (catUpper) {
                    CATEGORY_ALL -> true
                    CATEGORY_GENERAL -> itemCat == CATEGORY_GENERAL || itemCat !in DEDICATED_CATEGORIES
                    else -> itemCat == catUpper
                }
                if (!categoryMatches) return@filter false
                if (query == null) return@filter true
                item.displayName.lowercase().contains(query) ||
                    item.itemId.lowercase().contains(query) ||
                    itemCat.lowercase().contains(query)
            }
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

        fun openFor(
            player: ServerPlayer,
            initialCategory: String = CATEGORY_ALL,
            initialSearch: String? = null,
            initialItemId: String? = null,
            initialPage: Int = 0,
            initialMyOrdersMode: Boolean = false,
            bypassCooldown: Boolean = false
        ) {
            if (SuitCoreRuntime.isShuttingDown) {
                player.sendSystemMessage(Component.literal("[바자] 서버 종료 중에는 마켓을 열 수 없습니다.").withStyle(ChatFormatting.RED))
                return
            }
            if (!ServerSessionGuard.isLivePlayer(player)) return
            if (BazaarCoordinator.serviceOrNull() == null) {
                player.sendSystemMessage(Component.literal("[바자] 서버 저장소가 아직 준비되지 않았습니다.").withStyle(ChatFormatting.RED))
                return
            }
            SuitGuiApi.prepareGuiOpen(player, "bazaar_market")
            BazaarMarketGui(
                viewer = player,
                initialCategory = initialCategory,
                initialSearch = initialSearch,
                initialItemId = initialItemId,
                initialPage = initialPage,
                initialMyOrdersMode = initialMyOrdersMode,
                initialBypassCooldown = bypassCooldown
            ).open()
        }
    }
}
