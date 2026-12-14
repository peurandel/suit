package prd.minecraft.suit.core.gui

import eu.pb4.sgui.api.elements.GuiElementBuilder
import eu.pb4.sgui.api.gui.SimpleGui
import net.minecraft.ChatFormatting
import net.minecraft.core.BlockPos
import net.minecraft.core.Holder
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.Style
import net.minecraft.network.chat.TextColor
import net.minecraft.network.protocol.game.ClientboundSoundPacket
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.sounds.SoundEvent
import net.minecraft.sounds.SoundEvents
import net.minecraft.sounds.SoundSource
import net.minecraft.world.item.Items
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.event.GuiBeforeOpenEvent
import prd.minecraft.suit.thread.ServerSessionGuard
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Core GUI / Interaction API (`ADR-017` Core API #7).
 * Decouples GUI providers (`suit-economy`, `suit-storage`, `suit-exosuit`) from combat-mode
 * interceptors via [GuiBeforeOpenEvent] (`INV-MOD-001`, `INV-COMBAT-HUD-SAFE`).
 */
object SuitGuiApi {
    /**
     * Marker interface for block entities that open an `sgui` screen instead of a vanilla `MenuProvider`.
     * Allows `:suit-zone` to enforce live `CONTAINER_ACCESS` revocation & `WITHDRAW_ONLY` without coupling (`INV-MOD-001`).
     */
    interface SuitSguiBlockContainer

    enum class ZoneContainerAccessState {
        ALLOW_FULL,
        WITHDRAW_ONLY,
        DENY_CLOSED
    }

    interface ZoneContainerAccessPort {
        fun isWithdrawOnly(playerUuid: UUID): Boolean

        fun reevaluateOpenContainer(player: ServerPlayer): ZoneContainerAccessState =
            if (isWithdrawOnly(player.uuid)) ZoneContainerAccessState.WITHDRAW_ONLY else ZoneContainerAccessState.ALLOW_FULL

        fun reattachBlockContainer(player: ServerPlayer, pos: BlockPos): Unit = Unit

        fun isPublicMothershipZone(level: ServerLevel, pos: BlockPos): Boolean = false

        fun isBreachedContainer(level: ServerLevel, pos: BlockPos): Boolean = false
    }

    @Volatile
    var zoneContainerAccessPort: ZoneContainerAccessPort? = null

    fun isWithdrawOnlySession(playerUuid: UUID): Boolean =
        zoneContainerAccessPort?.isWithdrawOnly(playerUuid) == true

    fun reevaluateContainerAccess(player: ServerPlayer): ZoneContainerAccessState =
        zoneContainerAccessPort?.reevaluateOpenContainer(player) ?: ZoneContainerAccessState.ALLOW_FULL

    fun reattachBlockContainer(player: ServerPlayer, pos: BlockPos) {
        zoneContainerAccessPort?.reattachBlockContainer(player, pos)
    }

    fun isPublicMothershipZone(level: ServerLevel, pos: BlockPos): Boolean =
        zoneContainerAccessPort?.isPublicMothershipZone(level, pos) == true

    fun isBreachedContainer(level: ServerLevel, pos: BlockPos): Boolean =
        zoneContainerAccessPort?.isBreachedContainer(level, pos) == true

    /**
     * Dispatches [GuiBeforeOpenEvent] synchronously on the server thread before opening any sgui screen
     * so modules like `suit-exosuit` can safely exit virtual combat hotbar overlays without coupling.
     */
    fun prepareGuiOpen(player: ServerPlayer, guiId: String) {
        SuitCoreRuntime.events.postSync(GuiBeforeOpenEvent(player = player, guiId = guiId))
    }

    /**
     * Re-enters the server thread, validates the exact player session (`INV-THR-003`), invokes [prepareGuiOpen],
     * and executes [openBlock].
     */
    fun openValidatedGui(
        server: MinecraftServer,
        playerUuid: UUID,
        expectedPlayer: ServerPlayer,
        guiId: String,
        openBlock: (ServerPlayer) -> Unit
    ) {
        ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, expectedPlayer) { activePlayer ->
            prepareGuiOpen(activePlayer, guiId)
            openBlock(activePlayer)
        }
    }
}

/**
 * Lock-free contributor SPI for the server-side TAB header/footer orbital summary (`ADR-028`).
 * Implementations MUST NOT perform DB queries on the server thread (`INV-THR-001`).
 */
interface TabSummaryContributorPort {
    val order: Int
    fun contributeSegment(player: ServerPlayer): Component?
}

/**
 * Token-bound single-editor lock shared by placed world blocks (`NbtStorageBlock`, `ArmoryStationBlock`).
 * Binding every acquisition to a monotonic opaque token prevents stale GUI `onRemoved()` callbacks
 * from releasing a newer session's lock on same-player re-open (`INV-PART-CONSERVATION`, `INV-STR-003`).
 */
class SingleBlockEditorLock {
    @Volatile
    var holderUuid: UUID? = null
        private set

    val activeEditorUuid: UUID?
        get() = holderUuid

    private var currentToken: Long = 0L
    private var nextToken: Long = 1L

    @Synchronized
    fun tryAcquireToken(playerUuid: UUID, isHolderActive: (UUID) -> Boolean = { true }): Long? {
        val current = holderUuid
        if (current != null && current != playerUuid && isHolderActive(current)) {
            return null
        }
        val token = nextToken++
        holderUuid = playerUuid
        currentToken = token
        return token
    }

    @Synchronized
    fun tryAcquire(playerUuid: UUID, isHolderActive: (UUID) -> Boolean = { true }): Boolean =
        tryAcquireToken(playerUuid, isHolderActive) != null

    @Synchronized
    fun isHeldBy(playerUuid: UUID, token: Long): Boolean =
        holderUuid == playerUuid && currentToken == token && token > 0L

    @Synchronized
    fun release(playerUuid: UUID, token: Long? = null) {
        if (holderUuid != playerUuid) return
        if (token != null && currentToken != token) return
        holderUuid = null
        currentToken = 0L
    }

    @Synchronized
    fun forceClear() {
        holderUuid = null
        currentToken = 0L
    }
}

/**
 * Semantic 24-bit RGB design tokens & HUD channel priority arbiter (`ADR-017` Core API #7, `ADR-028`).
 */
object SuitTelemetryApi {
    const val COLOR_PRIMARY: Int = 0x38BDF8
    const val COLOR_SUCCESS: Int = 0x4ADE80
    const val COLOR_WARNING: Int = 0xFACC15
    const val COLOR_AMBER: Int = 0xF59E0B
    const val COLOR_DANGER: Int = 0xF87171
    const val COLOR_SHIELD: Int = 0x60A5FA
    const val COLOR_MUTED: Int = 0x94A3B8

    enum class HudChannelPriority(val rank: Int) {
        CRITICAL_ALERT(100),
        SHIELD_COMBAT(80),
        EXOSUIT_TELEMETRY(50),
        STATUS_PASSIVE(10)
    }

    private data class ActiveChannel(val priorityRank: Int, val expiresAtMs: Long)

    private val activeChannels = ConcurrentHashMap<UUID, ActiveChannel>()

    fun styled(text: String, rgb: Int): Component =
        Component.literal(text).withStyle(Style.EMPTY.withColor(TextColor.fromRgb(rgb)))

    fun shouldPublishActionBar(
        playerUuid: UUID,
        priority: HudChannelPriority,
        ttlMs: Long = 2_000L,
        nowMs: Long = System.nanoTime() / 1_000_000L
    ): Boolean {
        val safeTtl = ttlMs.coerceIn(100L, 15_000L)
        var accepted = false
        activeChannels.compute(playerUuid) { _, existing ->
            if (existing != null && nowMs < existing.expiresAtMs && existing.priorityRank > priority.rank) {
                accepted = false
                existing
            } else {
                accepted = true
                ActiveChannel(priority.rank, nowMs + safeTtl)
            }
        }
        return accepted
    }

    fun publishActionBar(
        player: ServerPlayer,
        priority: HudChannelPriority,
        ttlMs: Long = 2_000L,
        message: Component
    ): Boolean {
        if (!shouldPublishActionBar(player.uuid, priority, ttlMs)) return false
        player.sendOverlayMessage(message)
        return true
    }

    fun clearPlayer(playerUuid: UUID) {
        activeChannels.remove(playerUuid)
    }

    fun clearAll() {
        activeChannels.clear()
    }
}

/**
 * Lightweight vanilla sound cues sent directly to a single player (`ClientboundSoundPacket`).
 */
object SuitUiSounds {
    fun playClick(player: ServerPlayer) = sendSoundHolder(player, SoundEvents.UI_BUTTON_CLICK, 0.35f, 1.0f)
    fun playSuccess(player: ServerPlayer) = sendSound(player, SoundEvents.EXPERIENCE_ORB_PICKUP, 0.45f, 1.15f)
    fun playError(player: ServerPlayer) = sendSound(player, SoundEvents.VILLAGER_NO, 0.45f, 1.0f)
    fun playToggle(player: ServerPlayer) = sendSound(player, SoundEvents.LEVER_CLICK, 0.45f, 1.1f)
    fun playToggle(player: ServerPlayer, enabled: Boolean) =
        sendSound(player, SoundEvents.LEVER_CLICK, 0.45f, if (enabled) 1.25f else 0.9f)

    private fun sendSound(player: ServerPlayer, sound: SoundEvent, volume: Float, pitch: Float) {
        sendSoundHolder(player, BuiltInRegistries.SOUND_EVENT.wrapAsHolder(sound), volume, pitch)
    }

    private fun sendSoundHolder(player: ServerPlayer, holder: Holder<SoundEvent>, volume: Float, pitch: Float) {
        runCatching {
            player.connection.send(
                ClientboundSoundPacket(holder, SoundSource.MASTER, player.x, player.y, player.z, volume, pitch, 0L)
            )
        }
    }
}

/**
 * Standardized bottom bar layout helper for sgui screens (`ADR-028`, slots 45/46/48/49/50/52/53 on 9x6).
 */
object SuitGuiLayout {
    fun renderBottomBar(
        gui: SimpleGui,
        page: Int = 0,
        totalPages: Int = 1,
        backLabel: String? = null,
        onBack: (() -> Unit)? = null,
        extraLeft: GuiElementBuilder? = null,
        centerItem: GuiElementBuilder? = null,
        onPrev: (() -> Unit)? = null,
        onNext: (() -> Unit)? = null,
        extraRight: GuiElementBuilder? = null,
        onClose: (() -> Unit)? = { gui.close() }
    ) {
        val rowStart = (gui.size - 9).coerceAtLeast(0)
        for (i in rowStart until gui.size) {
            gui.setSlot(
                i,
                GuiElementBuilder(Items.GLASS_PANE)
                    .setName(Component.literal(" "))
                    .build()
            )
        }
        if (onBack != null) {
            gui.setSlot(
                rowStart + 0,
                GuiElementBuilder(Items.ARROW)
                    .setName(Component.literal(backLabel ?: "뒤로 가기").withStyle(ChatFormatting.YELLOW))
                    .setCallback(Runnable { onBack() })
                    .build()
            )
        }
        if (extraLeft != null) {
            gui.setSlot(rowStart + 1, extraLeft.build())
        }
        val safeTotal = totalPages.coerceAtLeast(1)
        if (page > 0 && onPrev != null) {
            gui.setSlot(
                rowStart + 3,
                GuiElementBuilder(Items.SPECTRAL_ARROW)
                    .setName(Component.literal("◀ 이전 페이지 ($page/$safeTotal)").withStyle(ChatFormatting.AQUA))
                    .setCallback(Runnable { onPrev() })
                    .build()
            )
        }
        if (centerItem != null) {
            gui.setSlot(rowStart + 4, centerItem.build())
        } else {
            gui.setSlot(
                rowStart + 4,
                GuiElementBuilder(Items.PAPER)
                    .setName(Component.literal("페이지 ${page + 1} / $safeTotal").withStyle(ChatFormatting.WHITE))
                    .build()
            )
        }
        if (page + 1 < safeTotal && onNext != null) {
            gui.setSlot(
                rowStart + 5,
                GuiElementBuilder(Items.SPECTRAL_ARROW)
                    .setName(Component.literal("다음 페이지 (${page + 2}/$safeTotal) ▶").withStyle(ChatFormatting.AQUA))
                    .setCallback(Runnable { onNext() })
                    .build()
            )
        }
        if (extraRight != null) {
            gui.setSlot(rowStart + 7, extraRight.build())
        }
        if (onClose != null) {
            gui.setSlot(
                rowStart + 8,
                GuiElementBuilder(Items.BARRIER)
                    .setName(Component.literal("닫기").withStyle(ChatFormatting.RED))
                    .setCallback(Runnable { onClose() })
                    .build()
            )
        }
    }
}
