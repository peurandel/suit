package prd.minecraft.suit.core.command

import com.mojang.brigadier.CommandDispatcher
import eu.pb4.sgui.api.elements.GuiElementBuilder
import eu.pb4.sgui.api.gui.SimpleGui
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.minecraft.ChatFormatting
import net.minecraft.commands.CommandSourceStack
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.inventory.MenuType
import net.minecraft.world.item.Items
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.gui.SuitGuiApi
import prd.minecraft.suit.core.gui.SuitUiSounds
import prd.minecraft.suit.core.module.CapabilityRegistry
import prd.minecraft.suit.core.module.getCapabilities
import prd.minecraft.suit.core.persistence.UnifiedClaimPort
import prd.minecraft.suit.core.persistence.UnifiedClaimSummary
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.thread.ServerSessionGuard
import java.util.UUID

/**
 * Aggregated totals across all registered [UnifiedClaimPort] modules for `/claim` (`INV-CLM-001`).
 */
data class UnifiedClaimTotals(
    val entries: List<Pair<UnifiedClaimPort, UnifiedClaimSummary>>,
    val totalAvailableItems: Int,
    val totalAvailableCoins: Long,
    val totalStaleDelivering: Int
)

/**
 * Unified `/claim` (`/inbox`) player command & Jerry-style single-window GUI (`ADR-027`, `INV-CLM-001`).
 *
 * Strictly read-aggregates `AVAILABLE` balances/items across domains and delegates claims to each domain's
 * native `AVAILABLE -> DELIVERING -> DELIVERED` flow without ever auto-reissuing stale `DELIVERING` rows.
 */
object SuitClaimCommand {
    private val cooldown = CommandCooldownThrottle(cooldownMs = 1_000L)

    fun register(dispatcher: CommandDispatcher<CommandSourceStack>) {
        SuitCommandRegistry.registerWithAliases(dispatcher, "claim", listOf("inbox")) {
            executes { ctx ->
                val player = ctx.source.playerOrException
                if (cooldown.tryAcquire(player.uuid) > 0L) {
                    SuitUiSounds.playError(player)
                    ctx.source.sendFailure(Component.literal("[수령함] 잠시 후 다시 시도하세요."))
                    return@executes 0
                }
                UnifiedClaimGui.openFor(player)
                1
            }
        }
        SuitCommandRegistry.registerMenuEntry(
            MenuEntry(
                id = "claim",
                label = "통합 수령함 (/claim)",
                description = "바자 · 경매장 · 카고 · 슈트 미수령 자산 일괄 확인",
                icon = { Items.CHEST_MINECART },
                order = 18,
                onClick = { player -> UnifiedClaimGui.openFor(player) }
            )
        )
        SuitCommandRegistry.registerHelpTopic(
            HelpTopic(
                topic = "claim",
                title = "통합 수령함 (/claim, /inbox)",
                summary = "바자·경매장·모선 카고·슈트·무기고에 보관 중인 미수령 코인과 아이템을 한눈에 확인하고 안전하게 수령합니다.",
                examples = listOf(
                    "/claim" to "통합 수령함 GUI 열기",
                    "/inbox" to "/claim 별칭"
                ),
                tier = HelpTier.PLAYER
            )
        )
    }

    suspend fun collectUnifiedSummaries(
        handle: DatabaseHandle,
        playerUuid: UUID,
        capabilities: CapabilityRegistry = SuitCoreRuntime.capabilities
    ): UnifiedClaimTotals = aggregatePortSummaries(
        capabilities = capabilities,
        fetchSummary = { port -> port.summarize(handle, playerUuid) }
    )

    internal suspend fun aggregatePortSummaries(
        capabilities: CapabilityRegistry = SuitCoreRuntime.capabilities,
        fetchSummary: suspend (UnifiedClaimPort) -> UnifiedClaimSummary
    ): UnifiedClaimTotals {
        val ports = capabilities.getCapabilities<UnifiedClaimPort>().sortedWith(
            compareBy<UnifiedClaimPort> { it.order }.thenBy { it.domainId }
        )
        val results = ArrayList<Pair<UnifiedClaimPort, UnifiedClaimSummary>>(ports.size)
        var totalItems = 0
        var totalCoins = 0L
        var totalStale = 0
        for (port in ports) {
            try {
                val summary = fetchSummary(port)
                results.add(port to summary)
                totalItems = safeAddInt(totalItems, summary.availableItemCount.coerceAtLeast(0))
                totalCoins = safeAddLong(totalCoins, summary.availableCoinAmount.coerceAtLeast(0L))
                totalStale = safeAddInt(totalStale, summary.staleDeliveringCount.coerceAtLeast(0))
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.warn("UnifiedClaimPort '{}' summarize failed", port.domainId, ex)
                results.add(
                    port to UnifiedClaimSummary(
                        domainId = port.domainId,
                        displayName = port.displayName,
                        availableItemCount = 0,
                        availableCoinAmount = 0L,
                        staleDeliveringCount = 0,
                        detailLines = listOf("일시적으로 조회할 수 없습니다.")
                    )
                )
            }
        }
        return UnifiedClaimTotals(
            entries = results,
            totalAvailableItems = totalItems,
            totalAvailableCoins = totalCoins,
            totalStaleDelivering = totalStale
        )
    }

    private fun safeAddInt(a: Int, b: Int): Int =
        runCatching { Math.addExact(a, b) }.getOrDefault(Int.MAX_VALUE)

    private fun safeAddLong(a: Long, b: Long): Long =
        runCatching { Math.addExact(a, b) }.getOrDefault(Long.MAX_VALUE)
}

class UnifiedClaimGui private constructor(
    private val viewer: ServerPlayer
) : SimpleGui(MenuType.GENERIC_9x3, viewer, false) {

    private var currentTotals: UnifiedClaimTotals? = null
    private var generation: Long = 0L

    init {
        setLockPlayerInventory(true)
        title = Component.literal("통합 수령함 (/claim)")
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
        for (i in 0 until 27) clearSlot(i)
        setSlot(
            13,
            GuiElementBuilder(Items.CLOCK)
                .setName(Component.literal("모든 모듈의 미수령 자산을 조회하는 중...").withStyle(ChatFormatting.YELLOW))
                .build()
        )
    }

    private fun refreshAsync() {
        if (SuitCoreRuntime.isShuttingDown || !ServerSessionGuard.isLivePlayer(viewer)) {
            if (isOpen) close()
            return
        }
        val handle = DatabaseManager.handleOrNull() ?: run {
            viewer.sendSystemMessage(Component.literal("[수령함] 데이터베이스가 아직 준비되지 않았습니다.").withStyle(ChatFormatting.RED))
            if (isOpen) close()
            return
        }
        val gen = ++generation
        val playerUuid = viewer.uuid
        val server = viewer.level().server

        SuitCoreRuntime.ioScope.launch {
            try {
                val totals = SuitClaimCommand.collectUnifiedSummaries(handle, playerUuid)
                ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, viewer) {
                    if (!isOpen || gen != generation) return@runOnValidatedPlayer
                    currentTotals = totals
                    renderTotals(totals)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("UnifiedClaimGui load failed for {}", playerUuid, ex)
                ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, viewer) {
                    if (!isOpen || gen != generation) return@runOnValidatedPlayer
                    viewer.sendSystemMessage(Component.literal("[수령함] 미수령 목록 조회 중 오류가 발생했습니다.").withStyle(ChatFormatting.RED))
                    close()
                }
            }
        }
    }

    private fun renderTotals(totals: UnifiedClaimTotals) {
        for (i in 0 until 27) clearSlot(i)
        title = Component.literal("통합 수령함 (아이템 ${totals.totalAvailableItems}건 / 코인 ${totals.totalAvailableCoins})")

        if (totals.entries.isEmpty()) {
            setSlot(
                13,
                GuiElementBuilder(Items.PAPER)
                    .setName(Component.literal("활성화된 수령함 도메인이 없습니다.").withStyle(ChatFormatting.GRAY))
                    .build()
            )
        } else {
            for ((idx, pair) in totals.entries.take(18).withIndex()) {
                val (port, summary) = pair
                val icon = when (summary.domainId) {
                    "bazaar" -> Items.EMERALD
                    "auction" -> Items.GOLD_INGOT
                    "cargo" -> Items.ENDER_CHEST
                    "exosuit" -> Items.NETHERITE_CHESTPLATE
                    else -> Items.CHEST
                }
                val builder = GuiElementBuilder(icon)
                    .setName(
                        Component.literal(summary.displayName)
                            .withStyle(if (summary.hasClaimableAssets) ChatFormatting.GREEN else ChatFormatting.GRAY)
                    )
                    .addLoreLine(
                        Component.literal("수령 가능 아이템: ${summary.availableItemCount}건")
                            .withStyle(if (summary.availableItemCount > 0) ChatFormatting.YELLOW else ChatFormatting.DARK_GRAY)
                    )
                    .addLoreLine(
                        Component.literal("수령 가능 코인: ${summary.availableCoinAmount}")
                            .withStyle(if (summary.availableCoinAmount > 0L) ChatFormatting.GOLD else ChatFormatting.DARK_GRAY)
                    )
                for (line in summary.detailLines.take(3)) {
                    builder.addLoreLine(Component.literal(line).withStyle(ChatFormatting.GRAY))
                }
                if (summary.staleDeliveringCount > 0) {
                    builder.addLoreLine(
                        Component.literal("⚠ 지급 확인 중 ${summary.staleDeliveringCount}건 — 자동 재지급 불가(스태프 확인 대기)")
                            .withStyle(ChatFormatting.RED)
                    )
                }
                if (summary.hasClaimableAssets) {
                    builder.glow()
                    builder.addLoreLine(Component.literal("클릭하여 ${summary.displayName} 수령 실행").withStyle(ChatFormatting.AQUA))
                    builder.setCallback(Runnable {
                        SuitUiSounds.playClick(viewer)
                        if (SuitGuiApi.reevaluateContainerAccess(viewer) == SuitGuiApi.ZoneContainerAccessState.DENY_CLOSED) {
                            SuitUiSounds.playError(viewer)
                            close()
                            return@Runnable
                        }
                        port.triggerClaim(viewer) {
                            if (isOpen) refreshAsync()
                        }
                    })
                } else {
                    builder.addLoreLine(Component.literal("대기 중인 수령 항목 없음").withStyle(ChatFormatting.DARK_GRAY))
                }
                setSlot(idx, builder.build())
            }
        }

        val claimAllPorts = totals.entries.filter { it.second.hasClaimableAssets }.map { it.first }
        setSlot(
            21,
            GuiElementBuilder(if (claimAllPorts.isNotEmpty()) Items.EMERALD_BLOCK else Items.COAL_BLOCK)
                .setName(
                    Component.literal("모두 수령 시도 (${claimAllPorts.size}개 도메인)")
                        .withStyle(if (claimAllPorts.isNotEmpty()) ChatFormatting.GREEN else ChatFormatting.GRAY)
                )
                .addLoreLine(Component.literal("안전 회수 절차를 순차 실행합니다.").withStyle(ChatFormatting.GRAY))
                .apply {
                    if (claimAllPorts.isNotEmpty()) {
                        glow()
                        setCallback(Runnable {
                            SuitUiSounds.playClick(viewer)
                            triggerSequentially(claimAllPorts, 0)
                        })
                    }
                }
                .build()
        )

        setSlot(
            22,
            GuiElementBuilder(Items.SUNFLOWER)
                .setName(Component.literal("새로고침").withStyle(ChatFormatting.YELLOW))
                .setCallback(Runnable {
                    SuitUiSounds.playClick(viewer)
                    refreshAsync()
                })
                .build()
        )

        setSlot(
            26,
            GuiElementBuilder(Items.ARROW)
                .setName(Component.literal("메인 메뉴").withStyle(ChatFormatting.AQUA))
                .setCallback(Runnable {
                    SuitUiSounds.playClick(viewer)
                    SuitMainMenuGui.open(viewer)
                })
                .build()
        )
    }

    private fun triggerSequentially(ports: List<UnifiedClaimPort>, index: Int) {
        if (!isOpen || SuitCoreRuntime.isShuttingDown || !ServerSessionGuard.isLivePlayer(viewer)) return
        if (index >= ports.size) {
            refreshAsync()
            return
        }
        ports[index].triggerClaim(viewer) {
            triggerSequentially(ports, index + 1)
        }
    }

    companion object {
        fun openFor(player: ServerPlayer) {
            if (SuitCoreRuntime.isShuttingDown) {
                player.sendSystemMessage(Component.literal("[수령함] 서버 종료 중에는 열 수 없습니다.").withStyle(ChatFormatting.RED))
                return
            }
            if (!ServerSessionGuard.isLivePlayer(player)) return
            if (SuitGuiApi.reevaluateContainerAccess(player) == SuitGuiApi.ZoneContainerAccessState.DENY_CLOSED) {
                player.sendSystemMessage(Component.literal("[수령함] 현재 보안 구역에서 컨테이너를 열 수 없습니다.").withStyle(ChatFormatting.RED))
                return
            }
            SuitGuiApi.prepareGuiOpen(player, "suit_unified_claim")
            UnifiedClaimGui(player).open()
        }
    }
}
