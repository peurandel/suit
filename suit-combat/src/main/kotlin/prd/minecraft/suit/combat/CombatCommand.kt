package prd.minecraft.suit.combat

import com.mojang.brigadier.arguments.StringArgumentType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.minecraft.ChatFormatting
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.network.chat.Component
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.command.HelpTier
import prd.minecraft.suit.core.command.HelpTopic
import prd.minecraft.suit.core.command.SuitCommandAuthz
import prd.minecraft.suit.core.command.SuitCommandRegistry
import prd.minecraft.suit.database.DatabaseManager

/**
 * Registers `/ops combat list|info|reload` (`staff_admin`) and `/suitdev combat info` (`staff_owner` + non-PROD) (`ADR-023`).
 */
object CombatCommand {
    fun register() {
        SuitCommandRegistry.registerOpsBranch {
            Commands.literal("combat")
                .requires { SuitCommandAuthz.isAdmin(it) }
                .then(Commands.literal("list").executes { ctx -> listDefinitions(ctx.source) })
                .then(
                    Commands.literal("info")
                        .then(
                            Commands.argument("key", StringArgumentType.word())
                                .executes { ctx -> showInfo(ctx.source, StringArgumentType.getString(ctx, "key")) }
                        )
                )
                .then(Commands.literal("reload").executes { ctx -> reloadDefinitions(ctx.source) })
        }
        SuitCommandRegistry.registerDevBranch {
            Commands.literal("combat")
                .then(Commands.literal("info").executes { ctx -> listDefinitions(ctx.source) })
        }
        SuitCommandRegistry.registerHelpTopic(
            HelpTopic(
                topic = "combat",
                title = "전투/탄도 관리 (/ops combat)",
                summary = "등록된 SF 무기·탄약·부착물 정의를 조회하고 PostgreSQL에서 리로드합니다.",
                examples = listOf(
                    "/ops combat list" to "무기·탄약·부착물 정의 개수 및 키 목록",
                    "/ops combat info " to "특정 무기 또는 탄약 키 상세 조회",
                    "/ops combat reload" to "DB에서 탄도 정의 스냅샷 리로드"
                ),
                tier = HelpTier.ADMIN
            )
        )
    }

    private fun listDefinitions(source: CommandSourceStack): Int {
        val snap = CombatRuntime.definitionRegistry.snapshot()
        source.sendSuccess(
            {
                Component.literal(
                    "[Combat] 무기 ${snap.weaponsByKey.size}종 (${snap.weaponsByKey.keys.joinToString(", ")}) | " +
                        "탄약 ${snap.ammoByKey.size}종 | 부착물 ${snap.attachmentsByKey.size}종"
                ).withStyle(ChatFormatting.AQUA)
            },
            false
        )
        return 1
    }

    private fun showInfo(source: CommandSourceStack, key: String): Int {
        val snap = CombatRuntime.definitionRegistry.snapshot()
        snap.weaponsByKey[key]?.let { w ->
            source.sendSuccess(
                { Component.literal("[Combat Weapon] ${w.displayName} (${w.weaponKey}) | RPM=${w.rpm} | 탄창=${w.magazineCapacity} | 기본탄=${w.defaultAmmoKey}").withStyle(ChatFormatting.AQUA) },
                false
            )
            return 1
        }
        snap.ammoByKey[key]?.let { a ->
            source.sendSuccess(
                { Component.literal("[Combat Ammo] ${a.displayName} (${a.ammoKey}) | 피해=${a.baseDamage} | 탄속=${a.muzzleVelocityBlocksPerTick} bpt | 관통=${a.penetrationPower}").withStyle(ChatFormatting.YELLOW) },
                false
            )
            return 1
        }
        source.sendFailure(Component.literal("[Combat] 알 수 없는 무기/탄약 키입니다: $key"))
        return 0
    }

    private fun reloadDefinitions(source: CommandSourceStack): Int {
        val handle = DatabaseManager.handleOrNull() ?: run {
            source.sendFailure(Component.literal("[Combat] DB가 준비되지 않았습니다."))
            return 0
        }
        val server = source.server
        val caller = source.player
        val callerUuid = caller?.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val snap = CombatRuntime.definitionRegistry.refresh(handle)
                val msg = Component.literal("[Combat] 리로드 완료: 무기 ${snap.weaponsByKey.size}종, 탄약 ${snap.ammoByKey.size}종")
                    .withStyle(ChatFormatting.GREEN)
                if (caller != null && callerUuid != null) {
                    prd.minecraft.suit.thread.ServerSessionGuard.runOnValidatedPlayer(server, callerUuid, caller) { live ->
                        live.sendSystemMessage(msg)
                    }
                } else {
                    server.execute { source.sendSuccess({ msg }, true) }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to reload combat definitions", ex)
                val err = Component.literal("[Combat] 탄도 정의 리로드 중 오류가 발생했습니다.").withStyle(ChatFormatting.RED)
                if (caller != null && callerUuid != null) {
                    prd.minecraft.suit.thread.ServerSessionGuard.runOnValidatedPlayer(server, callerUuid, caller) { live ->
                        live.sendSystemMessage(err)
                    }
                } else {
                    server.execute { source.sendFailure(err) }
                }
            }
        }
        return 1
    }
}
