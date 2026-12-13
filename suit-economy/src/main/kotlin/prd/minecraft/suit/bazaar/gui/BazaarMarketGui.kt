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
import prd.minecraft.suit.bazaar.BazaarReadGuard
import prd.minecraft.suit.bazaar.OrderBookSummary
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.gui.SuitGuiApi
import prd.minecraft.suit.core.gui.SuitInputGui
import prd.minecraft.suit.thread.ServerSessionGuard
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import prd.minecraft.suit.bazaar.instantBuy
import prd.minecraft.suit.bazaar.instantSell
import prd.minecraft.suit.bazaar.listActiveItemsWithOrderBookSummaries
import prd.minecraft.suit.bazaar.placeBuyOrder
import prd.minecraft.suit.bazaar.placeSellOrder

/**
 * Hypixel-style server-side `sgui` Bazaar Market UI v2 (`/bazaar`, `ADR-022`).
 *
 * - Catalog view: left category tabs (`0,9,18,27,36`) + divider (`1,10,19,28,37`) + 7x4 item grid (28/page)
 *   + SignGui search (`46`). Zero DB schema changes (`bazaar_items.category` reused directly).
 * - Detail view: Instant Buy/Sell (`x1, x16, x64, x128, x256`, custom `SuitInputGui`) + 2-step Limit Buy/Sell
 *   Orders (`SuitInputGui` qty -> unitPrice -> `BazaarCoordinator`).
 * - Loads active items asynchronously on `SuitCoreRuntime.ioScope` (`INV-THR-001`) and renders strictly on
 *   the server thread after revalidating player session (`INV-THR-002`, `INV-THR-003`).
 */
class BazaarMarketGui private constructor(
    private val viewer: ServerPlayer,
    initialCategory: String = CATEGORY_ALL,
    initialSearch: String? = null,
    initialItemId: String? = null,
    initialPage: Int = 0,
    private val initialBypassCooldown: Boolean = false
) : SimpleGui(MenuType.GENERIC_9x6, viewer, false) {

    private var entries: List<Pair<BazaarItemRecord, OrderBookSummary>> = emptyList()
    private var selectedCategory: String = initialCategory
    private var searchQuery: String? = initialSearch?.trim()?.takeIf { it.isNotEmpty() }
    private var selectedItemId: String? = initialItemId
    private var selectedItem: Pair<BazaarItemRecord, OrderBookSummary>? = null
    private var page: Int = initialPage.coerceAtLeast(0)
    private var refreshGeneration: Long = 0L

    init {
        title = Component.literal("Suit Bazaar v2 — 카테고리 마켓")
        renderLoading()
    }

    override fun onOpen() {
        super.onOpen()
        refreshAsync(bypassCooldown = initialBypassCooldown)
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
                // BUG-06 / OPT-04: Global single-flight coalescing + single LEFT JOIN GROUP BY read-only query.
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
            bypassCooldown = bypassCooldown
        )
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

        // Left sidebar category tabs (0, 9, 18, 27, 36)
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
                        selectedCategory = tab.id
                        page = 0
                        renderCurrentView()
                    }
                })
            if (isSelected) builder.glow()
            setSlot(tab.slot, builder.build())
        }

        // Column 2 separator panes (1, 10, 19, 28, 37)
        val divider = GuiElementBuilder(Items.GLASS_PANE)
            .setName(Component.literal(" ").withStyle(ChatFormatting.DARK_GRAY))
            .build()
        for (slot in DIVIDER_SLOTS) setSlot(slot, divider)

        val filtered = filterEntries(entries, selectedCategory, searchQuery)
        val pageSize = CATALOG_GRID_SLOTS.size
        val totalPages = ((filtered.size + pageSize - 1) / pageSize).coerceAtLeast(1)
        page = page.coerceIn(0, totalPages - 1)
        val searchSuffix = searchQuery?.let { " | 검색: $it" }.orEmpty()
        title = Component.literal("Suit Bazaar v2 (${page + 1}/$totalPages$searchSuffix)")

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
                            else "관리자: /ops bazaar register <item> <name> [category]"
                        ).withStyle(ChatFormatting.GRAY)
                    )
                    .build()
            )
        } else {
            slice.forEachIndexed { idx, (item, summary) ->
                val gridSlot = CATALOG_GRID_SLOTS[idx]
                val iconItem = BazaarItemResolver.resolveItem(item.itemId) ?: Items.PAPER
                val buyText = summary.bestBuyPrice?.let { "$it 코인 (${summary.totalBuyVolume}개)" } ?: "주문 없음"
                val sellText = summary.bestSellPrice?.let { "$it 코인 (${summary.totalSellVolume}개)" } ?: "매물 없음"

                setSlot(
                    gridSlot,
                    GuiElementBuilder(iconItem)
                        .setName(Component.literal(item.displayName).withStyle(ChatFormatting.AQUA))
                        .addLoreLine(Component.literal("ID: ${item.itemId}").withStyle(ChatFormatting.DARK_GRAY))
                        .addLoreLine(Component.literal("카테고리: ${item.category}").withStyle(ChatFormatting.GRAY))
                        .addLoreLine(Component.literal("최저 매도가 (즉시구매): $sellText").withStyle(ChatFormatting.GREEN))
                        .addLoreLine(Component.literal("최고 매수가 (즉시판매): $buyText").withStyle(ChatFormatting.GOLD))
                        .addLoreLine(Component.literal("클릭하여 상세 거래 열기").withStyle(ChatFormatting.YELLOW))
                        .setCallback(Runnable {
                            selectedItem = item to summary
                            selectedItemId = item.itemId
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
        title = Component.literal("Suit Bazaar v2 — ${item.displayName}")

        val iconItem = BazaarItemResolver.resolveItem(item.itemId) ?: Items.PAPER
        val maxStack = iconItem.defaultMaxStackSize.coerceIn(1, 64)
        val max36Capacity = maxInstantBuyCapacity(maxStack)
        val buyText = summary.bestBuyPrice?.let { "$it 코인 (${summary.totalBuyVolume}개)" } ?: "주문 없음"
        val sellText = summary.bestSellPrice?.let { "$it 코인 (${summary.totalSellVolume}개)" } ?: "매물 없음"
        val spreadText = if (summary.bestSellPrice != null && summary.bestBuyPrice != null) {
            "${summary.bestSellPrice - summary.bestBuyPrice} 코인"
        } else {
            "-"
        }

        // Row 1 (13): Item summary card
        setSlot(
            13,
            GuiElementBuilder(iconItem)
                .setName(Component.literal(item.displayName).withStyle(ChatFormatting.AQUA))
                .addLoreLine(Component.literal("ID: ${item.itemId} | 카테고리: ${item.category}").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("최저 매도가 (즉시구매): $sellText").withStyle(ChatFormatting.GREEN))
                .addLoreLine(Component.literal("최고 매수가 (즉시판매): $buyText").withStyle(ChatFormatting.GOLD))
                .addLoreLine(Component.literal("스프레드: $spreadText | 36칸 최대 수용: ${max36Capacity}개").withStyle(ChatFormatting.DARK_GRAY))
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
                    .addLoreLine(Component.literal("슬리피지 보호 상한: 최대 $buyCap 코인/개 (+5%)").withStyle(ChatFormatting.YELLOW))
                    .addLoreLine(Component.literal("36칸 인벤 수용량 사전 검사 적용 (최대 ${max36Capacity}개)").withStyle(ChatFormatting.DARK_GRAY))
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
        setSlot(
            24,
            if (buyCap != null) {
                GuiElementBuilder(Items.OAK_SIGN)
                    .setName(Component.literal("즉시 구매 — 수량 직접 입력").withStyle(ChatFormatting.AQUA))
                    .addLoreLine(Component.literal("표지판에 1..${max36Capacity} 입력 (+5% 슬리피지 보호)").withStyle(ChatFormatting.YELLOW))
                    .addLoreLine(Component.literal("36칸 인벤토리 수용량 사전 검사 적용 (INV-INST-001)").withStyle(ChatFormatting.GRAY))
                    .setCallback(Runnable {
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

        // Row 3 (28..33): Instant Sell x1, x16, x64, x128, x256, Custom Sign
        val sellFloor = summary.bestBuyPrice?.let { computeSellSlippageFloor(it) }
        for ((qty, slot) in SELL_AMOUNTS) {
            val btnIcon = if (qty >= 128) Items.GOLD_BLOCK else Items.GOLD_INGOT
            val builder = if (sellFloor != null) {
                GuiElementBuilder(btnIcon, qty.coerceAtMost(64))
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
        setSlot(
            33,
            if (sellFloor != null) {
                GuiElementBuilder(Items.OAK_SIGN)
                    .setName(Component.literal("즉시 판매 — 수량 직접 입력").withStyle(ChatFormatting.GOLD))
                    .addLoreLine(Component.literal("표지판에 1..${max36Capacity} 입력 (-5% 슬리피지 보호)").withStyle(ChatFormatting.YELLOW))
                    .addLoreLine(Component.literal("체결분만 소비, 미체결분 즉시 반환").withStyle(ChatFormatting.GRAY))
                    .setCallback(Runnable {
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

        // Row 4 (39, 41): 2-step Limit Orders via SuitInputGui
        val buyOrderHint = summary.bestBuyPrice?.let { price ->
            val suggested = if (price < MAX_LIMIT_ORDER_UNIT_PRICE) price + 1 else MAX_LIMIT_ORDER_UNIT_PRICE
            "추천: $suggested 코인"
        } ?: "개당 단가 (코인)"
        setSlot(
            39,
            GuiElementBuilder(Items.HOPPER)
                .setName(Component.literal("지정가 매수 주문 등록 (표지판 2단계)").withStyle(ChatFormatting.GREEN))
                .addLoreLine(Component.literal("1단계 수량 → 2단계 단가 입력 후 BUY 에스크로 예치").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("현재 최고 매수가: $buyText").withStyle(ChatFormatting.YELLOW))
                .setCallback(Runnable {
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
                .addLoreLine(Component.literal("1단계 수량 → 2단계 단가 입력 후 SELL 에스크로 예치").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("현재 최저 매도가: $sellText").withStyle(ChatFormatting.YELLOW))
                .setCallback(Runnable {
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

        renderBottomBar(totalPages = 1, inDetailView = true)
    }

    private fun renderBottomBar(totalPages: Int, inDetailView: Boolean) {
        if (inDetailView) {
            setSlot(
                45,
                GuiElementBuilder(Items.ARROW)
                    .setName(Component.literal("카테고리 목록으로 돌아가기").withStyle(ChatFormatting.YELLOW))
                    .setCallback(Runnable {
                        selectedItem = null
                        selectedItemId = null
                        renderCurrentView()
                    })
                    .build()
            )
        } else {
            if (page > 0) {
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
            val searchTitle = searchQuery?.let { "품목 검색 중: \"$it\"" } ?: "품목 검색 (표지판 입력)"
            setSlot(
                46,
                GuiElementBuilder(Items.OAK_SIGN)
                    .setName(Component.literal(searchTitle).withStyle(ChatFormatting.AQUA))
                    .addLoreLine(Component.literal("좌클릭: 이름/ID/카테고리 검색 입력").withStyle(ChatFormatting.YELLOW))
                    .addLoreLine(Component.literal("우클릭: 검색어 초기화").withStyle(ChatFormatting.GRAY))
                    .setCallback { _, clickType, _, _ ->
                        if (clickType.isRight) {
                            if (searchQuery != null) {
                                searchQuery = null
                                page = 0
                                renderCurrentView()
                            }
                        } else {
                            SuitInputGui.promptText(
                                player = viewer,
                                promptLines = listOf("^^^^^^^^^^^^^^^", "검색어 입력 (이름/ID)", "빈칸 완료 시 취소"),
                                maxLength = 24,
                                onSubmit = { query ->
                                    searchQuery = query
                                    page = 0
                                    reopenSameContext(bypassCooldown = false)
                                },
                                onCancel = { reopenSameContext(bypassCooldown = false) }
                            )
                        }
                    }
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
                CategoryTab(CATEGORY_ALL, 0, Items.NETHER_STAR, "전체 품목 (ALL)"),
                CategoryTab(CATEGORY_EXOSUIT_PARTS, 9, Items.NETHERITE_CHESTPLATE, "외골격 부품 (EXOSUIT_PARTS)"),
                CategoryTab(CATEGORY_AMMO_FUEL, 18, Items.REDSTONE, "무장 · 탄약 · 연료 (AMMO_FUEL)"),
                CategoryTab(CATEGORY_MATERIALS, 27, Items.IRON_INGOT, "원자재 · 합금 (MATERIALS)"),
                CategoryTab(CATEGORY_GENERAL, 36, Items.CHEST, "일반 · 기타 (GENERAL)")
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

        fun maxInstantBuyCapacity(maxStackSize: Int): Int =
            maxStackSize.coerceIn(1, 64) * 36

        /**
         * Pure deterministic catalog filter (`ADR-022`).
         * Custom DB categories outside [DEDICATED_CATEGORIES] are automatically accommodated under `GENERAL`
         * as well as `ALL`, and searchable by category name, display name, or item ID.
         */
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
            bypassCooldown: Boolean = false
        ) {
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
            BazaarMarketGui(
                viewer = player,
                initialCategory = initialCategory,
                initialSearch = initialSearch,
                initialItemId = initialItemId,
                initialPage = initialPage,
                initialBypassCooldown = bypassCooldown
            ).open()
        }
    }
}
