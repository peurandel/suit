package prd.minecraft.suit.core.gui

import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents
import net.minecraft.ChatFormatting
import net.minecraft.network.chat.Component
import net.minecraft.network.protocol.game.ClientboundTabListPacket
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.module.getCapabilities
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Lock-free 40-tick (2s) TAB header/footer updater (`ADR-028`).
 * Aggregates [TabSummaryContributorPort] segments without touching PostgreSQL (`INV-THR-001`).
 */
object SuitTabListUpdater {
    private const val UPDATE_INTERVAL_TICKS: Int = 40

    private val registered = AtomicBoolean(false)
    private val activeServerRef = AtomicReference<MinecraftServer?>(null)
    private var tickCounter: Int = 0

    fun register() {
        if (!registered.compareAndSet(false, true)) return
        ServerTickEvents.END_SERVER_TICK.register { server ->
            if (activeServerRef.get() !== server || SuitCoreRuntime.isShuttingDown) return@register
            tickCounter++
            if (tickCounter < UPDATE_INTERVAL_TICKS) return@register
            tickCounter = 0
            broadcastAll(server)
        }
    }

    fun onServerStarted(server: MinecraftServer) {
        tickCounter = UPDATE_INTERVAL_TICKS - 1
        activeServerRef.set(server)
    }

    fun onServerStopping(server: MinecraftServer? = null) {
        if (server != null) {
            activeServerRef.compareAndSet(server, null)
        } else {
            activeServerRef.set(null)
        }
        tickCounter = 0
    }

    fun broadcastAll(server: MinecraftServer) {
        val contributors = SuitCoreRuntime.capabilities.getCapabilities<TabSummaryContributorPort>()
            .sortedWith(compareBy<TabSummaryContributorPort> { it.order }.thenBy { it.javaClass.name })
        val onlineCount = server.playerList.playerCount
        val header = buildHeader()
        for (player in server.playerList.players) {
            sendToPlayer(player, contributors, onlineCount, header)
        }
    }

    internal fun buildHeader(): Component =
        Component.literal("━━ ")
            .withStyle(ChatFormatting.DARK_GRAY)
            .append(SuitTelemetryApi.styled("SUIT · 우주 개척", SuitTelemetryApi.COLOR_PRIMARY).copy().withStyle(ChatFormatting.BOLD))
            .append(Component.literal(" ━━").withStyle(ChatFormatting.DARK_GRAY))

    internal fun buildFooter(onlineCount: Int, segments: List<Component>): Component {
        val clean = segments.filter { it.string.isNotBlank() }
        val result = Component.literal("접속 ${onlineCount}명").withStyle(ChatFormatting.GRAY)
        for (segment in clean) {
            result.append(Component.literal(" | ").withStyle(ChatFormatting.DARK_GRAY))
            result.append(segment)
        }
        return result
    }

    internal fun sendToPlayer(
        player: ServerPlayer,
        contributors: List<TabSummaryContributorPort>,
        onlineCount: Int = player.level().server.playerList.playerCount,
        header: Component = buildHeader()
    ) {
        val segments = ArrayList<Component>(contributors.size)
        for (contributor in contributors) {
            runCatching { contributor.contributeSegment(player) }
                .getOrNull()
                ?.takeIf { it.string.isNotBlank() }
                ?.let { segments.add(it) }
        }
        val footer = buildFooter(onlineCount, segments)
        runCatching {
            player.connection.send(ClientboundTabListPacket(header, footer))
        }
    }
}
