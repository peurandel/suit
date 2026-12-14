package prd.minecraft.suit.auction.gui

import com.fasterxml.jackson.databind.ObjectMapper
import eu.pb4.sgui.api.elements.GuiElementBuilder
import eu.pb4.sgui.api.gui.SimpleGui
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.minecraft.ChatFormatting
import net.minecraft.network.chat.ClickEvent
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.HoverEvent
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.inventory.MenuType
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import prd.minecraft.suit.auction.AuctionBrowseModeFilter
import prd.minecraft.suit.auction.AuctionCategory
import prd.minecraft.suit.auction.AuctionCoordinator
import prd.minecraft.suit.auction.AuctionItemCodec
import prd.minecraft.suit.auction.AuctionListingMode
import prd.minecraft.suit.auction.AuctionListingRecord
import prd.minecraft.suit.auction.AuctionListingStatus
import prd.minecraft.suit.auction.AuctionQueryFilter
import prd.minecraft.suit.auction.AuctionSortOrder
import prd.minecraft.suit.auction.auctionConfig
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.gui.SuitGuiApi
import prd.minecraft.suit.core.gui.SuitGuiLayout
import prd.minecraft.suit.core.gui.SuitInputGui
import prd.minecraft.suit.core.gui.SuitUiSounds
import prd.minecraft.suit.thread.ServerSessionGuard
import java.time.Duration
import java.time.Instant

/**
 * Sorted, filtered, and searchable Non-Fungible Auction House browser & detail GUI (`ADR-027`, `ADR-028`).
 */
class AuctionHouseGui private constructor(
    private val viewer: ServerPlayer,
    initialCategory: AuctionCategory = AuctionCategory.ALL,
    initialModeFilter: AuctionBrowseModeFilter = AuctionBrowseModeFilter.ALL,
    initialSortOrder: AuctionSortOrder = AuctionSortOrder.ENDING_SOON,
    initialSearchQuery: String = "",
    initialMineOnly: Boolean = false,
    initialShowroomOnly: Boolean = false,
    initialListingId: Long? = null
) : SimpleGui(MenuType.GENERIC_9x6, viewer, false) {

    private var category: AuctionCategory = initialCategory
    private var modeFilter: AuctionBrowseModeFilter = initialModeFilter
    private var sortOrder: AuctionSortOrder = initialSortOrder
    private var searchQuery: String = initialSearchQuery
    private var mineOnly: Boolean = initialMineOnly
    private var showroomOnly: Boolean = initialShowroomOnly
    private var page: Int = 0
    private var totalCount: Int = 0
    private var listings: List<AuctionListingRecord> = emptyList()
    private var detailListingId: Long? = initialListingId
    private var detailListing: AuctionListingRecord? = null
    private var generation: Long = 0L

    init {
        setLockPlayerInventory(true)
        title = Component.literal("Suit 비대체 경매장 (/ah)")
        renderLoading()
    }

    override fun onOpen() {
        super.onOpen()
        refreshAsync()
    }

    override fun onTick() {
        if (SuitCoreRuntime.isShuttingDown ||
            !ServerSessionGuard.isLivePlayer(viewer) ||
            SuitGuiApi.reevaluateContainerAccess(viewer) == SuitGuiApi.ZoneContainerAccessState.DENY_CLOSED
        ) {
            close()
            return
        }
        super.onTick()
    }

    private fun renderLoading() {
        for (i in 0 until 54) clearSlot(i)
        setSlot(
            22,
            GuiElementBuilder(Items.CLOCK)
                .setName(Component.literal("경매 목록을 불러오는 중...").withStyle(ChatFormatting.YELLOW))
                .build()
        )
    }

    private fun refreshAsync() {
        if (SuitCoreRuntime.isShuttingDown || !ServerSessionGuard.isLivePlayer(viewer)) {
            if (isOpen) close()
            return
        }
        val service = AuctionCoordinator.serviceOrNull() ?: run {
            viewer.sendSystemMessage(Component.literal("[경매장] 서버 저장소가 아직 준비되지 않았습니다.").withStyle(ChatFormatting.RED))
            if (isOpen) close()
            return
        }
        val gen = ++generation
        val playerUuid = viewer.uuid
        val server = viewer.level().server
        val selectedId = detailListingId
        val filter = AuctionQueryFilter(
            category = category,
            modeFilter = modeFilter,
            sortOrder = sortOrder,
            searchQuery = searchQuery,
            sellerUuid = if (mineOnly) playerUuid else null,
            onlyPromotedShowroom = showroomOnly,
            includeOnlyActive = true,
            page = page,
            pageSize = 27
        )

        SuitCoreRuntime.ioScope.launch {
            try {
                if (selectedId != null) {
                    val rec = service.getListing(selectedId)
                    ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, viewer) {
                        if (!isOpen || gen != generation) return@runOnValidatedPlayer
                        detailListing = rec
                        renderDetailView()
                    }
                } else {
                    val pageRes = service.queryListings(filter)
                    ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, viewer) {
                        if (!isOpen || gen != generation) return@runOnValidatedPlayer
                        listings = pageRes.items
                        totalCount = pageRes.totalCount
                        page = pageRes.page
                        renderCatalogView()
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("AuctionHouseGui load failed for {}", playerUuid, ex)
                ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, viewer) {
                    if (!isOpen || gen != generation) return@runOnValidatedPlayer
                    viewer.sendSystemMessage(Component.literal("[경매장] 경매 목록 조회 중 오류가 발생했습니다.").withStyle(ChatFormatting.RED))
                    close()
                }
            }
        }
    }

    private fun renderCatalogView() {
        for (i in 0 until 54) clearSlot(i)
        val totalPages = ((totalCount + 26) / 27).coerceAtLeast(1)
        val filterLabel = buildString {
            append(category.displayName)
            if (showroomOnly) append(" | 럭셔리")
            if (mineOnly) append(" | 내 매물")
        }
        title = Component.literal("경매장 [$filterLabel] (${page + 1}/$totalPages)")

        // Row 0 (slots 0..8): Category tabs (hide BUILDING_BPC when suit-construction is absent) + sort + search
        val tabs = visibleCategories()
        for ((idx, cat) in tabs.take(7).withIndex()) {
            val active = cat == category
            val icon = when (cat) {
                AuctionCategory.ALL -> Items.COMPASS
                AuctionCategory.SUIT -> Items.NETHERITE_CHESTPLATE
                AuctionCategory.WEAPON -> Items.NETHERITE_SWORD
                AuctionCategory.TOOL_ARMOR -> Items.ENCHANTED_BOOK
                AuctionCategory.BLUEPRINT_SLB -> Items.PAPER
                AuctionCategory.BUILDING_BPC -> Items.OAK_SAPLING
                AuctionCategory.MISC -> Items.NETHER_STAR
            }
            val b = GuiElementBuilder(icon)
                .setName(Component.literal(cat.displayName).withStyle(if (active) ChatFormatting.GOLD else ChatFormatting.GRAY))
                .setCallback(Runnable {
                    SuitUiSounds.playClick(viewer)
                    category = cat
                    page = 0
                    refreshAsync()
                })
            if (active) b.glow()
            setSlot(idx, b.build())
        }

        setSlot(
            7,
            GuiElementBuilder(Items.HOPPER)
                .setName(Component.literal("정렬: ${sortOrder.displayName}").withStyle(ChatFormatting.AQUA))
                .addLoreLine(Component.literal("클릭하여 정렬 기준 변경").withStyle(ChatFormatting.GRAY))
                .setCallback(Runnable {
                    SuitUiSounds.playClick(viewer)
                    val all = AuctionSortOrder.entries
                    sortOrder = all[(sortOrder.ordinal + 1) % all.size]
                    page = 0
                    refreshAsync()
                })
                .build()
        )
        setSlot(
            8,
            GuiElementBuilder(Items.NAME_TAG)
                .setName(Component.literal(if (searchQuery.isBlank()) "검색 (클릭)" else "검색 중: \"$searchQuery\"").withStyle(ChatFormatting.YELLOW))
                .addLoreLine(Component.literal("좌클릭: 검색어 입력 (취소 시 유지)").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("우클릭: 검색어 초기화").withStyle(ChatFormatting.GRAY))
                .setCallback { _, clickType, _, _ ->
                    SuitUiSounds.playClick(viewer)
                    if (clickType.isRight) {
                        if (searchQuery.isNotBlank()) {
                            searchQuery = ""
                            page = 0
                            refreshAsync()
                        }
                    } else {
                        SuitInputGui.promptText(
                            player = viewer,
                            promptLines = listOf("^^^^^^^^^^^^^^^", "경매 물품 검색어", "빈칸 완료 시 유지"),
                            maxLength = 15,
                            onSubmit = { query ->
                                val nextQuery = query.trim().ifEmpty { searchQuery }
                                openFor(viewer, category, modeFilter, sortOrder, nextQuery, mineOnly, showroomOnly, null)
                            },
                            onCancel = {
                                openFor(viewer, category, modeFilter, sortOrder, searchQuery, mineOnly, showroomOnly, null)
                            }
                        )
                    }
                }
                .build()
        )

        // Rows 1..3 (slots 9..35): up to 27 items per page
        if (listings.isEmpty()) {
            setSlot(
                22,
                GuiElementBuilder(Items.PAPER)
                    .setName(Component.literal("조건에 맞는 활성 경매가 없습니다.").withStyle(ChatFormatting.GRAY))
                    .build()
            )
        } else {
            val lookup = viewer.level().registryAccess()
            val now = Instant.now()
            for ((idx, rec) in listings.take(27).withIndex()) {
                val baseStack = AuctionItemCodec.decodeStack(rec.itemPayloadBytes, lookup)
                    .takeIf { !it.isEmpty }
                    ?: ItemStack(Items.CHEST, 1)
                val remaining = formatRemaining(now, rec.expiresAt)
                val b = GuiElementBuilder.from(baseStack)
                    .setName(Component.literal("#${rec.listingId} ${rec.itemDisplayName}").withStyle(ChatFormatting.AQUA))
                    .addLoreLine(Component.literal("분류: ${rec.category.displayName} | 방식: ${rec.listingMode.displayName}").withStyle(ChatFormatting.GRAY))
                if (rec.listingMode != AuctionListingMode.BIN) {
                    val cur = rec.highestBid ?: rec.startingPrice
                    val bidPrefix = if (rec.bidCount == 0) "시작가" else "현재 입찰가 (${rec.bidCount}회)"
                    b.addLoreLine(Component.literal("$bidPrefix: ${String.format("%,d", cur)} 코인").withStyle(ChatFormatting.YELLOW))
                }
                if (rec.binPrice != null) {
                    b.addLoreLine(Component.literal("즉시구매가: ${String.format("%,d", rec.binPrice)} 코인").withStyle(ChatFormatting.GREEN))
                }
                if (rec.showroomPromoted) {
                    b.addLoreLine(Component.literal("★ 럭셔리 전시장 홍보 매물").withStyle(ChatFormatting.LIGHT_PURPLE))
                }
                b.addLoreLine(Component.literal("남은 시간: $remaining").withStyle(ChatFormatting.GOLD))
                b.addLoreLine(Component.literal("클릭하여 상세 보기 · 입찰 · 구매").withStyle(ChatFormatting.WHITE))
                b.setCallback(Runnable {
                    SuitUiSounds.playClick(viewer)
                    detailListingId = rec.listingId
                    refreshAsync()
                })
                setSlot(9 + idx, b.build())
            }
        }

        // Row 4 (slots 36..44): Filters & Quick Actions cleanly separated from Bottom Bar
        setSlot(
            37,
            GuiElementBuilder(Items.CLOCK)
                .setName(Component.literal("거래 필터: ${modeFilter.displayName}").withStyle(ChatFormatting.AQUA))
                .setCallback(Runnable {
                    SuitUiSounds.playToggle(viewer)
                    val all = AuctionBrowseModeFilter.entries
                    modeFilter = all[(modeFilter.ordinal + 1) % all.size]
                    page = 0
                    refreshAsync()
                })
                .build()
        )
        setSlot(
            38,
            GuiElementBuilder(if (showroomOnly) Items.DIAMOND_BLOCK else Items.BEACON)
                .setName(Component.literal("전시장 홍보만 보기: ${if (showroomOnly) "켜짐" else "꺼짐"}").withStyle(ChatFormatting.LIGHT_PURPLE))
                .setCallback(Runnable {
                    showroomOnly = !showroomOnly
                    SuitUiSounds.playToggle(viewer, showroomOnly)
                    page = 0
                    refreshAsync()
                })
                .build()
        )
        setSlot(
            39,
            GuiElementBuilder(if (mineOnly) Items.GOLD_BLOCK else Items.CHEST)
                .setName(Component.literal("내 매물만 보기: ${if (mineOnly) "켜짐" else "꺼짐"}").withStyle(ChatFormatting.GOLD))
                .setCallback(Runnable {
                    mineOnly = !mineOnly
                    SuitUiSounds.playToggle(viewer, mineOnly)
                    page = 0
                    refreshAsync()
                })
                .build()
        )
        setSlot(
            41,
            GuiElementBuilder(Items.ANVIL)
                .setName(Component.literal("새 경매 등록 (/ah sell)").withStyle(ChatFormatting.GREEN))
                .addLoreLine(Component.literal("오른손에 든 비대체 장비를 경매에 등록합니다.").withStyle(ChatFormatting.GRAY))
                .setCallback(Runnable {
                    SuitUiSounds.playClick(viewer)
                    AuctionListingCreateGui.openFor(viewer)
                })
                .build()
        )
        setSlot(
            43,
            GuiElementBuilder(Items.CHEST_MINECART)
                .setName(Component.literal("경매 정산 수령 (/ah claim)").withStyle(ChatFormatting.GREEN))
                .addLoreLine(Component.literal("미수령 경매 대금 및 낙찰/반환 아이템을 수령합니다.").withStyle(ChatFormatting.GRAY))
                .setCallback(Runnable {
                    SuitUiSounds.playClick(viewer)
                    AuctionCoordinator.claimAllAuctionDeliveries(viewer) {
                        if (isOpen) refreshAsync()
                    }
                })
                .build()
        )

        SuitGuiLayout.renderBottomBar(
            gui = this,
            page = page,
            totalPages = totalPages,
            onPrev = {
                SuitUiSounds.playClick(viewer)
                page--
                refreshAsync()
            },
            onNext = {
                SuitUiSounds.playClick(viewer)
                page++
                refreshAsync()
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

    private fun renderDetailView() {
        for (i in 0 until 54) clearSlot(i)
        val rec = detailListing
        if (rec == null) {
            setSlot(
                22,
                GuiElementBuilder(Items.BARRIER)
                    .setName(Component.literal("매물을 찾을 수 없습니다.").withStyle(ChatFormatting.RED))
                    .build()
            )
            SuitGuiLayout.renderBottomBar(
                gui = this,
                backLabel = "목록으로 돌아가기",
                onBack = {
                    SuitUiSounds.playClick(viewer)
                    detailListingId = null
                    refreshAsync()
                },
                onClose = {
                    SuitUiSounds.playClick(viewer)
                    close()
                }
            )
            return
        }

        val statusLabel = when (rec.status) {
            AuctionListingStatus.ACTIVE -> "진행 중"
            AuctionListingStatus.SOLD -> "거래 완료"
            AuctionListingStatus.EXPIRED -> "만료됨"
            AuctionListingStatus.CANCELLED -> "취소됨"
        }
        title = Component.literal("경매 상세 #${rec.listingId} ($statusLabel)")
        val lookup = viewer.level().registryAccess()
        val cfg = DynamicParameterRegistry.snapshot().auctionConfig
        val stack = AuctionItemCodec.decodeStack(rec.itemPayloadBytes, lookup).takeIf { !it.isEmpty } ?: ItemStack(Items.CHEST, 1)
        val now = Instant.now()
        val remaining = formatRemaining(now, rec.expiresAt)

        val summaryCard = GuiElementBuilder.from(stack)
            .setName(Component.literal("#${rec.listingId} ${rec.itemDisplayName}").withStyle(ChatFormatting.AQUA))
            .addLoreLine(Component.literal("상태: $statusLabel | 남은 시간: $remaining").withStyle(ChatFormatting.GOLD))
            .addLoreLine(Component.literal("판매자: ${rec.sellerUuid.toString().take(8)} | 분류: ${rec.category.displayName}").withStyle(ChatFormatting.GRAY))
            .addLoreLine(
                Component.literal(
                    "시작가: ${String.format("%,d", rec.startingPrice)} | 즉시구매가: ${rec.binPrice?.let { String.format("%,d", it) } ?: "-"}"
                ).withStyle(ChatFormatting.YELLOW)
            )
            .addLoreLine(
                Component.literal(
                    "현재 입찰: ${rec.highestBid?.let { String.format("%,d", it) } ?: "-"} (${rec.bidCount}회)"
                ).withStyle(ChatFormatting.GREEN)
            )
        for (specLine in parseSpecSummaryLines(rec.specSummaryJson).take(6)) {
            summaryCard.addLoreLine(Component.literal(" • $specLine").withStyle(ChatFormatting.GRAY))
        }
        setSlot(13, summaryCard.build())

        val access = SuitGuiApi.reevaluateContainerAccess(viewer)
        val canTradeHere = access == SuitGuiApi.ZoneContainerAccessState.ALLOW_FULL
        val isSeller = rec.sellerUuid == viewer.uuid
        val isActive = rec.status == AuctionListingStatus.ACTIVE && now.isBefore(rec.expiresAt)

        // Bid button
        if (isActive && !isSeller && rec.listingMode != AuctionListingMode.BIN) {
            val minNext = cfg.computeMinimumNextBid(rec)
            val blockedByBin = rec.binPrice != null && minNext >= rec.binPrice
            val canBidNow = canTradeHere && !blockedByBin
            setSlot(
                29,
                GuiElementBuilder(if (blockedByBin) Items.BARRIER else Items.GOLD_INGOT)
                    .setName(
                        Component.literal(
                            when {
                                !canTradeHere -> "보안 구역 상태에서는 입찰 불가"
                                blockedByBin -> "즉시구매가를 이용하세요 (입찰 상한 도달)"
                                else -> "입찰하기 (최소 ${String.format("%,d", minNext)} 코인)"
                            }
                        ).withStyle(if (canBidNow) ChatFormatting.GOLD else ChatFormatting.RED)
                    )
                    .addLoreLine(
                        Component.literal(
                            if (blockedByBin) "최소 상회 금액(${String.format("%,d", minNext)})이 즉시구매가 이상입니다."
                            else "최소 상회 금액: ${String.format("%,d", minNext)} 코인"
                        ).withStyle(ChatFormatting.GRAY)
                    )
                    .apply {
                        if (canBidNow) {
                            glow()
                            setCallback(Runnable {
                                SuitUiSounds.playClick(viewer)
                                val maxAllowed = (rec.binPrice?.minus(1L) ?: 1_000_000_000_000L).coerceAtLeast(minNext)
                                SuitInputGui.promptPositiveLong(
                                    player = viewer,
                                    label = "입찰 금액",
                                    min = minNext,
                                    max = maxAllowed,
                                    extraHint = "최소 $minNext 코인",
                                    onSubmit = { amount ->
                                        AuctionCoordinator.placeBid(viewer, rec.listingId, amount) {
                                            openFor(viewer, category, modeFilter, sortOrder, searchQuery, mineOnly, showroomOnly, rec.listingId)
                                        }
                                    },
                                    onCancel = {
                                        openFor(viewer, category, modeFilter, sortOrder, searchQuery, mineOnly, showroomOnly, rec.listingId)
                                    },
                                    onTickGuard = {
                                        SuitGuiApi.reevaluateContainerAccess(viewer) == SuitGuiApi.ZoneContainerAccessState.ALLOW_FULL
                                    }
                                )
                            })
                        }
                    }
                    .build()
            )
        }

        // Buy Now button
        if (isActive && !isSeller && rec.listingMode != AuctionListingMode.AUCTION && rec.binPrice != null) {
            val taxText = String.format("%.1f%%", cfg.salesTaxRate * 100.0)
            setSlot(
                31,
                GuiElementBuilder(Items.EMERALD_BLOCK)
                    .setName(
                        Component.literal(
                            if (canTradeHere) "즉시 구매 (${String.format("%,d", rec.binPrice)} 코인)" else "보안 구역 상태에서는 즉시 구매 불가"
                        ).withStyle(if (canTradeHere) ChatFormatting.GREEN else ChatFormatting.RED)
                    )
                    .addLoreLine(Component.literal("낙찰세 $taxText 적용 | 구매 아이템은 /claim 수령").withStyle(ChatFormatting.GRAY))
                    .apply {
                        if (canTradeHere) {
                            glow()
                            setCallback(Runnable {
                                SuitUiSounds.playClick(viewer)
                                AuctionCoordinator.buyNow(viewer, rec.listingId) {
                                    if (isOpen) refreshAsync()
                                }
                            })
                        }
                    }
                    .build()
            )
        }

        // Seller cancel button (only if 0 bids)
        if (isActive && isSeller && rec.bidCount == 0) {
            setSlot(
                33,
                GuiElementBuilder(Items.REDSTONE_BLOCK)
                    .setName(Component.literal("경매 취소 (입찰 0건)").withStyle(ChatFormatting.RED))
                    .addLoreLine(Component.literal("등록 수수료는 환불되지 않으며, 아이템은 /claim 으로 반환됩니다.").withStyle(ChatFormatting.GRAY))
                    .setCallback(Runnable {
                        SuitUiSounds.playClick(viewer)
                        AuctionCoordinator.cancelListing(viewer, rec.listingId) {
                            detailListingId = null
                            if (isOpen) refreshAsync()
                        }
                    })
                    .build()
            )
        }

        // Copyable SLB1 loadout code button if present
        val loadoutCode = rec.suitLoadoutCode?.takeIf { it.isNotBlank() }
        if (loadoutCode != null) {
            setSlot(
                35,
                GuiElementBuilder(Items.WRITABLE_BOOK)
                    .setName(Component.literal("청사진 코드 복사 (SLB1:)").withStyle(ChatFormatting.LIGHT_PURPLE))
                    .addLoreLine(Component.literal("클릭 시 채팅창에 클립보드 복사 버튼을 출력합니다.").withStyle(ChatFormatting.GRAY))
                    .setCallback(Runnable {
                        SuitUiSounds.playSuccess(viewer)
                        val copyBtn = Component.literal("[클릭하여 로드아웃 코드 복사]")
                            .withStyle { s ->
                                s.withColor(ChatFormatting.AQUA)
                                    .withUnderlined(true)
                                    .withClickEvent(ClickEvent.CopyToClipboard(loadoutCode))
                                    .withHoverEvent(HoverEvent.ShowText(Component.literal("클립보드에 SLB1: 코드 복사")))
                            }
                        viewer.sendSystemMessage(
                            Component.literal("[경매장] #${rec.listingId} 로드아웃: ")
                                .withStyle(ChatFormatting.GOLD)
                                .append(copyBtn)
                        )
                    })
                    .build()
            )
        }

        SuitGuiLayout.renderBottomBar(
            gui = this,
            backLabel = "목록으로 돌아가기",
            onBack = {
                SuitUiSounds.playClick(viewer)
                detailListingId = null
                detailListing = null
                refreshAsync()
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

    companion object {
        private val jsonMapper = ObjectMapper()

        internal fun visibleCategories(
            constructionLoaded: Boolean = SuitCoreRuntime.registry.isModuleLoaded("suit-construction")
        ): List<AuctionCategory> = AuctionCategory.entries.filter {
            it != AuctionCategory.BUILDING_BPC || constructionLoaded
        }

        internal fun parseSpecSummaryLines(specSummaryJson: String): List<String> {
            val tree = runCatching { jsonMapper.readTree(specSummaryJson) }.getOrNull() ?: return emptyList()
            if (!tree.isObject || tree.isEmpty) return emptyList()
            val labelMap = mapOf(
                "blueprintId" to "설계도",
                "corePart" to "코어",
                "armorPart" to "장갑",
                "propulsionPart" to "추진",
                "framePart" to "프레임",
                "weapons" to "무장",
                "deploymentMode" to "전개 방식",
                "sealed" to "봉인 여부",
                "tuningCount" to "튜닝 횟수",
                "weaponKey" to "무기 종류",
                "ammoKey" to "탄종"
            )
            val lines = ArrayList<String>()
            val it = tree.properties().iterator()
            while (it.hasNext()) {
                val (k, v) = it.next()
                if (k == "suitUuid" || v.isNull) continue
                val label = labelMap[k] ?: k
                val valStr = when {
                    v.isBoolean -> if (v.asBoolean()) "예" else "아니오"
                    v.isTextual -> v.asText()
                    else -> v.toString()
                }.trim()
                if (valStr.isNotEmpty() && valStr != "{}" && valStr != "[]") {
                    lines.add("$label: ${valStr.take(40)}")
                }
            }
            return lines
        }

        fun openFor(
            player: ServerPlayer,
            category: AuctionCategory = AuctionCategory.ALL,
            modeFilter: AuctionBrowseModeFilter = AuctionBrowseModeFilter.ALL,
            sortOrder: AuctionSortOrder = AuctionSortOrder.ENDING_SOON,
            searchQuery: String = "",
            mineOnly: Boolean = false,
            showroomOnly: Boolean = false,
            listingId: Long? = null
        ) {
            if (SuitCoreRuntime.isShuttingDown) {
                player.sendSystemMessage(Component.literal("[경매장] 서버 종료 중에는 열 수 없습니다.").withStyle(ChatFormatting.RED))
                return
            }
            if (!ServerSessionGuard.isLivePlayer(player)) return
            if (SuitGuiApi.reevaluateContainerAccess(player) == SuitGuiApi.ZoneContainerAccessState.DENY_CLOSED) {
                SuitUiSounds.playError(player)
                player.sendSystemMessage(Component.literal("[경매장] 현재 보안 구역 상태에서는 경매장을 열 수 없습니다.").withStyle(ChatFormatting.RED))
                return
            }
            if (AuctionCoordinator.serviceOrNull() == null) {
                player.sendSystemMessage(Component.literal("[경매장] 서버 저장소가 아직 준비되지 않았습니다.").withStyle(ChatFormatting.RED))
                return
            }
            SuitGuiApi.prepareGuiOpen(player, "suit_auction_house")
            AuctionHouseGui(
                viewer = player,
                initialCategory = category,
                initialModeFilter = modeFilter,
                initialSortOrder = sortOrder,
                initialSearchQuery = searchQuery,
                initialMineOnly = mineOnly,
                initialShowroomOnly = showroomOnly,
                initialListingId = listingId
            ).open()
        }

        internal fun formatRemaining(now: Instant, expiresAt: Instant): String {
            val sec = Duration.between(now, expiresAt).seconds
            if (sec <= 0L) return "만료 처리 대기"
            val hours = sec / 3600L
            val mins = (sec % 3600L) / 60L
            val remSec = sec % 60L
            return when {
                hours > 0L -> "${hours}시간 ${mins}분"
                mins > 0L -> "${mins}분 ${remSec}초"
                else -> "${remSec}초"
            }
        }
    }
}
