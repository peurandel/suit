package prd.minecraft.suit.storage

import com.mojang.brigadier.CommandDispatcher
import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import eu.pb4.sgui.api.elements.GuiElementBuilder
import eu.pb4.sgui.api.gui.SimpleGui
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.minecraft.ChatFormatting
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.network.chat.Component
import net.minecraft.resources.Identifier
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.item.ItemEntity
import net.minecraft.world.inventory.MenuType
import net.minecraft.world.item.ItemStack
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
import prd.minecraft.suit.core.inventory.InventoryDelivery
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.thread.ServerSessionGuard
import java.util.UUID

/**
 * Commands for `:suit-storage`:
 * - `/cargo` (mothership DB personal Cargo status/GUI — distinct from world-placed NBT `Storage`)
 * - `/ops storage audit|give` (Zanzibar `staff_admin`)
 */
object StorageCommand {
    private val cooldown = CommandCooldownThrottle(1_000L)

    fun register(dispatcher: CommandDispatcher<CommandSourceStack>) {
        dispatcher.register(
            Commands.literal("cargo")
                .executes { ctx -> loadAndShowCargo(ctx.source.playerOrException, openGui = true) }
                .then(Commands.literal("info").executes { ctx -> loadAndShowCargo(ctx.source.playerOrException, openGui = false) })
                .then(Commands.literal("list").executes { ctx -> loadAndShowCargo(ctx.source.playerOrException, openGui = false) })
                .then(
                    Commands.literal("help").executes { ctx ->
                        SuitCommandRegistry.showHelpTopic(ctx.source, "cargo")
                        1
                    }
                )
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
                .then(
                    Commands.literal("give")
                        .executes { ctx -> giveStorageBlock(ctx.source, null, 1) }
                        .then(
                            Commands.argument("player", StringArgumentType.word())
                                .suggests { ctx, builder ->
                                    SuitCommandAuthz.suggestMatches(builder, ctx.source.server.playerList.players.map { it.name.string })
                                }
                                .executes { ctx ->
                                    giveStorageBlock(ctx.source, StringArgumentType.getString(ctx, "player"), 1)
                                }
                                .then(
                                    Commands.argument("qty", IntegerArgumentType.integer(1, 64))
                                        .executes { ctx ->
                                            giveStorageBlock(
                                                ctx.source,
                                                StringArgumentType.getString(ctx, "player"),
                                                IntegerArgumentType.getInteger(ctx, "qty")
                                            )
                                        }
                                )
                        )
                )
        }

        SuitCommandRegistry.registerMenuEntry(
            MenuEntry(
                id = "cargo",
                label = "모선 개인 카고 (/cargo)",
                description = "약탈 불가능한 모선 개인 보관함 현황",
                icon = { Items.ENDER_CHEST },
                order = 50,
                onClick = { p -> loadAndShowCargo(p, openGui = true) }
            )
        )
        SuitCommandRegistry.registerHelpTopic(
            HelpTopic(
                topic = "cargo",
                title = "모선 카고 (/cargo)",
                summary = "모선에 안전하게 보관되는 개인 카고 상태를 조회합니다.",
                examples = listOf(
                    "/cargo" to "내 모선 개인 카고 목록 GUI 열기",
                    "/cargo info" to "채팅으로 슬롯·상태 조회",
                    "/cargo list" to "보관 아이템 목록 조회"
                )
            )
        )
    }

    private fun accessStateLabel(state: StorageAccessState): String = when (state) {
        StorageAccessState.ACTIVE -> "정상"
        StorageAccessState.WITHDRAW_ONLY -> "반출 유예"
        StorageAccessState.FROZEN -> "동결됨"
    }

    private fun resolveItemDisplayAndIcon(resourceKey: String): Pair<String, net.minecraft.world.item.Item> {
        val parsed = runCatching { Identifier.parse(resourceKey.trim().lowercase()) }.getOrNull()
        val item = parsed?.let { BuiltInRegistries.ITEM.getOptional(it).orElse(null) }
        return if (item != null && item != Items.AIR) {
            net.minecraft.world.item.ItemStack(item).hoverName.string to item
        } else {
            resourceKey.substringAfter(':') to Items.CHEST
        }
    }

    private fun loadAndShowCargo(player: ServerPlayer, openGui: Boolean): Int {
        if (cooldown.tryAcquire(player.uuid) > 0L) {
            player.sendSystemMessage(Component.literal("[모선 카고] 잠시 후 다시 시도하세요.").withStyle(ChatFormatting.YELLOW))
            return 0
        }
        val handle = DatabaseManager.handleOrNull() ?: run {
            player.sendSystemMessage(Component.literal("[모선 카고] 데이터베이스가 준비되지 않았습니다.").withStyle(ChatFormatting.RED))
            return 0
        }
        val server = player.level().server
        val uuid = player.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val svc = StorageService(handle)
                val container = svc.ensureMothershipPersonalContainer(uuid)
                val entries = svc.listEntries(container.containerUuid)
                val accessKr = accessStateLabel(container.accessState)
                ServerSessionGuard.runOnValidatedPlayer(server, uuid, player) { live ->
                    if (!openGui) {
                        live.sendSystemMessage(
                            Component.literal("[모선 카고] 개인 카고: ${entries.size}/${container.maxSlots} 슬롯 | 상태 $accessKr")
                                .withStyle(ChatFormatting.AQUA)
                        )
                        for (e in entries.take(15)) {
                            val (itemName, _) = resolveItemDisplayAndIcon(e.resourceKey)
                            live.sendSystemMessage(
                                Component.literal("  - 슬롯 #${e.slotIndex + 1}: $itemName x${e.quantity}")
                                    .withStyle(ChatFormatting.GRAY)
                            )
                        }
                    } else {
                        SuitGuiApi.prepareGuiOpen(live, "suit_cargo_overview")
                        val pageSize = 45
                        val totalPages = ((entries.size + pageSize - 1) / pageSize).coerceAtLeast(1)
                        val gui = object : SimpleGui(MenuType.GENERIC_9x6, live, false) {
                            private var page = 0

                            init {
                                setLockPlayerInventory(true)
                                renderPage()
                            }

                            private fun renderPage() {
                                for (i in 0 until 54) clearSlot(i)
                                title = Component.literal("모선 개인 카고 (${entries.size}/${container.maxSlots})")
                                if (entries.isEmpty()) {
                                    setSlot(
                                        22,
                                        GuiElementBuilder(Items.ENDER_CHEST)
                                            .setName(Component.literal("모선 개인 카고가 비어 있습니다").withStyle(ChatFormatting.YELLOW))
                                            .addLoreLine(Component.literal("모선 안전 보관함에 수납된 물품이 이곳에 표시됩니다.").withStyle(ChatFormatting.GRAY))
                                            .addLoreLine(Component.literal("현재 상태: $accessKr (약탈 보호)").withStyle(ChatFormatting.AQUA))
                                            .build()
                                    )
                                } else {
                                    val start = page * pageSize
                                    val slice = entries.drop(start).take(pageSize)
                                    for ((idx, e) in slice.withIndex()) {
                                        val (itemName, icon) = resolveItemDisplayAndIcon(e.resourceKey)
                                        setSlot(
                                            idx,
                                            GuiElementBuilder(icon)
                                                .setName(Component.literal("$itemName x${e.quantity}").withStyle(ChatFormatting.YELLOW))
                                                .addLoreLine(Component.literal("보관 슬롯 #${e.slotIndex + 1}").withStyle(ChatFormatting.GRAY))
                                                .build()
                                        )
                                    }
                                }
                                SuitGuiLayout.renderBottomBar(
                                    gui = this,
                                    page = page,
                                    totalPages = totalPages,
                                    centerItem = GuiElementBuilder(Items.BOOK)
                                        .setName(Component.literal("상태: $accessKr · 페이지 ${page + 1}/$totalPages").withStyle(ChatFormatting.AQUA))
                                        .addLoreLine(Component.literal("약탈 보호 개인 보관함 (${entries.size}/${container.maxSlots}칸)").withStyle(ChatFormatting.GRAY)),
                                    onPrev = if (page > 0) {
                                        {
                                            SuitUiSounds.playClick(live)
                                            page--
                                            renderPage()
                                        }
                                    } else null,
                                    onNext = if (page + 1 < totalPages) {
                                        {
                                            SuitUiSounds.playClick(live)
                                            page++
                                            renderPage()
                                        }
                                    } else null,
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
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to query cargo for {}", uuid, ex)
                ServerSessionGuard.runOnValidatedPlayer(server, uuid, player) { live ->
                    live.sendSystemMessage(Component.literal("[모선 카고] 조회 중 오류가 발생했습니다.").withStyle(ChatFormatting.RED))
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

    private fun giveStorageBlock(source: CommandSourceStack, rawPlayer: String?, qty: Int): Int {
        val target = if (rawPlayer.isNullOrBlank()) {
            source.player
        } else {
            val uuid = SuitCommandAuthz.resolvePlayerUuid(source, rawPlayer)
            if (uuid != null) source.server.playerList.getPlayer(uuid) else null
        } ?: run {
            source.sendFailure(Component.literal("[Ops Storage] 온라인 대상 플레이어를 찾을 수 없습니다."))
            return 0
        }
        var remaining = qty.coerceIn(1, 64)
        while (remaining > 0) {
            val chunk = minOf(remaining, NbtStorageItems.EMPTY_MAX_STACK)
            val stack = ItemStack(NbtStorageItems.itemOrTestFallback(), chunk)
            val res = InventoryDelivery.insertUpTo(target.inventory, stack, chunk)
            if (res.remainder > 0) {
                val drop = ItemEntity(target.level(), target.x, target.y + 0.5, target.z, stack.copyWithCount(res.remainder))
                drop.setDefaultPickUpDelay()
                target.level().addFreshEntity(drop)
            }
            remaining -= chunk
        }
        source.sendSuccess(
            { Component.literal("[Ops Storage] ${target.name.string}에게 디지털 보관함 블록 x$qty 지급 완료").withStyle(ChatFormatting.GREEN) },
            true
        )
        return 1
    }
}
