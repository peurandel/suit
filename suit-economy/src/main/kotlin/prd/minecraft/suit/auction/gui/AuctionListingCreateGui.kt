package prd.minecraft.suit.auction.gui

import eu.pb4.sgui.api.elements.GuiElementBuilder
import eu.pb4.sgui.api.gui.SimpleGui
import net.minecraft.ChatFormatting
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.inventory.MenuType
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import prd.minecraft.suit.auction.AuctionConfigSnapshot
import prd.minecraft.suit.auction.AuctionCoordinator
import prd.minecraft.suit.auction.AuctionDurationBucket
import prd.minecraft.suit.auction.AuctionListingMode
import prd.minecraft.suit.auction.auctionConfig
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.gui.SuitGuiApi
import prd.minecraft.suit.core.gui.SuitInputGui
import prd.minecraft.suit.thread.ServerSessionGuard

/**
 * Interactive server-side GUI (`/ah sell`) for configuring & submitting a Non-Fungible Auction House listing
 * from the item held in the player's main hand (`ADR-027`, `INV-AUC-001 ~ 003`).
 */
class AuctionListingCreateGui private constructor(
    private val viewer: ServerPlayer,
    private val heldItemSnapshot: ItemStack,
    initialMode: AuctionListingMode = AuctionListingMode.BIN,
    initialStartPrice: Long,
    initialBinPrice: Long?,
    initialDuration: AuctionDurationBucket = AuctionDurationBucket.H24,
    initialShowroom: Boolean = false
) : SimpleGui(MenuType.GENERIC_9x3, viewer, false) {

    private var mode: AuctionListingMode = initialMode
    private var startPrice: Long = initialStartPrice
    private var binPrice: Long? = initialBinPrice
    private var duration: AuctionDurationBucket = initialDuration
    private var requestShowroom: Boolean = initialShowroom

    init {
        setLockPlayerInventory(true)
        title = Component.literal("경매 매물 등록 (/ah sell)")
        render()
    }

    override fun onTick() {
        if (SuitCoreRuntime.isShuttingDown ||
            !ServerSessionGuard.isLivePlayer(viewer) ||
            SuitGuiApi.reevaluateContainerAccess(viewer) != SuitGuiApi.ZoneContainerAccessState.ALLOW_FULL
        ) {
            close()
            return
        }
        super.onTick()
    }

    private fun render() {
        for (i in 0 until 27) clearSlot(i)
        val cfg = DynamicParameterRegistry.snapshot().auctionConfig
        val basePrice = when (mode) {
            AuctionListingMode.BIN -> (binPrice ?: cfg.minStartPrice).coerceAtLeast(cfg.minStartPrice)
            AuctionListingMode.AUCTION -> startPrice.coerceAtLeast(cfg.minStartPrice)
            AuctionListingMode.BOTH -> startPrice.coerceAtLeast(cfg.minStartPrice)
        }
        val listingFee = cfg.computeListingFee(basePrice, duration)
        val showroomFee = if (requestShowroom) cfg.showroomSuitListingFee else 0L
        val totalUpfrontFee = listingFee + showroomFee

        setSlot(
            4,
            GuiElementBuilder.from(heldItemSnapshot.copy())
                .addLoreLine(Component.literal("등록 방식: ${mode.displayName}").withStyle(ChatFormatting.AQUA))
                .addLoreLine(Component.literal("선차감 수수료: $totalUpfrontFee 코인 (유찰/취소 미환불)").withStyle(ChatFormatting.YELLOW))
                .build()
        )

        // Slot 10: Mode toggle
        setSlot(
            10,
            GuiElementBuilder(Items.COMPASS)
                .setName(Component.literal("거래 방식: ${mode.displayName}").withStyle(ChatFormatting.AQUA))
                .addLoreLine(Component.literal("BIN / AUCTION / BOTH 순환").withStyle(ChatFormatting.GRAY))
                .setCallback(Runnable {
                    val all = AuctionListingMode.entries
                    mode = all[(mode.ordinal + 1) % all.size]
                    when (mode) {
                        AuctionListingMode.BIN -> {
                            binPrice = (binPrice ?: startPrice).coerceAtLeast(cfg.minStartPrice)
                        }
                        AuctionListingMode.AUCTION -> {
                            binPrice = null
                            startPrice = startPrice.coerceAtLeast(cfg.minStartPrice)
                        }
                        AuctionListingMode.BOTH -> {
                            startPrice = startPrice.coerceAtLeast(cfg.minStartPrice)
                            val curBin = binPrice ?: (startPrice * 2L)
                            binPrice = if (curBin <= startPrice) startPrice + cfg.minStartPrice else curBin
                        }
                    }
                    val nextBase = if (mode == AuctionListingMode.BIN) (binPrice ?: cfg.minStartPrice) else startPrice
                    if (nextBase < cfg.showroomSuitMinPrice) {
                        requestShowroom = false
                    }
                    render()
                })
                .build()
        )

        // Slot 11: Start price (AUCTION / BOTH)
        if (mode != AuctionListingMode.BIN) {
            setSlot(
                11,
                GuiElementBuilder(Items.GOLD_INGOT)
                    .setName(Component.literal("시작가 설정: $startPrice 코인").withStyle(ChatFormatting.GOLD))
                    .setCallback(Runnable {
                        SuitInputGui.promptPositiveLong(
                            player = viewer,
                            label = "경매 시작가",
                            min = cfg.minStartPrice,
                            max = 100_000_000_000L,
                            onSubmit = { entered ->
                                val adjustedBin = if (mode == AuctionListingMode.BOTH) {
                                    val curBin = binPrice ?: (entered * 2L)
                                    if (curBin <= entered) entered + cfg.minStartPrice else curBin
                                } else null
                                openWithState(viewer, heldItemSnapshot, mode, entered, adjustedBin, duration, requestShowroom)
                            },
                            onCancel = {
                                openWithState(viewer, heldItemSnapshot, mode, startPrice, binPrice, duration, requestShowroom)
                            },
                            onTickGuard = {
                                SuitGuiApi.reevaluateContainerAccess(viewer) == SuitGuiApi.ZoneContainerAccessState.ALLOW_FULL
                            }
                        )
                    })
                    .build()
            )
        }

        // Slot 12: BIN price (BIN / BOTH)
        if (mode != AuctionListingMode.AUCTION) {
            val shownBin = binPrice ?: cfg.minStartPrice
            setSlot(
                12,
                GuiElementBuilder(Items.EMERALD)
                    .setName(Component.literal("즉시구매가(BIN): $shownBin 코인").withStyle(ChatFormatting.GREEN))
                    .setCallback(Runnable {
                        val minRequired = if (mode == AuctionListingMode.BOTH) startPrice + 1L else cfg.minStartPrice
                        SuitInputGui.promptPositiveLong(
                            player = viewer,
                            label = "즉시구매가",
                            min = minRequired,
                            max = 100_000_000_000L,
                            onSubmit = { entered ->
                                openWithState(viewer, heldItemSnapshot, mode, startPrice, entered, duration, requestShowroom)
                            },
                            onCancel = {
                                openWithState(viewer, heldItemSnapshot, mode, startPrice, binPrice, duration, requestShowroom)
                            },
                            onTickGuard = {
                                SuitGuiApi.reevaluateContainerAccess(viewer) == SuitGuiApi.ZoneContainerAccessState.ALLOW_FULL
                            }
                        )
                    })
                    .build()
            )
        }

        // Slot 14: Duration bucket (12 / 24 / 48 / 72h)
        setSlot(
            14,
            GuiElementBuilder(Items.CLOCK)
                .setName(Component.literal("경매 기간: ${duration.label}").withStyle(ChatFormatting.YELLOW))
                .addLoreLine(Component.literal("수수료율 ${(cfg.feeRateFor(duration) * 100.0)}% (최소 ${cfg.minListingFee})").withStyle(ChatFormatting.GRAY))
                .setCallback(Runnable {
                    val all = AuctionDurationBucket.entries
                    duration = all[(duration.ordinal + 1) % all.size]
                    render()
                })
                .build()
        )

        // Slot 15: Luxury Showroom opt-in
        val eligiblePriceForShowroom = basePrice >= cfg.showroomSuitMinPrice
        setSlot(
            15,
            GuiElementBuilder(if (requestShowroom) Items.BEACON else Items.PAPER)
                .setName(Component.literal("모선 전시장 홍보: ${if (requestShowroom) "신청" else "안함"}").withStyle(ChatFormatting.LIGHT_PURPLE))
                .addLoreLine(Component.literal("슈트 최소가: ${cfg.showroomSuitMinPrice} / 추가비: ${cfg.showroomSuitListingFee}").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal(if (eligiblePriceForShowroom) "클릭하여 홍보 토글" else "가격이 최소 기준(${cfg.showroomSuitMinPrice}) 미만입니다").withStyle(ChatFormatting.DARK_GRAY))
                .setCallback(Runnable {
                    if (!eligiblePriceForShowroom && !requestShowroom) {
                        viewer.sendSystemMessage(Component.literal("[Auction] 전시장 홍보는 ${cfg.showroomSuitMinPrice} 코인 이상 슈트 매물만 가능합니다.").withStyle(ChatFormatting.YELLOW))
                    } else {
                        requestShowroom = !requestShowroom
                        render()
                    }
                })
                .build()
        )

        // Slot 22: Confirm submit
        setSlot(
            22,
            GuiElementBuilder(Items.EMERALD_BLOCK)
                .setName(Component.literal("경매 등록 확정 (수수료 $totalUpfrontFee 코인)").withStyle(ChatFormatting.GREEN))
                .addLoreLine(Component.literal("등록 후 입찰 0건 시 취소 가능하나 수수료는 환불되지 않습니다.").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("동시 활성 ${cfg.maxActivePerPlayer}칸 / 24h ${cfg.maxDailyListingsPerPlayer}회 제한").withStyle(ChatFormatting.DARK_GRAY))
                .glow()
                .setCallback(Runnable {
                    close()
                    AuctionCoordinator.submitListingFromMainHand(
                        player = viewer,
                        expectedItemSnapshot = heldItemSnapshot,
                        mode = mode,
                        startingPrice = if (mode == AuctionListingMode.BIN) (binPrice ?: cfg.minStartPrice) else startPrice,
                        binPrice = if (mode == AuctionListingMode.AUCTION) null else (binPrice ?: startPrice),
                        duration = duration,
                        requestShowroom = requestShowroom
                    )
                })
                .build()
        )

        setSlot(
            26,
            GuiElementBuilder(Items.ARROW)
                .setName(Component.literal("경매장으로 돌아가기").withStyle(ChatFormatting.YELLOW))
                .setCallback(Runnable { AuctionHouseGui.openFor(viewer) })
                .build()
        )
    }

    companion object {
        fun openFor(player: ServerPlayer) {
            if (SuitCoreRuntime.isShuttingDown || !ServerSessionGuard.isLivePlayer(player)) return
            if (SuitGuiApi.reevaluateContainerAccess(player) != SuitGuiApi.ZoneContainerAccessState.ALLOW_FULL) {
                player.sendSystemMessage(Component.literal("[Auction] 현재 보안 구역 상태에서는 경매를 등록할 수 없습니다.").withStyle(ChatFormatting.RED))
                return
            }
            val hand = player.mainHandItem
            if (hand.isEmpty) {
                player.sendSystemMessage(Component.literal("[Auction] 오른손에 경매에 등록할 아이템을 먼저 들고 실행하세요.").withStyle(ChatFormatting.YELLOW))
                return
            }
            val cfg: AuctionConfigSnapshot = DynamicParameterRegistry.snapshot().auctionConfig
            val defaultPrice = cfg.minStartPrice.coerceAtLeast(100L)
            openWithState(player, hand.copy(), AuctionListingMode.BIN, defaultPrice, defaultPrice, AuctionDurationBucket.H24, false)
        }

        private fun openWithState(
            player: ServerPlayer,
            snapshot: ItemStack,
            mode: AuctionListingMode,
            startPrice: Long,
            binPrice: Long?,
            duration: AuctionDurationBucket,
            showroom: Boolean
        ) {
            if (SuitCoreRuntime.isShuttingDown || !ServerSessionGuard.isLivePlayer(player)) return
            if (SuitGuiApi.reevaluateContainerAccess(player) != SuitGuiApi.ZoneContainerAccessState.ALLOW_FULL) {
                player.sendSystemMessage(Component.literal("[Auction] 현재 보안 구역 상태에서는 경매를 등록할 수 없습니다.").withStyle(ChatFormatting.RED))
                return
            }
            val cfg: AuctionConfigSnapshot = DynamicParameterRegistry.snapshot().auctionConfig
            val basePrice = if (mode == AuctionListingMode.BIN) (binPrice ?: cfg.minStartPrice) else startPrice
            val effectiveShowroom = showroom && basePrice >= cfg.showroomSuitMinPrice
            SuitGuiApi.prepareGuiOpen(player, "suit_auction_create")
            AuctionListingCreateGui(player, snapshot, mode, startPrice, binPrice, duration, effectiveShowroom).open()
        }
    }
}
