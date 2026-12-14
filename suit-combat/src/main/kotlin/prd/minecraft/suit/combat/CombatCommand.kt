package prd.minecraft.suit.combat

import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.minecraft.ChatFormatting
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.item.ItemEntity
import net.minecraft.world.item.ItemStack
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.command.HelpTier
import prd.minecraft.suit.core.command.HelpTopic
import prd.minecraft.suit.core.command.SuitCommandAuthz
import prd.minecraft.suit.core.command.SuitCommandRegistry
import prd.minecraft.suit.core.inventory.InventoryDelivery
import prd.minecraft.suit.database.DatabaseManager

/**
 * Registers `/ops combat list|info|reload|give` (`staff_admin`) and `/suitdev combat info` (`staff_owner` + non-PROD) (`ADR-023`, `ADR-028`).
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
                                .suggests { _, builder ->
                                    val snap = CombatRuntime.definitionRegistry.snapshot()
                                    SuitCommandAuthz.suggestMatches(builder, snap.weaponsByKey.keys + snap.ammoByKey.keys)
                                }
                                .executes { ctx -> showInfo(ctx.source, StringArgumentType.getString(ctx, "key")) }
                        )
                )
                .then(Commands.literal("reload").executes { ctx -> reloadDefinitions(ctx.source) })
                .then(
                    Commands.literal("give")
                        .then(
                            Commands.literal("weapon")
                                .then(
                                    Commands.argument("weaponKey", StringArgumentType.word())
                                        .suggests { _, builder ->
                                            SuitCommandAuthz.suggestMatches(builder, CombatRuntime.definitionRegistry.snapshot().weaponsByKey.keys)
                                        }
                                        .executes { ctx ->
                                            giveWeapon(ctx.source, StringArgumentType.getString(ctx, "weaponKey"), null)
                                        }
                                        .then(
                                            Commands.argument("player", StringArgumentType.word())
                                                .suggests { ctx, builder ->
                                                    SuitCommandAuthz.suggestMatches(builder, ctx.source.server.playerList.players.map { it.name.string })
                                                }
                                                .executes { ctx ->
                                                    giveWeapon(
                                                        ctx.source,
                                                        StringArgumentType.getString(ctx, "weaponKey"),
                                                        StringArgumentType.getString(ctx, "player")
                                                    )
                                                }
                                        )
                                )
                        )
                        .then(
                            Commands.literal("ammo")
                                .then(
                                    Commands.argument("ammoKey", StringArgumentType.word())
                                        .suggests { _, builder ->
                                            SuitCommandAuthz.suggestMatches(builder, CombatRuntime.definitionRegistry.snapshot().ammoByKey.keys)
                                        }
                                        .executes { ctx ->
                                            giveAmmo(ctx.source, StringArgumentType.getString(ctx, "ammoKey"), null, 32)
                                        }
                                        .then(
                                            Commands.argument("player", StringArgumentType.word())
                                                .suggests { ctx, builder ->
                                                    SuitCommandAuthz.suggestMatches(builder, ctx.source.server.playerList.players.map { it.name.string })
                                                }
                                                .executes { ctx ->
                                                    giveAmmo(
                                                        ctx.source,
                                                        StringArgumentType.getString(ctx, "ammoKey"),
                                                        StringArgumentType.getString(ctx, "player"),
                                                        32
                                                    )
                                                }
                                                .then(
                                                    Commands.argument("qty", IntegerArgumentType.integer(1, 512))
                                                        .executes { ctx ->
                                                            giveAmmo(
                                                                ctx.source,
                                                                StringArgumentType.getString(ctx, "ammoKey"),
                                                                StringArgumentType.getString(ctx, "player"),
                                                                IntegerArgumentType.getInteger(ctx, "qty")
                                                            )
                                                        }
                                                )
                                        )
                                )
                        )
                )
        }
        SuitCommandRegistry.registerDevBranch {
            Commands.literal("combat")
                .then(Commands.literal("info").executes { ctx -> listDefinitions(ctx.source) })
        }
        SuitCommandRegistry.registerHelpTopic(
            HelpTopic(
                topic = "combat",
                title = "전투/탄도 관리 (/ops combat)",
                summary = "등록된 SF 무기·탄약·부착물 정의를 조회·리로드하고 테스트/보상 지급을 수행합니다.",
                examples = listOf(
                    "/ops combat list" to "무기·탄약·부착물 정의 개수 및 키 목록",
                    "/ops combat info " to "특정 무기 또는 탄약 키 상세 조회",
                    "/ops combat give weapon " to "SF 무기 1정 지급",
                    "/ops combat give ammo " to "SF 탄약 지급",
                    "/ops combat reload" to "DB에서 탄도 정의 스냅샷 리로드"
                ),
                tier = HelpTier.ADMIN
            )
        )
    }

    private fun resolveOnlineTarget(source: CommandSourceStack, rawPlayer: String?): ServerPlayer? {
        if (rawPlayer.isNullOrBlank()) return source.player
        val uuid = SuitCommandAuthz.resolvePlayerUuid(source, rawPlayer) ?: return null
        return source.server.playerList.getPlayer(uuid)
    }

    private fun deliverAdminStack(player: ServerPlayer, stack: ItemStack) {
        val res = InventoryDelivery.insertUpTo(player.inventory, stack, stack.count)
        if (res.remainder > 0) {
            val drop = ItemEntity(player.level(), player.x, player.y + 0.5, player.z, stack.copyWithCount(res.remainder))
            drop.setDefaultPickUpDelay()
            player.level().addFreshEntity(drop)
        }
    }

    private fun giveWeapon(source: CommandSourceStack, weaponKey: String, rawPlayer: String?): Int {
        val def = CombatRuntime.definitionRegistry.weapon(weaponKey) ?: run {
            source.sendFailure(Component.literal("[Combat] 알 수 없는 무기 키입니다: $weaponKey"))
            return 0
        }
        val target = resolveOnlineTarget(source, rawPlayer) ?: run {
            source.sendFailure(Component.literal("[Combat] 온라인 대상 플레이어를 찾을 수 없습니다."))
            return 0
        }
        deliverAdminStack(target, SfWeaponItem.createStack(def.weaponKey))
        source.sendSuccess(
            { Component.literal("[Ops Combat] ${target.name.string}에게 '${def.displayName}' 지급 완료").withStyle(ChatFormatting.GREEN) },
            true
        )
        return 1
    }

    private fun giveAmmo(source: CommandSourceStack, ammoKey: String, rawPlayer: String?, qty: Int): Int {
        val def = CombatRuntime.definitionRegistry.ammo(ammoKey) ?: run {
            source.sendFailure(Component.literal("[Combat] 알 수 없는 탄약 키입니다: $ammoKey"))
            return 0
        }
        val target = resolveOnlineTarget(source, rawPlayer) ?: run {
            source.sendFailure(Component.literal("[Combat] 온라인 대상 플레이어를 찾을 수 없습니다."))
            return 0
        }
        var remaining = qty.coerceIn(1, 512)
        while (remaining > 0) {
            val chunk = minOf(remaining, SfAmmoItem.MAX_STACK)
            deliverAdminStack(target, SfAmmoItem.createStack(def.ammoKey, chunk))
            remaining -= chunk
        }
        source.sendSuccess(
            { Component.literal("[Ops Combat] ${target.name.string}에게 '${def.displayName}' x$qty 지급 완료").withStyle(ChatFormatting.GREEN) },
            true
        )
        return 1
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
