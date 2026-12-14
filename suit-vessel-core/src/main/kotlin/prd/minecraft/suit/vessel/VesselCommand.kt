package prd.minecraft.suit.vessel

import com.mojang.brigadier.arguments.StringArgumentType
import eu.pb4.sgui.api.elements.GuiElementBuilder
import eu.pb4.sgui.api.gui.SimpleGui
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.minecraft.ChatFormatting
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.network.chat.Component
import net.minecraft.world.inventory.MenuType
import net.minecraft.world.item.Items
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.command.CommandCooldownThrottle
import prd.minecraft.suit.core.command.HelpTopic
import prd.minecraft.suit.core.command.MenuEntry
import prd.minecraft.suit.core.command.SuitCommandAuthz
import prd.minecraft.suit.core.command.SuitCommandRegistry
import prd.minecraft.suit.core.gui.SuitGuiApi
import prd.minecraft.suit.core.gui.SuitGuiLayout
import prd.minecraft.suit.core.gui.SuitUiSounds
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.social.SocialRuntime
import prd.minecraft.suit.thread.ServerSessionGuard
import java.util.UUID

/**
 * Mounts `/ship`, `/ship info <vesselUuid>`, `/ship waves`, and `/ship help` via [SuitCommandRegistry] (`ADR-023`).
 */
object VesselCommand {
    private val cooldown = CommandCooldownThrottle(1_000L)

    fun register() {
        SuitCommandRegistry.setShipRootExecutor { src -> listWaves(src, openGui = src.player != null) }
        SuitCommandRegistry.registerShipBranch {
            Commands.literal("info")
                .then(
                    Commands.argument("vesselUuid", StringArgumentType.string())
                        .executes { ctx -> showVessel(ctx.source, StringArgumentType.getString(ctx, "vesselUuid")) }
                )
        }
        SuitCommandRegistry.registerShipBranch {
            Commands.literal("waves")
                .executes { ctx -> listWaves(ctx.source, openGui = false) }
        }
        SuitCommandRegistry.registerShipBranch {
            Commands.literal("help")
                .executes { ctx ->
                    SuitCommandRegistry.showHelpTopic(ctx.source, "ship")
                    1
                }
        }
        SuitCommandRegistry.registerMenuEntry(
            MenuEntry(
                id = "ship",
                label = "함선 & 워프 (/ship)",
                description = "함선 상태 · 활성 워프 파동 · 길드 결투",
                icon = { Items.ELYTRA },
                order = 65,
                onClick = { p -> listWaves(p.createCommandSourceStack(), openGui = true) }
            )
        )
        SuitCommandRegistry.registerHelpTopic(
            HelpTopic(
                topic = "ship",
                title = "함선 & 워프 (/ship)",
                summary = "함선 정보, 활성 워프 파동, 길드 함선 결투 현황을 조회합니다.",
                examples = listOf(
                    "/ship" to "활성 워프 파동 현황 GUI 열기",
                    "/ship info " to "소유/소속 함선 상태·연료·좌표 조회",
                    "/ship waves" to "채팅으로 활성 워프 파동 목록 출력"
                )
            )
        )
    }

    private fun statusLabel(status: VesselStatus): String = when (status) {
        VesselStatus.DOCKED -> "정박 중"
        VesselStatus.IN_TRANSIT -> "항해 중"
        VesselStatus.DEPLOYED -> "전개 중"
        VesselStatus.DECOMMISSIONED -> "퇴역"
    }

    private fun classLabel(cls: VesselClass): String = when (cls) {
        VesselClass.MOTHERSHIP -> "모선"
        VesselClass.GUILD_SHIP -> "길드 함선"
        VesselClass.PERSONAL_CRAFT -> "개인 함선"
    }

    private fun canViewVessel(source: CommandSourceStack, v: VesselRecord): Boolean {
        if (v.ownerType == VesselOwnerType.PUBLIC || SuitCommandAuthz.isAdmin(source)) return true
        val callerUuid = source.player?.uuid ?: return false
        return when (v.ownerType) {
            VesselOwnerType.PLAYER -> v.ownerId == callerUuid
            VesselOwnerType.GUILD -> SocialRuntime.snapshotCache.snapshot().guildMemberByUser[callerUuid]?.guildId == v.ownerId
            VesselOwnerType.PUBLIC -> true
        }
    }

    private fun showVessel(source: CommandSourceStack, rawId: String, bypassCooldown: Boolean = false): Int {
        val player = source.player
        if (!bypassCooldown && player != null && cooldown.tryAcquire(player.uuid) > 0L) {
            source.sendFailure(Component.literal("[함선] 잠시 후 다시 시도하세요."))
            return 0
        }
        val vid = runCatching { UUID.fromString(rawId.trim()) }.getOrNull() ?: run {
            source.sendFailure(Component.literal("[함선] 올바르지 않은 함선 ID입니다: $rawId"))
            return 0
        }
        val handle = DatabaseManager.handleOrNull() ?: run {
            source.sendFailure(Component.literal("[함선] 데이터베이스가 준비되지 않았습니다."))
            return 0
        }
        val server = source.server
        val callerUuid = player?.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val v = VesselService(handle).getVessel(vid)
                fun formatVessel(rec: VesselRecord): String =
                    "[함선] ${rec.displayName} [${classLabel(rec.vesselClass)}/${rec.hullTier}티어] 상태 ${statusLabel(rec.status)} | 연료 ${rec.fuel}/${rec.maxFuel} | ${rec.coordinates.dimensionId} (${rec.coordinates.x.toInt()}, ${rec.coordinates.y.toInt()}, ${rec.coordinates.z.toInt()})"
                if (player != null && callerUuid != null) {
                    ServerSessionGuard.runOnValidatedPlayer(server, callerUuid, player) { live ->
                        val liveSrc = live.createCommandSourceStack()
                        if (v == null || !canViewVessel(liveSrc, v)) {
                            live.sendSystemMessage(Component.literal("[함선] 조회할 수 있는 함선을 찾을 수 없습니다.").withStyle(ChatFormatting.RED))
                        } else {
                            live.sendSystemMessage(Component.literal(formatVessel(v)).withStyle(ChatFormatting.AQUA))
                        }
                    }
                } else {
                    server.execute {
                        if (v == null || !canViewVessel(source, v)) {
                            source.sendFailure(Component.literal("[함선] 조회할 수 있는 함선을 찾을 수 없습니다."))
                        } else {
                            source.sendSuccess({ Component.literal(formatVessel(v)).withStyle(ChatFormatting.AQUA) }, false)
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to fetch vessel {}", vid, ex)
                if (player != null && callerUuid != null) {
                    ServerSessionGuard.runOnValidatedPlayer(server, callerUuid, player) { live ->
                        live.sendSystemMessage(Component.literal("[함선] 함선 조회 중 오류가 발생했습니다.").withStyle(ChatFormatting.RED))
                    }
                } else {
                    server.execute { source.sendFailure(Component.literal("[함선] 함선 조회 중 오류가 발생했습니다.")) }
                }
            }
        }
        return 1
    }

    private fun listWaves(source: CommandSourceStack, openGui: Boolean = false): Int {
        val player = source.player
        if (player != null && cooldown.tryAcquire(player.uuid) > 0L) {
            source.sendFailure(Component.literal("[함선] 잠시 후 다시 시도하세요."))
            return 0
        }
        val handle = DatabaseManager.handleOrNull() ?: run {
            source.sendFailure(Component.literal("[함선] 데이터베이스가 준비되지 않았습니다."))
            return 0
        }
        val server = source.server
        val callerUuid = player?.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val waves = VesselService(handle).listActiveWarpWaves()
                if (openGui && player != null && callerUuid != null) {
                    ServerSessionGuard.runOnValidatedPlayer(server, callerUuid, player) { live ->
                        SuitGuiApi.prepareGuiOpen(live, "suit_ship_overview")
                        val gui = object : SimpleGui(MenuType.GENERIC_9x3, live, false) {
                            init {
                                setLockPlayerInventory(true)
                                title = Component.literal("함선 & 워프 파동 (/ship)")
                                if (waves.isEmpty()) {
                                    setSlot(
                                        13,
                                        GuiElementBuilder(Items.ELYTRA)
                                            .setName(Component.literal("감지된 활성 워프 파동이 없습니다").withStyle(ChatFormatting.YELLOW))
                                            .addLoreLine(Component.literal("함선 워프 도약 시 이곳에 실시간 파동이 표시됩니다.").withStyle(ChatFormatting.GRAY))
                                            .addLoreLine(Component.literal("개별 함선 조회: /ship info <함선ID>").withStyle(ChatFormatting.AQUA))
                                            .build()
                                    )
                                } else {
                                    for ((idx, w) in waves.take(18).withIndex()) {
                                        val shortId = w.vesselUuid.toString().take(8)
                                        setSlot(
                                            idx,
                                            GuiElementBuilder(Items.COMPASS)
                                                .setName(Component.literal("워프 항적 #$shortId").withStyle(ChatFormatting.AQUA))
                                                .addLoreLine(Component.literal("${w.origin.dimensionId} → ${w.destination.dimensionId}").withStyle(ChatFormatting.YELLOW))
                                                .addLoreLine(Component.literal("소모 연료: ${w.fuelSpent}").withStyle(ChatFormatting.GRAY))
                                                .addLoreLine(Component.literal("클릭 시 해당 함선 정보 조회").withStyle(ChatFormatting.GREEN))
                                                .setCallback(Runnable {
                                                    SuitUiSounds.playClick(live)
                                                    close()
                                                    showVessel(live.createCommandSourceStack(), w.vesselUuid.toString(), bypassCooldown = true)
                                                })
                                                .build()
                                        )
                                    }
                                }
                                SuitGuiLayout.renderBottomBar(
                                    gui = this,
                                    centerItem = GuiElementBuilder(Items.BOOK)
                                        .setName(Component.literal("활성 워프 파동 ${waves.size}건").withStyle(ChatFormatting.WHITE))
                                        .addLoreLine(Component.literal("/ship info <ID> · /ship waves").withStyle(ChatFormatting.GRAY)),
                                    onClose = {
                                        SuitUiSounds.playClick(live)
                                        close()
                                    }
                                )
                            }
                        }
                        SuitUiSounds.playClick(live)
                        gui.open()
                    }
                    return@launch
                }
                val reply: (CommandSourceStack) -> Unit = { targetSrc ->
                    if (waves.isEmpty()) {
                        targetSrc.sendSuccess({ Component.literal("[함선] 현재 감지된 활성 워프 파동이 없습니다.").withStyle(ChatFormatting.GRAY) }, false)
                    } else {
                        targetSrc.sendSuccess({ Component.literal("[함선] 활성 워프 파동 (${waves.size}건):").withStyle(ChatFormatting.AQUA) }, false)
                        for (w in waves.take(15)) {
                            targetSrc.sendSuccess(
                                { Component.literal("  - 함선 ${w.vesselUuid.toString().take(8)} | ${w.origin.dimensionId} → ${w.destination.dimensionId} | 연료 ${w.fuelSpent}").withStyle(ChatFormatting.GRAY) },
                                false
                            )
                        }
                    }
                }
                if (player != null && callerUuid != null) {
                    ServerSessionGuard.runOnValidatedPlayer(server, callerUuid, player) { live -> reply(live.createCommandSourceStack()) }
                } else {
                    server.execute { reply(source) }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to list active warp waves", ex)
                if (player != null && callerUuid != null) {
                    ServerSessionGuard.runOnValidatedPlayer(server, callerUuid, player) { live ->
                        live.sendSystemMessage(Component.literal("[함선] 워프 파동 조회 중 오류가 발생했습니다.").withStyle(ChatFormatting.RED))
                    }
                } else {
                    server.execute { source.sendFailure(Component.literal("[함선] 워프 파동 조회 중 오류가 발생했습니다.")) }
                }
            }
        }
        return 1
    }
}
