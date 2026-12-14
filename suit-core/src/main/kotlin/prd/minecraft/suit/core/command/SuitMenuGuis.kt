package prd.minecraft.suit.core.command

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
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.database.UserRepository
import prd.minecraft.suit.thread.ServerSessionGuard

/**
 * `/menu` (`/m`) 9×3 server-side GUI listing every currently mounted Suit module entry (`ADR-028`).
 */
class SuitMainMenuGui private constructor(
    private val viewer: ServerPlayer
) : SimpleGui(MenuType.GENERIC_9x3, viewer, false) {

    private var entries: List<MenuEntry> = emptyList()
    private var balanceCoins: Long? = null
    private var page: Int = 0
    private var generation: Long = 0L

    init {
        setLockPlayerInventory(true)
        title = Component.literal("Suit 통합 메뉴")
        entries = SuitCommandRegistry.snapshotMenuEntries(viewer)
        render()
    }

    override fun onOpen() {
        super.onOpen()
        refreshBalanceAsync()
    }

    override fun onTick() {
        if (SuitCoreRuntime.isShuttingDown || !ServerSessionGuard.isLivePlayer(viewer)) {
            close()
            return
        }
        super.onTick()
    }

    private fun refreshBalanceAsync() {
        if (SuitCoreRuntime.isShuttingDown || !ServerSessionGuard.isLivePlayer(viewer)) return
        val handle = DatabaseManager.handleOrNull() ?: return
        val gen = ++generation
        val playerUuid = viewer.uuid
        val server = viewer.level().server

        SuitCoreRuntime.ioScope.launch {
            try {
                val balance = UserRepository(handle).findByUuid(playerUuid)?.balance ?: 0L
                ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, viewer) {
                    if (!isOpen || gen != generation) return@runOnValidatedPlayer
                    balanceCoins = balance
                    render()
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.debug("SuitMainMenuGui balance lookup failed for {}", playerUuid, ex)
            }
        }
    }

    private fun render() {
        for (i in 0 until 27) clearSlot(i)
        val pageSize = 18
        val totalPages = ((entries.size + pageSize - 1) / pageSize).coerceAtLeast(1)
        page = page.coerceIn(0, totalPages - 1)
        title = if (totalPages > 1) {
            Component.literal("Suit 통합 메뉴 (${page + 1}/$totalPages)")
        } else {
            Component.literal("Suit 통합 메뉴")
        }

        val start = page * pageSize
        val end = minOf(start + pageSize, entries.size)
        val slice = if (start < end) entries.subList(start, end) else emptyList()
        for ((idx, entry) in slice.withIndex()) {
            setSlot(
                idx,
                GuiElementBuilder(entry.icon())
                    .setName(Component.literal(entry.label).withStyle(ChatFormatting.AQUA))
                    .addLoreLine(Component.literal(entry.description).withStyle(ChatFormatting.GRAY))
                    .setCallback(Runnable {
                        SuitUiSounds.playClick(viewer)
                        close()
                        if (!entry.visible(viewer)) {
                            SuitUiSounds.playError(viewer)
                            viewer.sendSystemMessage(Component.literal("[메뉴] 권한이 변경되어 항목을 열 수 없습니다.").withStyle(ChatFormatting.RED))
                            return@Runnable
                        }
                        entry.onClick(viewer)
                    })
                    .build()
            )
        }

        val balText = balanceCoins?.let { "${String.format("%,d", it)} 코인" } ?: "조회 중..."
        SuitGuiLayout.renderBottomBar(
            gui = this,
            page = page,
            totalPages = totalPages,
            centerItem = GuiElementBuilder(Items.GOLD_INGOT)
                .setName(Component.literal("보유 잔고: $balText").withStyle(ChatFormatting.GOLD))
                .addLoreLine(Component.literal("정산 수령함은 /claim 에서 확인하세요.").withStyle(ChatFormatting.GRAY)),
            onPrev = {
                SuitUiSounds.playClick(viewer)
                page--
                render()
            },
            onNext = {
                SuitUiSounds.playClick(viewer)
                page++
                render()
            },
            onClose = {
                SuitUiSounds.playClick(viewer)
                close()
            }
        )
    }

    companion object {
        fun open(player: ServerPlayer) {
            SuitGuiApi.prepareGuiOpen(player, "suit_main_menu")
            SuitMainMenuGui(player).open()
        }
    }
}

/**
 * `/settings` (`/opt`) 9×3 personal preference GUI with PostgreSQL async persistence (`ADR-028`).
 */
class SuitSettingsGui private constructor(
    private val viewer: ServerPlayer
) : SimpleGui(MenuType.GENERIC_9x3, viewer, false) {
    init {
        setLockPlayerInventory(true)
        title = Component.literal("Suit 개인 설정")
        render()
    }

    private fun render() {
        for (i in 0 until 27) clearSlot(i)
        val s = PlayerSettingsStore.get(viewer.uuid)
        setSlot(
            13,
            GuiElementBuilder(if (s.recoilKick) Items.EMERALD else Items.COAL)
                .setName(Component.literal("카메라 반동 킥: ${if (s.recoilKick) "켜짐" else "꺼짐"}").withStyle(ChatFormatting.AQUA))
                .addLoreLine(Component.literal("멀미 완화용 화면 흔들림 토글 (서버 집탄은 동일)").withStyle(ChatFormatting.GRAY))
                .addLoreLine(Component.literal("클릭 시 설정을 변경하고 자동 저장합니다.").withStyle(ChatFormatting.YELLOW))
                .setCallback(Runnable {
                    val updated = PlayerSettingsStore.update(viewer.uuid) { it.copy(recoilKick = !it.recoilKick) }
                    PlayerSettingsStore.saveToDatabaseAsync(viewer.uuid, updated)
                    SuitUiSounds.playToggle(viewer, updated.recoilKick)
                    render()
                })
                .build()
        )
        SuitGuiLayout.renderBottomBar(
            gui = this,
            backLabel = "메인 메뉴로 돌아가기",
            onBack = {
                SuitUiSounds.playClick(viewer)
                SuitMainMenuGui.open(viewer)
            },
            centerItem = GuiElementBuilder(Items.COMPARATOR)
                .setName(Component.literal("개인 설정").withStyle(ChatFormatting.AQUA)),
            onClose = {
                SuitUiSounds.playClick(viewer)
                close()
            }
        )
    }

    companion object {
        fun open(player: ServerPlayer) {
            SuitGuiApi.prepareGuiOpen(player, "suit_settings")
            SuitSettingsGui(player).open()
        }
    }
}
