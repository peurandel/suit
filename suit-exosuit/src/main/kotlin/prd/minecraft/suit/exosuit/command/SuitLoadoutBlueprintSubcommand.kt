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
import prd.minecraft.suit.exosuit.SuitLoadoutBlueprintCodec
import prd.minecraft.suit.exosuit.SuitLoadoutBlueprintService
import prd.minecraft.suit.exosuit.gui.SuitArmoryGui
import prd.minecraft.suit.thread.ServerSessionGuard

/**
 * Player-facing `/suit bp` subcommand for `SBP2:` Armory Loadout Blueprints (`suit_loadout_blueprints`):
 * - `/suit bp import <SBP2:...> [name]`
 * - `/suit bp export <name|uuid>`
 * - `/suit bp list`
 * - `/suit bp delete <name|uuid>`
 */
object SuitLoadoutBlueprintSubcommand {

    fun build(): LiteralArgumentBuilder<CommandSourceStack> =
        Commands.literal("bp")
            .then(
                Commands.literal("list")
                    .executes { ctx -> listOwned(ctx.source) }
            )
            .then(
                Commands.literal("import")
                    .then(
                        Commands.argument("code", StringArgumentType.word())
                            .executes { ctx ->
                                importCode(ctx.source, StringArgumentType.getString(ctx, "code"), null)
                            }
                            .then(
                                Commands.argument("name", StringArgumentType.greedyString())
                                    .executes { ctx ->
                                        importCode(
                                            ctx.source,
                                            StringArgumentType.getString(ctx, "code"),
                                            StringArgumentType.getString(ctx, "name")
                                        )
                                    }
                            )
                    )
            )
            .then(
                Commands.literal("export")
                    .then(
                        Commands.argument("query", StringArgumentType.greedyString())
                            .executes { ctx ->
                                exportCode(ctx.source, StringArgumentType.getString(ctx, "query"))
                            }
                    )
            )
            .then(
                Commands.literal("delete")
                    .then(
                        Commands.argument("query", StringArgumentType.greedyString())
                            .executes { ctx ->
                                deleteOwned(ctx.source, StringArgumentType.getString(ctx, "query"))
                            }
                    )
            )

    private fun importCode(source: CommandSourceStack, rawCode: String, nameOverride: String?): Int {
        val player = source.playerOrException
        if (SuitCoreRuntime.isShuttingDown) {
            source.sendFailure(Component.literal("[Suit 청사진] 서버 종료 중에는 가져올 수 없습니다."))
            return 0
        }
        val decoded = runCatching { SuitLoadoutBlueprintCodec.decode(rawCode) }.getOrElse { ex ->
            source.sendFailure(Component.literal("[Suit 청사진] 코드 해석 실패: ${ex.message}"))
            return 0
        }
        val finalName = nameOverride?.trim()?.takeIf { it.isNotEmpty() } ?: decoded.name
        val handle = DatabaseManager.handleOrNull()
        if (handle == null) {
            source.sendFailure(Component.literal("[Suit 청사진] 데이터베이스가 준비되지 않았습니다."))
            return 0
        }

        val server = source.server
        val ownerUuid = player.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val saved = SuitLoadoutBlueprintService(handle).createBlueprint(
                    ownerUuid = ownerUuid,
                    name = finalName,
                    description = decoded.description,
                    recipe = decoded.recipe,
                    isPublic = false
                )
                ServerSessionGuard.runOnValidatedPlayer(server, ownerUuid, player) { livePlayer ->
                    livePlayer.sendSystemMessage(
                        Component.literal("[Suit 청사진] '${saved.name}' 가져오기 완료! 무기고 청사진 창에서 적용할 수 있습니다.")
                            .withStyle(ChatFormatting.GREEN)
                    )
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to import SBP2 blueprint for {}", ownerUuid, ex)
                ServerSessionGuard.runOnValidatedPlayer(server, ownerUuid, player) { livePlayer ->
                    livePlayer.sendSystemMessage(
                        Component.literal("[Suit 청사진] 가져오기 실패: ${ex.message ?: "오류 발생"}")
                            .withStyle(ChatFormatting.RED)
                    )
                }
            }
        }
        return 1
    }

    private fun exportCode(source: CommandSourceStack, query: String): Int {
        val player = source.playerOrException
        val handle = DatabaseManager.handleOrNull()
        if (handle == null) {
            source.sendFailure(Component.literal("[Suit 청사진] 데이터베이스가 준비되지 않았습니다."))
            return 0
        }
        val server = source.server
        val actorUuid = player.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val found = SuitLoadoutBlueprintService(handle).findAccessibleBlueprint(actorUuid, query)
                ServerSessionGuard.runOnValidatedPlayer(server, actorUuid, player) { livePlayer ->
                    if (found == null) {
                        livePlayer.sendSystemMessage(
                            Component.literal("[Suit 청사진] '$query' 청사진을 찾을 수 없습니다.").withStyle(ChatFormatting.RED)
                        )
                    } else {
                        SuitArmoryGui.sendShareCodeMessage(livePlayer, found)
                    }
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to export SBP2 blueprint {} for {}", query, actorUuid, ex)
            }
        }
        return 1
    }

    private fun listOwned(source: CommandSourceStack): Int {
        val player = source.playerOrException
        val handle = DatabaseManager.handleOrNull()
        if (handle == null) {
            source.sendFailure(Component.literal("[Suit 청사진] 데이터베이스가 준비되지 않았습니다."))
            return 0
        }
        val server = source.server
        val ownerUuid = player.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val list = SuitLoadoutBlueprintService(handle).listOwnedBlueprints(ownerUuid, limit = 50)
                ServerSessionGuard.runOnValidatedPlayer(server, ownerUuid, player) { livePlayer ->
                    if (list.isEmpty()) {
                        livePlayer.sendSystemMessage(
                            Component.literal("[Suit 청사진] 저장된 내 청사진이 없습니다.").withStyle(ChatFormatting.GRAY)
                        )
                    } else {
                        livePlayer.sendSystemMessage(
                            Component.literal("=== 내 설계 청사진 (${list.size}/${SuitLoadoutBlueprintService.MAX_BLUEPRINTS_PER_PLAYER}) ===")
                                .withStyle(ChatFormatting.GOLD)
                        )
                        for (bp in list) {
                            val vis = if (bp.isPublic) "공개" else "비공개"
                            livePlayer.sendSystemMessage(
                                Component.literal(" - ${bp.name} [$vis] (${bp.blueprintId.toString().take(8)})")
                                    .withStyle(ChatFormatting.AQUA)
                            )
                        }
                    }
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to list loadout blueprints for {}", ownerUuid, ex)
            }
        }
        return 1
    }

    private fun deleteOwned(source: CommandSourceStack, query: String): Int {
        val player = source.playerOrException
        val handle = DatabaseManager.handleOrNull()
        if (handle == null) {
            source.sendFailure(Component.literal("[Suit 청사진] 데이터베이스가 준비되지 않았습니다."))
            return 0
        }
        val server = source.server
        val ownerUuid = player.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val svc = SuitLoadoutBlueprintService(handle)
                val target = svc.findAccessibleBlueprint(ownerUuid, query)
                val deleted = if (target != null && target.ownerUuid == ownerUuid && !target.isOfficial) {
                    svc.deleteBlueprint(ownerUuid, target.blueprintId)
                } else {
                    false
                }
                ServerSessionGuard.runOnValidatedPlayer(server, ownerUuid, player) { livePlayer ->
                    if (deleted && target != null) {
                        livePlayer.sendSystemMessage(
                            Component.literal("[Suit 청사진] '${target.name}' 청사진을 삭제했습니다.").withStyle(ChatFormatting.YELLOW)
                        )
                    } else {
                        livePlayer.sendSystemMessage(
                            Component.literal("[Suit 청사진] 삭제할 수 있는 본인 소유 청사진 '$query'를 찾지 못했습니다.").withStyle(ChatFormatting.RED)
                        )
                    }
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to delete loadout blueprint {} for {}", query, ownerUuid, ex)
            }
        }
        return 1
    }
}
