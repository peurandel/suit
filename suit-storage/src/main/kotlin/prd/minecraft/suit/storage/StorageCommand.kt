package prd.minecraft.suit.storage

import com.mojang.brigadier.CommandDispatcher
import com.mojang.brigadier.arguments.StringArgumentType
import eu.pb4.sgui.api.elements.GuiElementBuilder
import eu.pb4.sgui.api.gui.SimpleGui
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.minecraft.ChatFormatting
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.inventory.MenuType
import net.minecraft.world.item.Items
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.command.CommandCooldownThrottle
import prd.minecraft.suit.core.command.HelpTopic
import prd.minecraft.suit.core.command.MenuEntry
import prd.minecraft.suit.core.command.SuitCommandAuthz
import prd.minecraft.suit.core.command.SuitCommandRegistry
import prd.minecraft.suit.core.gui.SuitGuiApi
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.thread.ServerSessionGuard
import java.util.UUID

/**
 * Commands for `:suit-storage`:
 * - `/cargo` (mothership DB personal Cargo status/GUI — distinct from world-placed NBT `Storage`)
 * - `/ops storage audit <containerUuid>` (Zanzibar `staff_admin`)
 */
object StorageCommand {
    private val cooldown = CommandCooldownThrottle(1_000L)

    fun register(dispatcher: CommandDispatcher<CommandSourceStack>) {
        dispatcher.register(
            Commands.literal("cargo")
                .executes { ctx -> loadAndShowCargo(ctx.source.playerOrException, openGui = true) }
                .then(Commands.literal("info").executes { ctx -> loadAndShowCargo(ctx.source.playerOrException, openGui = false) })
        )

        SuitCommandRegistry.registerOpsBranch {
            Commands.literal("storage")
                .requires { SuitCommandAuthz.isAdmin(it) }
                .then(
                    Commands.literal("audit")
                        .then(
                            Commands.argument("containerUuid", StringArgumentType.string())
                                .executes { ctx -> auditContainer(ctx.source, StringArgumentType.getString(ctx, "containerUuid")) }
                        )
                )
        }

        SuitCommandRegistry.registerMenuEntry(
            MenuEntry(
                id = "cargo",
                label = "모선 개인 카고 (/cargo)",
                description = "PostgreSQL 영속 개인 보관함 현황",
                icon = { Items.ENDER_CHEST },
                order = 50,
                onClick = { p -> loadAndShowCargo(p, openGui = true) }
            )
        )
        SuitCommandRegistry.registerHelpTopic(
            HelpTopic(
                topic = "cargo",
                title = "모선 카고 (/cargo)",
                summary = "약탈 불가능한 모선 개인 DB Cargo(`MOTHERSHIP_PERSONAL`) 상태를 조회합니다.",
                examples = listOf(
                    "/cargo" to "내 모선 개인 카고 요약 GUI 열기",
                    "/cargo info" to "채팅으로 슬롯/상태 조회"
                )
            )
        )
    }

    private fun loadAndShowCargo(player: ServerPlayer, openGui: Boolean): Int {
        if (cooldown.tryAcquire(player.uuid) > 0L) {
            player.sendSystemMessage(Component.literal("[Cargo] 잠시 후 다시 시도하세요.").withStyle(ChatFormatting.YELLOW))
            return 0
        }
        val handle = DatabaseManager.handleOrNull() ?: run {
            player.sendSystemMessage(Component.literal("[Cargo] DB가 준비되지 않았습니다.").withStyle(ChatFormatting.RED))
            return 0
        }
        val server = player.level().server
        val uuid = player.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val svc = StorageService(handle)
                val container = svc.ensureMothershipPersonalContainer(uuid)
                val entries = svc.listEntries(container.containerUuid)
                ServerSessionGuard.runOnValidatedPlayer(server, uuid, player) { live ->
                    if (!openGui) {
                        live.sendSystemMessage(
                            Component.literal("[Cargo] 모선 개인 카고: ${entries.size}/${container.maxSlots} 슬롯 | 상태=${container.accessState}")
                                .withStyle(ChatFormatting.AQUA)
                        )
                    } else {
                        SuitGuiApi.prepareGuiOpen(live, "suit_cargo_overview")
                        val gui = object : SimpleGui(MenuType.GENERIC_9x3, live, false) {
                            init {
                                title = Component.literal("모선 개인 카고 (${entries.size}/${container.maxSlots})")
                                for ((idx, e) in entries.take(26).withIndex()) {
                                    setSlot(
                                        idx,
                                        GuiElementBuilder(Items.CHEST)
                                            .setName(Component.literal("${e.resourceKey} x${e.quantity}").withStyle(ChatFormatting.YELLOW))
                                            .addLoreLine(Component.literal("슬롯 #${e.slotIndex} | rev.${e.revision}").withStyle(ChatFormatting.GRAY))
                                            .build()
                                    )
                                }
                                setSlot(
                                    26,
                                    GuiElementBuilder(Items.BOOK)
                                        .setName(Component.literal("상태: ${container.accessState}").withStyle(ChatFormatting.AQUA))
                                        .addLoreLine(Component.literal("ID: ${container.containerUuid.toString().take(8)} (약탈 영구 차단)").withStyle(ChatFormatting.GRAY))
                                        .build()
                                )
                            }
                        }
                        gui.open()
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to query cargo for {}", uuid, ex)
                ServerSessionGuard.runOnValidatedPlayer(server, uuid, player) { live ->
                    live.sendSystemMessage(Component.literal("[Cargo] 조회 중 오류가 발생했습니다.").withStyle(ChatFormatting.RED))
                }
            }
        }
        return 1
    }

    private fun auditContainer(source: CommandSourceStack, rawId: String): Int {
        val cid = runCatching { UUID.fromString(rawId.trim()) }.getOrNull() ?: run {
            source.sendFailure(Component.literal("[Ops Storage] 잘못된 컨테이너 UUID입니다: $rawId"))
            return 0
        }
        val handle = DatabaseManager.handleOrNull() ?: run {
            source.sendFailure(Component.literal("[Ops Storage] DB가 준비되지 않았습니다."))
            return 0
        }
        val server = source.server
        val caller = source.player
        val callerUuid = caller?.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val audits = StorageService(handle).listSanctionAudits(cid, limit = 15)
                val lines = buildList<Component> {
                    add(Component.literal("[Ops Storage] 컨테이너 $cid 감사 이력 ${audits.size}건").withStyle(ChatFormatting.AQUA))
                    for (a in audits) {
                        add(
                            Component.literal("  - [${a.actionType}] ${a.reason} (by ${a.actorUuid.toString().take(8)}, at ${a.createdAt})")
                                .withStyle(ChatFormatting.GRAY)
                        )
                    }
                }
                if (caller != null && callerUuid != null) {
                    ServerSessionGuard.runOnValidatedPlayer(server, callerUuid, caller) { live ->
                        lines.forEach { live.sendSystemMessage(it) }
                    }
                } else {
                    server.execute { lines.forEach { line -> source.sendSuccess({ line }, false) } }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to audit storage container {}", cid, ex)
                if (caller != null && callerUuid != null) {
                    ServerSessionGuard.runOnValidatedPlayer(server, callerUuid, caller) { live ->
                        live.sendSystemMessage(Component.literal("[Ops Storage] 감사 조회 중 오류가 발생했습니다.").withStyle(ChatFormatting.RED))
                    }
                } else {
                    server.execute { source.sendFailure(Component.literal("[Ops Storage] 감사 조회 중 오류가 발생했습니다.")) }
                }
            }
        }
        return 1
    }
}
