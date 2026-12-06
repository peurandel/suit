package prd.minecraft.suit.ops

import com.mojang.brigadier.CommandDispatcher
import com.mojang.brigadier.arguments.LongArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.lucko.fabric.api.permissions.v0.Permissions as FabricPermissions
import net.minecraft.ChatFormatting
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.network.chat.Component
import net.minecraft.server.permissions.Permissions as McPermissions
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.persistence.StaleDeliveryMonitor
import prd.minecraft.suit.core.persistence.StaleResolutionAction
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.database.UserRepository
import prd.minecraft.suit.thread.ServerSessionGuard
import java.time.Duration
import java.util.UUID

/**
 * `/ops` live operations command tree (`REQ-OPS-001 ~ 004`).
 */
object OpsCommand {

    fun register(dispatcher: CommandDispatcher<CommandSourceStack>) {
        prd.minecraft.suit.core.command.SuitCommandRegistry.setOpsRootExecutor { source ->
            val player = source.player
            if (player != null) {
                openOpsDashboard(player)
            } else {
                listCircuitBreakers(source)
            }
            1
        }
        prd.minecraft.suit.core.command.SuitCommandRegistry.registerMenuEntry(
            prd.minecraft.suit.core.command.MenuEntry(
                id = "ops",
                label = "운영 대시보드 (/ops)",
                description = "서킷 브레이커 · 장기 정산 · Vanish",
                icon = { net.minecraft.world.item.Items.COMMAND_BLOCK },
                order = 95,
                visible = { p -> prd.minecraft.suit.core.command.SuitCommandAuthz.isModerator(p.createCommandSourceStack()) },
                onClick = { p -> openOpsDashboard(p) }
            )
        )
        prd.minecraft.suit.core.command.SuitCommandRegistry.registerOpsBranch {
            Commands.literal("circuit")
                .requires(::hasAnyOpsPermission)
                .then(
                    Commands.literal("list")
                        .executes { ctx -> listCircuitBreakers(ctx.source) }
                )
                .then(
                    Commands.literal("trip")
                        .requires(::hasAdminOpsPermission)
                        .then(
                            Commands.argument("gateKey", StringArgumentType.word())
                                .then(
                                    Commands.argument("reason", StringArgumentType.greedyString())
                                        .executes { ctx ->
                                            val gate = StringArgumentType.getString(ctx, "gateKey")
                                            val reason = StringArgumentType.getString(ctx, "reason")
                                            val src = ctx.source
                                            prd.minecraft.suit.core.command.OpsConfirmRegistry.promptConfirmation(
                                                source = src,
                                                summary = "서킷 브레이커 차단: $gate",
                                                reason = reason
                                            ) {
                                                setCircuit(src, gate, tripped = true, reason = reason.trim())
                                            }
                                        }
                                )
                        )
                )
                .then(
                    Commands.literal("reset")
                        .requires(::hasAdminOpsPermission)
                        .then(
                            Commands.argument("gateKey", StringArgumentType.word())
                                .then(
                                    Commands.argument("reason", StringArgumentType.greedyString())
                                        .executes { ctx ->
                                            val reason = StringArgumentType.getString(ctx, "reason").trim()
                                            if (reason.isEmpty()) {
                                                ctx.source.sendFailure(Component.literal("[Ops] 감사 사유(reason)는 필수입니다."))
                                                return@executes 0
                                            }
                                            setCircuit(ctx.source, StringArgumentType.getString(ctx, "gateKey"), tripped = false, reason = reason)
                                        }
                                )
                        )
                )
        }
        prd.minecraft.suit.core.command.SuitCommandRegistry.registerOpsBranch {
            Commands.literal("sanction")
                .requires(::hasAnyOpsPermission)
                .then(
                    Commands.argument("type", StringArgumentType.word())
                        .then(
                            Commands.argument("targetUuid", StringArgumentType.string())
                                .then(
                                    Commands.argument("durationMinutes", LongArgumentType.longArg(0L))
                                        .then(
                                            Commands.argument("reason", StringArgumentType.greedyString())
                                                .executes { ctx ->
                                                    val type = StringArgumentType.getString(ctx, "type")
                                                    val target = StringArgumentType.getString(ctx, "targetUuid")
                                                    val mins = LongArgumentType.getLong(ctx, "durationMinutes")
                                                    val reason = StringArgumentType.getString(ctx, "reason")
                                                    val src = ctx.source
                                                    prd.minecraft.suit.core.command.OpsConfirmRegistry.promptConfirmation(
                                                        source = src,
                                                        summary = "제재 발급: $type -> $target (${mins}분)",
                                                        reason = reason
                                                    ) {
                                                        issueSanction(src, type, target, mins, reason.trim())
                                                    }
                                                }
                                        )
                                )
                        )
                )
        }
        prd.minecraft.suit.core.command.SuitCommandRegistry.registerOpsBranch {
            Commands.literal("stale")
                .requires(::hasAdminOpsPermission)
                .executes { ctx -> listStale(ctx.source) }
                .then(Commands.literal("list").executes { ctx -> listStale(ctx.source) })
                .then(
                    Commands.literal("resolve")
                        .then(
                            Commands.argument("domain", StringArgumentType.word())
                                .then(
                                    Commands.argument("recordId", StringArgumentType.string())
                                        .then(
                                            Commands.argument("action", StringArgumentType.word())
                                                .then(
                                                    Commands.argument("reason", StringArgumentType.greedyString())
                                                        .executes { ctx ->
                                                            val domain = StringArgumentType.getString(ctx, "domain")
                                                            val recId = StringArgumentType.getString(ctx, "recordId")
                                                            val action = StringArgumentType.getString(ctx, "action")
                                                            val reason = StringArgumentType.getString(ctx, "reason")
                                                            val src = ctx.source
                                                            prd.minecraft.suit.core.command.OpsConfirmRegistry.promptConfirmation(
                                                                source = src,
                                                                summary = "Stale 복구: $domain/$recId -> $action",
                                                                reason = reason
                                                            ) {
                                                                resolveStale(src, domain, recId, action, reason.trim())
                                                            }
                                                        }
                                                )
                                        )
                                )
                        )
                )
        }
        prd.minecraft.suit.core.command.SuitCommandRegistry.registerOpsBranch {
            Commands.literal("vanish")
                .requires(::hasAnyOpsPermission)
                .executes { ctx -> toggleVanish(ctx.source) }
        }
        prd.minecraft.suit.core.command.SuitCommandRegistry.registerOpsBranch {
            Commands.literal("inspect")
                .requires(::hasAnyOpsPermission)
                .then(
                    Commands.argument("playerName", StringArgumentType.word())
                        .executes { ctx ->
                            inspectPlayer(ctx.source, StringArgumentType.getString(ctx, "playerName"))
                        }
                )
        }
        prd.minecraft.suit.core.command.SuitCommandRegistry.registerOpsBranch {
            Commands.literal("status")
                .requires(::hasAnyOpsPermission)
                .executes { ctx ->
                    val tripped = OpsRuntime.circuitBreakers.snapshot().values.count { it.isTripped }
                    val mods = SuitCoreRuntime.registry.modulesInOrder().size
                    val vanishedCount = ctx.source.server.playerList.players.count { OpsStaffTools.isVanished(it.uuid) }
                    ctx.source.sendSuccess(
                        {
                            Component.literal(
                                "[Ops Status] 로드 모듈: ${mods}개 | 차단 서킷: ${tripped}개 | Vanish: ${vanishedCount}명 | PROD=${SuitCoreRuntime.isProdMode}"
                            ).withStyle(ChatFormatting.AQUA)
                        },
                        false
                    )
                    1
                }
        }
    }

    private fun openOpsDashboard(player: net.minecraft.server.level.ServerPlayer) {
        prd.minecraft.suit.core.gui.SuitGuiApi.prepareGuiOpen(player, "suit_ops_dashboard")
        val isAdmin = prd.minecraft.suit.core.command.SuitCommandAuthz.isAdmin(player.createCommandSourceStack())
        val gui = object : eu.pb4.sgui.api.gui.SimpleGui(net.minecraft.world.inventory.MenuType.GENERIC_9x3, player, false) {
            init {
                title = Component.literal("Suit 운영 대시보드 (/ops)")
                render()
            }

            private fun render() {
                val snap = OpsRuntime.circuitBreakers.snapshot().toSortedMap()
                var slot = 1
                for ((gate, state) in snap) {
                    if (slot > 7) break
                    val icon = if (state.isTripped) net.minecraft.world.item.Items.REDSTONE_BLOCK else net.minecraft.world.item.Items.EMERALD_BLOCK
                    setSlot(
                        slot++,
                        eu.pb4.sgui.api.elements.GuiElementBuilder(icon)
                            .setName(Component.literal("$gate: ${if (state.isTripped) "TRIPPED" else "CLOSED"}").withStyle(if (state.isTripped) ChatFormatting.RED else ChatFormatting.GREEN))
                            .addLoreLine(Component.literal(if (state.isTripped) "사유: ${state.reason}" else "정상 가동 중").withStyle(ChatFormatting.GRAY))
                            .addLoreLine(Component.literal(if (isAdmin) "클릭: 확인 토큰 요청/해제" else "조회 전용 (staff_admin 필요)").withStyle(ChatFormatting.DARK_GRAY))
                            .setCallback(Runnable {
                                if (!isAdmin) return@Runnable
                                val src = player.createCommandSourceStack()
                                close()
                                if (state.isTripped) {
                                    setCircuit(src, gate, tripped = false, reason = "dashboard reset")
                                } else {
                                    prd.minecraft.suit.core.command.OpsConfirmRegistry.promptConfirmation(
                                        source = src,
                                        summary = "서킷 브레이커 차단: $gate",
                                        reason = "dashboard emergency trip"
                                    ) {
                                        setCircuit(src, gate, tripped = true, reason = "dashboard emergency trip")
                                    }
                                }
                            })
                            .build()
                    )
                }
                setSlot(
                    11,
                    eu.pb4.sgui.api.elements.GuiElementBuilder(net.minecraft.world.item.Items.CLOCK)
                        .setName(Component.literal("Stale DELIVERING 조회").withStyle(ChatFormatting.GOLD))
                        .addLoreLine(Component.literal("장기 보류 정산/지급 목록 출력 (/ops stale)").withStyle(ChatFormatting.GRAY))
                        .setCallback(Runnable {
                            close()
                            if (isAdmin) listStale(player.createCommandSourceStack())
                        })
                        .build()
                )
                val vanished = OpsStaffTools.isVanished(player.uuid)
                setSlot(
                    13,
                    eu.pb4.sgui.api.elements.GuiElementBuilder(if (vanished) net.minecraft.world.item.Items.ENDER_EYE else net.minecraft.world.item.Items.ENDER_PEARL)
                        .setName(Component.literal("Vanish: ${if (vanished) "ON" else "OFF"}").withStyle(ChatFormatting.AQUA))
                        .setCallback(Runnable {
                            toggleVanish(player.createCommandSourceStack())
                            render()
                        })
                        .build()
                )
                setSlot(
                    15,
                    eu.pb4.sgui.api.elements.GuiElementBuilder(net.minecraft.world.item.Items.BEACON)
                        .setName(Component.literal("서버 상태 요약").withStyle(ChatFormatting.GREEN))
                        .addLoreLine(Component.literal("모듈: ${SuitCoreRuntime.registry.modulesInOrder().size}개 | PROD=${SuitCoreRuntime.isProdMode}").withStyle(ChatFormatting.GRAY))
                        .addLoreLine(Component.literal("차단 서킷: ${snap.values.count { it.isTripped }}개").withStyle(ChatFormatting.GRAY))
                        .build()
                )
            }
        }
        gui.open()
    }

    private fun hasAnyOpsPermission(source: CommandSourceStack): Boolean =
        prd.minecraft.suit.core.command.SuitCommandAuthz.isModerator(source)

    private fun hasAdminOpsPermission(source: CommandSourceStack): Boolean =
        prd.minecraft.suit.core.command.SuitCommandAuthz.isAdmin(source)

    private fun listCircuitBreakers(source: CommandSourceStack): Int {
        source.sendSuccess({ Component.literal("[Ops] 서킷 브레이커 현황:").withStyle(ChatFormatting.AQUA) }, false)
        for ((gate, state) in OpsRuntime.circuitBreakers.snapshot().toSortedMap()) {
            val status = if (state.isTripped) "TRIPPED (${state.reason})" else "CLOSED"
            val color = if (state.isTripped) ChatFormatting.RED else ChatFormatting.GREEN
            source.sendSuccess({ Component.literal("  - $gate: $status").withStyle(color) }, false)
        }
        return 1
    }

    private fun setCircuit(source: CommandSourceStack, gateKey: String, tripped: Boolean, reason: String): Int {
        val handle = DatabaseManager.handleOrNull() ?: run {
            source.sendFailure(Component.literal("[Ops] DB가 초기화되지 않았습니다."))
            return 0
        }
        val isConsole = source.player == null
        val actorUuid: UUID? = source.player?.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val res = OpsRuntime.circuitBreakers.setGate(handle, actorUuid, gateKey, tripped, reason, isConsole)
                source.server.execute {
                    if (res.success) {
                        source.sendSuccess({ Component.literal("[Ops] ${res.message}").withStyle(ChatFormatting.YELLOW) }, true)
                    } else {
                        source.sendFailure(Component.literal("[Ops] ${res.message}"))
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                source.server.execute { source.sendFailure(Component.literal("[Ops] 오류: ${ex.message}")) }
            }
        }
        return 1
    }

    private fun issueSanction(
        source: CommandSourceStack,
        rawType: String,
        rawTargetUuid: String,
        durationMinutes: Long,
        reason: String
    ): Int {
        val type = SanctionType.fromNameOrNull(rawType) ?: run {
            source.sendFailure(Component.literal("[Ops] 알 수 없는 제재 유형: $rawType"))
            return 0
        }
        val targetUuid = runCatching { UUID.fromString(rawTargetUuid.trim()) }.getOrElse {
            source.sendFailure(Component.literal("[Ops] 잘못된 UUID: $rawTargetUuid"))
            return 0
        }
        val svc = OpsRuntime.sanctionServiceOrNull() ?: run {
            source.sendFailure(Component.literal("[Ops] DB가 초기화되지 않았습니다."))
            return 0
        }
        val isConsole = source.player == null
        val actorUuid: UUID? = source.player?.uuid
        val duration = if (durationMinutes > 0L) Duration.ofMinutes(durationMinutes) else null
        SuitCoreRuntime.ioScope.launch {
            try {
                val res = svc.issueSanction(actorUuid, targetUuid, type, duration, reason, null, isConsole)
                source.server.execute {
                    if (res.success) {
                        source.sendSuccess({ Component.literal("[Ops] ${res.message}").withStyle(ChatFormatting.GOLD) }, true)
                    } else {
                        source.sendFailure(Component.literal("[Ops] ${res.message}"))
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                source.server.execute { source.sendFailure(Component.literal("[Ops] 오류: ${ex.message}")) }
            }
        }
        return 1
    }

    private fun listStale(source: CommandSourceStack): Int {
        val handle = DatabaseManager.handleOrNull() ?: run {
            source.sendFailure(Component.literal("[Ops] DB가 초기화되지 않았습니다."))
            return 0
        }
        val threshold = StaleDeliveryMonitor.DEFAULT_STALE_THRESHOLD_MINUTES
        SuitCoreRuntime.ioScope.launch {
            try {
                val entries = OpsRuntime.staleRecovery.listAllStaleDeliveries(handle, threshold)
                source.server.execute {
                    if (entries.isEmpty()) {
                        source.sendSuccess({ Component.literal("[Ops] 지연된 DELIVERING 건이 없습니다.").withStyle(ChatFormatting.GREEN) }, false)
                    } else {
                        source.sendSuccess({ Component.literal("[Ops] Stale DELIVERING ${entries.size}건:").withStyle(ChatFormatting.YELLOW) }, false)
                        for (e in entries.take(20)) {
                            source.sendSuccess({ Component.literal("  [${e.domain}] ${e.summary}").withStyle(ChatFormatting.GRAY) }, false)
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                source.server.execute { source.sendFailure(Component.literal("[Ops] 조회 오류: ${ex.message}")) }
            }
        }
        return 1
    }

    private fun resolveStale(
        source: CommandSourceStack,
        domain: String,
        recordId: String,
        rawAction: String,
        reason: String
    ): Int {
        val action = runCatching { StaleResolutionAction.valueOf(rawAction.trim().uppercase()) }.getOrElse {
            source.sendFailure(Component.literal("[Ops] action은 CONFIRM_DELIVERED 또는 REOPEN_AVAILABLE 여야 합니다."))
            return 0
        }
        val handle = DatabaseManager.handleOrNull() ?: run {
            source.sendFailure(Component.literal("[Ops] DB가 초기화되지 않았습니다."))
            return 0
        }
        val isConsole = source.player == null
        val actorUuid: UUID? = source.player?.uuid
        val minAge = StaleDeliveryMonitor.DEFAULT_STALE_THRESHOLD_MINUTES
        SuitCoreRuntime.ioScope.launch {
            try {
                val out = OpsRuntime.staleRecovery.resolveStaleDelivery(
                    handle, actorUuid, domain, recordId, action, reason, minAge, isConsole
                )
                source.server.execute {
                    if (out.success) {
                        source.sendSuccess({ Component.literal("[Ops] ${out.message}").withStyle(ChatFormatting.GREEN) }, true)
                    } else {
                        source.sendFailure(Component.literal("[Ops] ${out.message}"))
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                source.server.execute { source.sendFailure(Component.literal("[Ops] 오류: ${ex.message}")) }
            }
        }
        return 1
    }

    private fun toggleVanish(source: CommandSourceStack): Int {
        val player = source.player ?: run {
            source.sendFailure(Component.literal("[Ops] 플레이어만 Vanish를 토글할 수 있습니다."))
            return 0
        }
        val res = OpsStaffTools.toggleVanish(player.uuid, bypassAuthForConsole = hasAdminOpsPermission(source))
        if (res.success) {
            source.sendSuccess({ Component.literal("[Ops] ${res.message}").withStyle(ChatFormatting.AQUA) }, false)
            return 1
        }
        source.sendFailure(Component.literal("[Ops] ${res.message}"))
        return 0
    }

    private fun inspectPlayer(source: CommandSourceStack, playerName: String): Int {
        val target = source.server.playerList.getPlayerByName(playerName) ?: run {
            source.sendFailure(Component.literal("[Ops] 접속 중인 플레이어 '$playerName'을(를) 찾을 수 없습니다."))
            return 0
        }
        val handle = DatabaseManager.handleOrNull()
        val invSnap = OpsStaffTools.captureReadOnlyInventory(target, null, 0)
        if (handle == null) {
            source.sendSuccess(
                { Component.literal("[Ops Inspect] ${invSnap.playerName} | 인벤 ${invSnap.mainInventorySummary.size}칸 | ${invSnap.armorSummary.joinToString(", ")}").withStyle(ChatFormatting.AQUA) },
                false
            )
            return 1
        }
        val callerPlayer = source.player
        val targetUuid = target.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val balance = UserRepository(handle).findByUuid(targetUuid)?.balance
                val activeSanctions = OpsSanctionService(handle).listActiveSanctions(targetUuid).size
                val report = Component.literal(
                    "[Ops Inspect] ${invSnap.playerName} | 잔고=${balance ?: 0} | 활성제재=$activeSanctions | 인벤=${invSnap.mainInventorySummary.size}칸"
                ).withStyle(ChatFormatting.AQUA)
                if (callerPlayer != null) {
                    ServerSessionGuard.runOnValidatedPlayer(source.server, callerPlayer.uuid, callerPlayer) {
                        callerPlayer.sendSystemMessage(report)
                    }
                } else {
                    source.server.execute { source.sendSuccess({ report }, false) }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                val err = Component.literal("[Ops] 조회 오류: ${ex.message}")
                if (callerPlayer != null) {
                    ServerSessionGuard.runOnValidatedPlayer(source.server, callerPlayer.uuid, callerPlayer) {
                        callerPlayer.sendSystemMessage(err)
                    }
                } else {
                    source.server.execute { source.sendFailure(err) }
                }
            }
        }
        return 1
    }
}
