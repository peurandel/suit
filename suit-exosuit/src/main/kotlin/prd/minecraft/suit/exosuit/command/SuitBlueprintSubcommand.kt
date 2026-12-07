package prd.minecraft.suit.exosuit.command

import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.minecraft.ChatFormatting
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.network.chat.Component
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.exosuit.SuitBlueprintRegistry

/**
 * `/suit blueprint` (player) and `/ops suit blueprint` (admin) command builders (`ADR-023`).
 */
object SuitBlueprintSubcommand {

    fun build(): LiteralArgumentBuilder<CommandSourceStack> =
        Commands.literal("blueprint")
            .then(
                Commands.literal("list")
                    .executes { ctx -> listBlueprints(ctx.source) }
            )
            .then(
                Commands.literal("info")
                    .then(
                        Commands.argument("blueprintId", StringArgumentType.word())
                            .executes { ctx ->
                                showBlueprintInfo(ctx.source, StringArgumentType.getString(ctx, "blueprintId"))
                            }
                    )
            )
            .then(
                Commands.literal("import")
                    .then(
                        Commands.argument("encoded", StringArgumentType.greedyString())
                            .executes { ctx ->
                                val raw = StringArgumentType.getString(ctx, "encoded").trim()
                                val isSlb1 = raw.startsWith(prd.minecraft.suit.exosuit.SuitLoadoutBlueprintCodec.PREFIX)
                                val isUuid = prd.minecraft.suit.exosuit.SuitLoadoutBlueprintCodec.parseUuidOrNull(raw) != null
                                if (!isSlb1 && !isUuid) {
                                    ctx.source.sendFailure(
                                        Component.literal("[Suit Blueprint] 플레이어 명령은 청사진 ID(UUID) 또는 SLB1: 코드만 지원합니다. 영구 설계도(SBP1:)는 `/ops suit blueprint import`를 사용하세요.")
                                    )
                                    return@executes 0
                                }
                                importBlueprint(ctx.source, raw)
                            }
                    )
            )

    fun buildOps(): LiteralArgumentBuilder<CommandSourceStack> =
        Commands.literal("blueprint")
            .requires(::hasAdminPermission)
            .then(
                Commands.literal("import")
                    .then(
                        Commands.argument("encoded", StringArgumentType.greedyString())
                            .executes { ctx ->
                                importBlueprint(ctx.source, StringArgumentType.getString(ctx, "encoded").trim())
                            }
                    )
            )
            .then(
                Commands.literal("export")
                    .then(
                        Commands.argument("blueprintId", StringArgumentType.word())
                            .executes { ctx ->
                                exportBlueprint(ctx.source, StringArgumentType.getString(ctx, "blueprintId"))
                            }
                    )
            )
            .then(
                Commands.literal("retire")
                    .then(
                        Commands.argument("blueprintId", StringArgumentType.word())
                            .then(
                                Commands.argument("reason", StringArgumentType.greedyString())
                                    .executes { ctx ->
                                        val bpId = StringArgumentType.getString(ctx, "blueprintId")
                                        val reason = StringArgumentType.getString(ctx, "reason")
                                        prd.minecraft.suit.core.command.OpsConfirmRegistry.promptConfirmation(
                                            source = ctx.source,
                                            summary = "영구 설계도 단종: $bpId",
                                            reason = reason,
                                            authorize = ::hasAdminPermission
                                        ) { liveSrc ->
                                            retireBlueprint(liveSrc, bpId, reason.trim())
                                        }
                                    }
                            )
                    )
            )
            .then(
                Commands.literal("reload")
                    .executes { ctx -> reloadBlueprints(ctx.source) }
            )

    private fun hasAdminPermission(source: CommandSourceStack): Boolean =
        prd.minecraft.suit.core.command.SuitCommandAuthz.isAdmin(source)

    private fun listBlueprints(source: CommandSourceStack): Int {
        val blueprints = SuitBlueprintRegistry.listCached().sortedBy { it.blueprintId }
        if (blueprints.isEmpty()) {
            source.sendSuccess(
                { Component.literal("[Suit Blueprint] 등록된 설계도가 없습니다.").withStyle(ChatFormatting.YELLOW) },
                false
            )
            return 1
        }
        source.sendSuccess(
            { Component.literal("[Suit Blueprint] 설계도 목록 (${blueprints.size}종):").withStyle(ChatFormatting.AQUA) },
            false
        )
        for (bp in blueprints) {
            val status = if (bp.active) "활성" else "단종"
            source.sendSuccess(
                {
                    Component.literal(
                        "  - ${bp.blueprintId} (rev.${bp.revision}) | ${bp.displayName} | $status | 연료 ${bp.bakedSpec.maxFuel}, 스택 ${bp.bakedSpec.maxImpulseCharges}"
                    ).withStyle(if (bp.active) ChatFormatting.GRAY else ChatFormatting.DARK_GRAY)
                },
                false
            )
        }
        return 1
    }

    private fun showBlueprintInfo(source: CommandSourceStack, blueprintId: String): Int {
        val bp = SuitBlueprintRegistry.resolve(blueprintId)
        if (bp != null) {
            val status = if (bp.active) "활성" else "단종(기존 발급 슈트는 원형 유지)"
            val spec = bp.bakedSpec
            source.sendSuccess(
                { Component.literal("[Suit Blueprint] ${bp.displayName} (${bp.blueprintId} rev.${bp.revision})").withStyle(ChatFormatting.AQUA) },
                false
            )
            source.sendSuccess(
                { Component.literal("  상태: $status | 외형: ${bp.projectionItemId}").withStyle(ChatFormatting.GRAY) },
                false
            )
            source.sendSuccess(
                {
                    Component.literal(
                        "  성능: 연료 ${spec.maxFuel} (소모 ${spec.impulseFuelCost}), 발열 상한 ${spec.maxHeat} (냉각 ${spec.passiveCoolingPerSecond}/s), 스택 ${spec.maxImpulseCharges} (${spec.chargeRegenMs}ms), 추진 ${spec.baseThrustSpeed}"
                    ).withStyle(ChatFormatting.GRAY)
                },
                false
            )
            return 1
        }

        // Player-shared Armory loadout blueprint lookup by UUID (e.g. shared on Discord)
        val sharedUuid = prd.minecraft.suit.exosuit.SuitLoadoutBlueprintCodec.parseUuidOrNull(blueprintId)
        if (sharedUuid == null) {
            source.sendFailure(Component.literal("[Suit Blueprint] 설계도를 찾을 수 없습니다: $blueprintId"))
            return 0
        }
        val handle = DatabaseManager.handleOrNull()
        if (handle == null) {
            source.sendFailure(Component.literal("[Suit Blueprint] 데이터베이스가 아직 준비되지 않았습니다."))
            return 0
        }
        val server = source.server
        val callerPlayer = runCatching { source.playerOrException }.getOrNull()
        val callerUuid = callerPlayer?.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val record = prd.minecraft.suit.exosuit.SuitLoadoutBlueprintService(handle).findById(sharedUuid)
                val lines: List<Component> = if (record == null) {
                    listOf(Component.literal("[Suit 청사진] 해당 청사진 ID를 찾을 수 없습니다: $sharedUuid").withStyle(ChatFormatting.RED))
                } else {
                    val p = record.payload
                    fun partLabel(id: String?): String =
                        id?.let { prd.minecraft.suit.exosuit.SuitPartRegistry.findPart(it)?.displayName ?: it } ?: "-"
                    buildList {
                        add(Component.literal("[Suit 청사진] '${record.name}' (ID: ${record.blueprintUuid})").withStyle(ChatFormatting.AQUA))
                        add(
                            Component.literal(
                                "  골격: 코어=${partLabel(p.corePartId)} | 장갑=${partLabel(p.armorPartId)} | 추진=${partLabel(p.propulsionPartId)} | 프레임=${partLabel(p.framePartId)}"
                            ).withStyle(ChatFormatting.GRAY)
                        )
                        val hotbarSummary = if (p.activeSlots.isEmpty()) "없음" else p.activeSlots.entries.sortedBy { it.key }
                            .joinToString(", ") { (k, v) -> "[${k + 1}] ${partLabel(v)}" }
                        add(Component.literal("  활성 핫바: $hotbarSummary").withStyle(ChatFormatting.YELLOW))
                        if (p.softwarePartIds.isNotEmpty()) {
                            add(
                                Component.literal("  소프트웨어 칩(${p.softwarePartIds.size}): ${p.softwarePartIds.joinToString(", ") { partLabel(it) }}")
                                    .withStyle(ChatFormatting.LIGHT_PURPLE)
                            )
                        }
                        val importBtn = Component.literal("[클릭하여 내 청사진으로 가져오기]")
                            .withStyle(
                                net.minecraft.network.chat.Style.EMPTY
                                    .withColor(ChatFormatting.GREEN)
                                    .withUnderlined(true)
                                    .withClickEvent(net.minecraft.network.chat.ClickEvent.SuggestCommand("/suit blueprint import ${record.blueprintUuid}"))
                            )
                        add(Component.literal("  ").append(importBtn))
                    }
                }
                if (callerPlayer != null && callerUuid != null) {
                    prd.minecraft.suit.thread.ServerSessionGuard.runOnValidatedPlayer(server, callerUuid, callerPlayer) { live ->
                        lines.forEach { live.sendSystemMessage(it) }
                    }
                } else {
                    server.execute { lines.forEach { line -> source.sendSuccess({ line }, false) } }
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to inspect loadout blueprint {}", sharedUuid, ex)
                server.execute {
                    source.sendFailure(Component.literal("[Suit 청사진] 청사진 조회 중 오류가 발생했습니다."))
                }
            }
        }
        return 1
    }

    private fun importBlueprint(source: CommandSourceStack, encoded: String): Int {
        if (SuitCoreRuntime.isShuttingDown) {
            source.sendFailure(Component.literal("[Suit Blueprint] 서버 종료 중에는 설계도를 등록할 수 없습니다."))
            return 0
        }
        val handle = DatabaseManager.handleOrNull()
        if (handle == null) {
            source.sendFailure(Component.literal("[Suit Blueprint] 데이터베이스가 아직 준비되지 않았습니다."))
            return 0
        }
        val server = source.server

        // Player-owned Armory loadout blueprint import: either SLB1: share code OR shared blueprint UUID (INV-IDN-001)
        val isSlb1 = encoded.startsWith(prd.minecraft.suit.exosuit.SuitLoadoutBlueprintCodec.PREFIX)
        val sharedUuid = if (isSlb1) null else prd.minecraft.suit.exosuit.SuitLoadoutBlueprintCodec.parseUuidOrNull(encoded)
        if (isSlb1 || sharedUuid != null) {
            val player = runCatching { source.playerOrException }.getOrElse {
                source.sendFailure(Component.literal("[Suit Blueprint] 개인 청사진(SLB1: / ID)은 인게임 플레이어만 가져올 수 있습니다."))
                return 0
            }
            val slbPayload = if (isSlb1) {
                runCatching { prd.minecraft.suit.exosuit.SuitLoadoutBlueprintCodec.decode(encoded) }
                    .getOrElse { ex ->
                        source.sendFailure(Component.literal("[Suit Blueprint] 잘못된 SLB1: 청사진 코드입니다: ${ex.message}"))
                        return 0
                    }
            } else {
                null
            }
            val playerUuid = player.uuid
            SuitCoreRuntime.ioScope.launch {
                try {
                    val service = prd.minecraft.suit.exosuit.SuitLoadoutBlueprintService(handle)
                    val saved = if (slbPayload != null) {
                        service.saveBlueprint(playerUuid, slbPayload.name, slbPayload)
                    } else {
                        service.importById(playerUuid, sharedUuid!!)
                    }
                    prd.minecraft.suit.thread.ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) { livePlayer ->
                        prd.minecraft.suit.exosuit.gui.ArmoryBlueprintGui.sendSavedBlueprintShareMessage(
                            player = livePlayer,
                            record = saved,
                            prefixText = "'${saved.name}' 가져오기 완료 (무기고 → 설계 청사진에서 적용) — "
                        )
                    }
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: NoSuchElementException) {
                    prd.minecraft.suit.thread.ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) { livePlayer ->
                        livePlayer.sendSystemMessage(Component.literal("[Suit 청사진] ${ex.message}").withStyle(ChatFormatting.RED))
                    }
                } catch (ex: IllegalStateException) {
                    prd.minecraft.suit.thread.ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) { livePlayer ->
                        livePlayer.sendSystemMessage(Component.literal("[Suit 청사진] ${ex.message}").withStyle(ChatFormatting.RED))
                    }
                } catch (ex: IllegalArgumentException) {
                    prd.minecraft.suit.thread.ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) { livePlayer ->
                        livePlayer.sendSystemMessage(Component.literal("[Suit 청사진] ${ex.message}").withStyle(ChatFormatting.RED))
                    }
                } catch (ex: Exception) {
                    SuitCoreRuntime.logger.error("Failed to import personal loadout blueprint for {}", playerUuid, ex)
                    prd.minecraft.suit.thread.ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) { livePlayer ->
                        livePlayer.sendSystemMessage(
                            Component.literal("[Suit 청사진] 청사진 저장 중 오류가 발생했습니다.").withStyle(ChatFormatting.RED)
                        )
                    }
                }
            }
            return 1
        }

        // SBP1: permanent admin suit blueprint (OP-only)
        if (!hasAdminPermission(source)) {
            source.sendFailure(
                Component.literal("[Suit Blueprint] SBP1: 영구 설계도 등록은 관리자 전용입니다. 개인 청사진은 청사진 ID(UUID) 또는 SLB1: 코드를 입력하세요.")
            )
            return 0
        }
        SuitCoreRuntime.ioScope.launch {
            try {
                val saved = SuitBlueprintRegistry.importEncodedBlueprint(handle, encoded)
                server.execute {
                    source.sendSuccess(
                        {
                            Component.literal(
                                "[Suit Blueprint] 설계도 등록/갱신 완료: ${saved.blueprintId} (rev.${saved.revision}, ${saved.displayName})"
                            ).withStyle(ChatFormatting.GREEN)
                        },
                        true
                    )
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: IllegalArgumentException) {
                server.execute {
                    source.sendFailure(Component.literal("[Suit Blueprint] 잘못된 설계도 코드입니다: ${ex.message}"))
                }
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to import blueprint", ex)
                server.execute {
                    source.sendFailure(Component.literal("[Suit Blueprint] 설계도 등록 중 오류가 발생했습니다."))
                }
            }
        }
        return 1
    }

    private fun exportBlueprint(source: CommandSourceStack, blueprintId: String): Int {
        val handle = DatabaseManager.handleOrNull()
        if (handle == null) {
            source.sendFailure(Component.literal("[Suit Blueprint] 데이터베이스가 아직 준비되지 않았습니다."))
            return 0
        }
        val server = source.server
        SuitCoreRuntime.ioScope.launch {
            try {
                val encoded = SuitBlueprintRegistry.exportEncodedBlueprint(handle, blueprintId)
                server.execute {
                    if (encoded == null) {
                        source.sendFailure(Component.literal("[Suit Blueprint] 설계도를 찾을 수 없습니다: $blueprintId"))
                        return@execute
                    }
                    source.sendSuccess(
                        { Component.literal("[Suit Blueprint] $blueprintId 인코딩 코드:").withStyle(ChatFormatting.AQUA) },
                        false
                    )
                    source.sendSuccess(
                        { Component.literal(encoded).withStyle(ChatFormatting.YELLOW) },
                        false
                    )
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to export blueprint {}", blueprintId, ex)
                server.execute {
                    source.sendFailure(Component.literal("[Suit Blueprint] 설계도 내보내기 중 오류가 발생했습니다."))
                }
            }
        }
        return 1
    }

    private fun retireBlueprint(source: CommandSourceStack, blueprintId: String, reason: String): Int {
        if (SuitCoreRuntime.isShuttingDown) {
            source.sendFailure(Component.literal("[Suit Blueprint] 서버 종료 중에는 설계도를 단종 처리할 수 없습니다."))
            return 0
        }
        val handle = DatabaseManager.handleOrNull()
        if (handle == null) {
            source.sendFailure(Component.literal("[Suit Blueprint] 데이터베이스가 아직 준비되지 않았습니다."))
            return 0
        }
        val operator = source.player?.uuid ?: source.textName
        val server = source.server
        SuitCoreRuntime.ioScope.launch {
            try {
                val retired = SuitBlueprintRegistry.retireBlueprint(handle, blueprintId)
                if (retired) {
                    SuitCoreRuntime.logger.warn(
                        "Operator {} retired blueprint {} reason='{}'",
                        operator, blueprintId, reason
                    )
                }
                server.execute {
                    if (retired) {
                        source.sendSuccess(
                            {
                                Component.literal(
                                    "[Suit Blueprint] 설계도 $blueprintId 를 단종 처리했습니다. (이미 발급된 슈트는 불변 유지)"
                                ).withStyle(ChatFormatting.YELLOW)
                            },
                            true
                        )
                    } else {
                        source.sendFailure(
                            Component.literal("[Suit Blueprint] 단종할 활성 설계도를 찾을 수 없습니다: $blueprintId")
                        )
                    }
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to retire blueprint {}", blueprintId, ex)
                server.execute {
                    source.sendFailure(Component.literal("[Suit Blueprint] 설계도 단종 처리 중 오류가 발생했습니다."))
                }
            }
        }
        return 1
    }

    private fun reloadBlueprints(source: CommandSourceStack): Int {
        val handle = DatabaseManager.handleOrNull()
        if (handle == null) {
            source.sendFailure(Component.literal("[Suit Blueprint] 데이터베이스가 아직 준비되지 않았습니다."))
            return 0
        }
        val server = source.server
        SuitCoreRuntime.ioScope.launch {
            try {
                val loaded = SuitBlueprintRegistry.loadFromDatabase(handle)
                server.execute {
                    source.sendSuccess(
                        {
                            Component.literal(
                                "[Suit Blueprint] PostgreSQL에서 설계도 ${loaded.size}종을 다시 불러왔습니다."
                            ).withStyle(ChatFormatting.GREEN)
                        },
                        true
                    )
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to reload blueprints", ex)
                server.execute {
                    source.sendFailure(Component.literal("[Suit Blueprint] 설계도 리로드 중 오류가 발생했습니다."))
                }
            }
        }
        return 1
    }
}

