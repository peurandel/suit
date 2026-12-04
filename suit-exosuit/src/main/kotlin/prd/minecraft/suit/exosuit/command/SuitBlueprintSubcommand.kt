package prd.minecraft.suit.exosuit.command

import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.minecraft.ChatFormatting
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.network.chat.Component
import net.minecraft.server.permissions.Permissions
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.exosuit.SuitBlueprintRegistry

/**
 * `/suit blueprint` command tree for permanent suit blueprint library management.
 *
 * Permissions:
 * - `list`, `info`: open to all players (lock-free cached snapshot read, `INV-THR-001`).
 * - `import`, `export`, `retire`, `reload`: operator-only (`COMMANDS_GAMEMASTER` / `COMMANDS_ADMIN`).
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
                    .requires(::hasAdminPermission)
                    .then(
                        Commands.argument("encoded", StringArgumentType.greedyString())
                            .executes { ctx ->
                                importBlueprint(ctx.source, StringArgumentType.getString(ctx, "encoded").trim())
                            }
                    )
            )
            .then(
                Commands.literal("export")
                    .requires(::hasAdminPermission)
                    .then(
                        Commands.argument("blueprintId", StringArgumentType.word())
                            .executes { ctx ->
                                exportBlueprint(ctx.source, StringArgumentType.getString(ctx, "blueprintId"))
                            }
                    )
            )
            .then(
                Commands.literal("retire")
                    .requires(::hasAdminPermission)
                    .then(
                        Commands.argument("blueprintId", StringArgumentType.word())
                            .executes { ctx ->
                                retireBlueprint(ctx.source, StringArgumentType.getString(ctx, "blueprintId"))
                            }
                    )
            )
            .then(
                Commands.literal("reload")
                    .requires(::hasAdminPermission)
                    .executes { ctx -> reloadBlueprints(ctx.source) }
            )

    private fun hasAdminPermission(source: CommandSourceStack): Boolean =
        source.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER) ||
            source.permissions().hasPermission(Permissions.COMMANDS_ADMIN)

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
        if (bp == null) {
            source.sendFailure(Component.literal("[Suit Blueprint] 설계도를 찾을 수 없습니다: $blueprintId"))
            return 0
        }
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

    private fun retireBlueprint(source: CommandSourceStack, blueprintId: String): Int {
        if (SuitCoreRuntime.isShuttingDown) {
            source.sendFailure(Component.literal("[Suit Blueprint] 서버 종료 중에는 설계도를 단종 처리할 수 없습니다."))
            return 0
        }
        val handle = DatabaseManager.handleOrNull()
        if (handle == null) {
            source.sendFailure(Component.literal("[Suit Blueprint] 데이터베이스가 아직 준비되지 않았습니다."))
            return 0
        }
        val server = source.server
        SuitCoreRuntime.ioScope.launch {
            try {
                val retired = SuitBlueprintRegistry.retireBlueprint(handle, blueprintId)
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

