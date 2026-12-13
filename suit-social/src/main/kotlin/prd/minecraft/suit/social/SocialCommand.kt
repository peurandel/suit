package prd.minecraft.suit.social

import com.mojang.brigadier.CommandDispatcher
import com.mojang.brigadier.arguments.StringArgumentType
import eu.pb4.sgui.api.elements.GuiElementBuilder
import eu.pb4.sgui.api.gui.SimpleGui
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.minecraft.ChatFormatting
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.commands.arguments.EntityArgument
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.inventory.MenuType
import net.minecraft.world.item.Items
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.command.CommandCooldownThrottle
import prd.minecraft.suit.core.command.HelpTopic
import prd.minecraft.suit.core.command.MenuEntry
import prd.minecraft.suit.core.command.SuitCommandRegistry
import prd.minecraft.suit.core.gui.SuitGuiApi
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.thread.ServerSessionGuard
import java.util.UUID

/**
 * Player commands for `:suit-social`: `/guild` (`/g`), `/party` (`/p`), and `/friend` (`/f`) (`ADR-023`).
 * Delegates strictly to [SocialRuntime] / [SocialService] with zero duplicated business logic.
 */
object SocialCommand {
    private val cooldown = CommandCooldownThrottle(1_000L)

    fun register(dispatcher: CommandDispatcher<CommandSourceStack>) {
        // /guild (/g)
        SuitCommandRegistry.registerWithAliases(dispatcher, "guild", listOf("g")) {
            executes { ctx -> openSocialGui(ctx.source.playerOrException); 1 }
            then(Commands.literal("info").executes { ctx -> showGuildInfo(ctx.source.playerOrException) })
            then(
                Commands.literal("create")
                    .then(
                        Commands.argument("name", StringArgumentType.string())
                            .then(
                                Commands.argument("tag", StringArgumentType.word())
                                    .executes { ctx ->
                                        runAsyncSocial(ctx.source.playerOrException) { svc, p ->
                                            svc.createGuild(p, StringArgumentType.getString(ctx, "name"), StringArgumentType.getString(ctx, "tag"))
                                        }
                                    }
                            )
                    )
            )
            then(
                Commands.literal("invite")
                    .then(
                        Commands.argument("target", EntityArgument.player())
                            .executes { ctx ->
                                val actor = ctx.source.playerOrException
                                val target = EntityArgument.getPlayer(ctx, "target")
                                val guildId = SocialRuntime.snapshotCache.snapshot().guildMemberByUser[actor.uuid]?.guildId
                                if (guildId == null) {
                                    ctx.source.sendFailure(Component.literal("[Guild] 소속된 길드가 없습니다."))
                                    return@executes 0
                                }
                                val actorName = actor.scoreboardName
                                val targetUuid = target.uuid
                                val server = ctx.source.server
                                runAsyncSocial(actor, onSuccessServer = {
                                    ServerSessionGuard.runOnValidatedPlayer(server, targetUuid, target) { liveTarget ->
                                        val acceptBtn = Component.literal("[수락]")
                                            .withStyle { s ->
                                                s.withColor(ChatFormatting.GREEN)
                                                    .withBold(true)
                                                    .withClickEvent(net.minecraft.network.chat.ClickEvent.RunCommand("/guild accept $guildId"))
                                            }
                                        liveTarget.sendSystemMessage(
                                            Component.literal("[Guild] ${actorName}님이 길드에 초대했습니다. ")
                                                .withStyle(ChatFormatting.AQUA)
                                                .append(acceptBtn)
                                                .append(Component.literal(" (/guild accept $guildId)").withStyle(ChatFormatting.DARK_GRAY))
                                        )
                                    }
                                }) { svc, p -> svc.inviteToGuild(p, guildId, targetUuid) }
                            }
                    )
            )
            then(
                Commands.literal("accept")
                    .then(
                        Commands.argument("guildUuid", StringArgumentType.string())
                            .executes { ctx ->
                                val gid = runCatching { UUID.fromString(StringArgumentType.getString(ctx, "guildUuid").trim()) }.getOrNull()
                                    ?: return@executes fail(ctx.source, "[Guild] 잘못된 길드 UUID입니다.")
                                runAsyncSocial(ctx.source.playerOrException) { svc, p -> svc.acceptGuildInvite(p, gid) }
                            }
                    )
            )
            then(
                Commands.literal("leave")
                    .executes { ctx -> runAsyncSocial(ctx.source.playerOrException) { svc, p -> svc.leaveGuild(p) } }
            )
            then(
                Commands.literal("disband")
                    .executes { ctx ->
                        val actor = ctx.source.playerOrException
                        val guildId = SocialRuntime.snapshotCache.snapshot().guildMemberByUser[actor.uuid]?.guildId
                            ?: return@executes fail(ctx.source, "[Guild] 소속된 길드가 없습니다.")
                        runAsyncSocial(actor) { svc, p -> svc.disbandGuild(p, guildId) }
                    }
            )
            then(
                Commands.literal("chat")
                    .then(
                        Commands.argument("message", StringArgumentType.greedyString())
                            .executes { ctx ->
                                SocialChatRouter.sendGuildChat(
                                    ctx.source.playerOrException,
                                    StringArgumentType.getString(ctx, "message")
                                )
                            }
                    )
            )
        }

        // /gc <message>
        SuitCommandRegistry.registerWithAliases(dispatcher, "gc", emptyList()) {
            then(
                Commands.argument("message", StringArgumentType.greedyString())
                    .executes { ctx ->
                        SocialChatRouter.sendGuildChat(
                            ctx.source.playerOrException,
                            StringArgumentType.getString(ctx, "message")
                        )
                    }
            )
        }

        // /party (/p)
        SuitCommandRegistry.registerWithAliases(dispatcher, "party", listOf("p")) {
            executes { ctx -> showPartyInfo(ctx.source.playerOrException) }
            then(Commands.literal("info").executes { ctx -> showPartyInfo(ctx.source.playerOrException) })
            then(
                Commands.literal("create")
                    .executes { ctx -> replyParty(ctx.source, SocialRuntime.partyManager.createParty(ctx.source.playerOrException.uuid)) }
            )
            then(
                Commands.literal("invite")
                    .then(
                        Commands.argument("target", EntityArgument.player())
                            .executes { ctx ->
                                val actor = ctx.source.playerOrException
                                if (cooldown.tryAcquire(actor.uuid) > 0L) {
                                    actor.sendSystemMessage(Component.literal("[Party] 잠시 후 다시 시도하세요.").withStyle(ChatFormatting.YELLOW))
                                    return@executes 0
                                }
                                val target = EntityArgument.getPlayer(ctx, "target")
                                val res = SocialRuntime.partyManager.invite(actor.uuid, target.uuid)
                                if (res.success) {
                                    val pid = SocialRuntime.partyManager.partyOf(actor.uuid)?.partyId
                                    val acceptBtn = Component.literal("[수락]")
                                        .withStyle { s ->
                                            s.withColor(ChatFormatting.GREEN)
                                                .withBold(true)
                                                .withClickEvent(net.minecraft.network.chat.ClickEvent.RunCommand("/party accept $pid"))
                                        }
                                    target.sendSystemMessage(
                                        Component.literal("[Party] ${actor.scoreboardName}님이 파티에 초대했습니다. ")
                                            .withStyle(ChatFormatting.AQUA)
                                            .append(acceptBtn)
                                            .append(Component.literal(" (/party accept $pid)").withStyle(ChatFormatting.DARK_GRAY))
                                    )
                                }
                                replyParty(ctx.source, res)
                            }
                    )
            )
            then(
                Commands.literal("accept")
                    .then(
                        Commands.argument("partyUuid", StringArgumentType.string())
                            .executes { ctx ->
                                val pid = runCatching { UUID.fromString(StringArgumentType.getString(ctx, "partyUuid").trim()) }.getOrNull()
                                    ?: return@executes fail(ctx.source, "[Party] 잘못된 파티 UUID입니다.")
                                replyParty(ctx.source, SocialRuntime.partyManager.acceptInvite(ctx.source.playerOrException.uuid, pid))
                            }
                    )
            )
            then(
                Commands.literal("leave")
                    .executes { ctx -> replyParty(ctx.source, SocialRuntime.partyManager.leaveParty(ctx.source.playerOrException.uuid)) }
            )
            then(
                Commands.literal("disband")
                    .executes { ctx -> replyParty(ctx.source, SocialRuntime.partyManager.disbandParty(ctx.source.playerOrException.uuid)) }
            )
            then(
                Commands.literal("chat")
                    .then(
                        Commands.argument("message", StringArgumentType.greedyString())
                            .executes { ctx ->
                                SocialChatRouter.sendPartyChat(
                                    ctx.source.playerOrException,
                                    StringArgumentType.getString(ctx, "message")
                                )
                            }
                    )
            )
        }

        // /pc <message>
        SuitCommandRegistry.registerWithAliases(dispatcher, "pc", emptyList()) {
            then(
                Commands.argument("message", StringArgumentType.greedyString())
                    .executes { ctx ->
                        SocialChatRouter.sendPartyChat(
                            ctx.source.playerOrException,
                            StringArgumentType.getString(ctx, "message")
                        )
                    }
            )
        }

        // /friend (/f)
        SuitCommandRegistry.registerWithAliases(dispatcher, "friend", listOf("f")) {
            executes { ctx -> showFriendInfo(ctx.source.playerOrException) }
            then(
                Commands.literal("add")
                    .then(
                        Commands.argument("target", EntityArgument.player())
                            .executes { ctx ->
                                val target = EntityArgument.getPlayer(ctx, "target")
                                runAsyncSocial(ctx.source.playerOrException) { svc, p -> svc.sendFriendRequest(p, target.uuid) }
                            }
                    )
            )
            then(
                Commands.literal("accept")
                    .then(
                        Commands.argument("target", StringArgumentType.word())
                            .executes { ctx ->
                                val targetUuid = resolveOnlineOrUuid(ctx.source, StringArgumentType.getString(ctx, "target"))
                                    ?: return@executes fail(ctx.source, "[Friend] 대상을 찾을 수 없습니다 (온라인 닉네임 또는 UUID).")
                                runAsyncSocial(ctx.source.playerOrException) { svc, p -> svc.acceptFriendRequest(p, targetUuid) }
                            }
                    )
            )
            then(
                Commands.literal("remove")
                    .then(
                        Commands.argument("target", StringArgumentType.word())
                            .executes { ctx ->
                                val targetUuid = resolveOnlineOrUuid(ctx.source, StringArgumentType.getString(ctx, "target"))
                                    ?: return@executes fail(ctx.source, "[Friend] 대상을 찾을 수 없습니다 (온라인 닉네임 또는 UUID).")
                                runAsyncSocial(ctx.source.playerOrException) { svc, p -> svc.removeFriend(p, targetUuid) }
                            }
                    )
            )
        }

        SuitCommandRegistry.registerMenuEntry(
            MenuEntry(
                id = "social",
                label = "길드 · 파티 · 친구 (/guild)",
                description = "소속 길드 · 파티 · IFF 아군 관계",
                icon = { Items.PLAYER_HEAD },
                order = 40,
                onClick = { p -> openSocialGui(p) }
            )
        )
        SuitCommandRegistry.registerHelpTopic(
            HelpTopic(
                topic = "social",
                title = "소셜 (/guild, /party, /friend)",
                summary = "길드(`/g`, `/gc`), 파티(`/p`, `/pc`), 친구(`/f`) 관리입니다. (IFF 아군 보호는 파티·길드·동맹·용병에 적용)",
                examples = listOf(
                    "/guild" to "소셜 요약 GUI 열기 (별칭: /g)",
                    "/guild create " to "길드 창설: /guild create \"이름\" TAG",
                    "/gc " to "길드 채팅 (/guild chat <메시지>)",
                    "/party create" to "파티 생성 (별칭: /p)",
                    "/pc " to "파티 채팅 (/party chat <메시지>)",
                    "/party invite " to "파티 초대",
                    "/friend add " to "친구 요청 (별칭: /f)"
                )
            )
        )
    }

    private fun openSocialGui(player: ServerPlayer) {
        SuitGuiApi.prepareGuiOpen(player, "suit_social_overview")
        val member = SocialRuntime.snapshotCache.snapshot().guildMemberByUser[player.uuid]
        val party = SocialRuntime.partyManager.partyOf(player.uuid)
        val gui = object : SimpleGui(MenuType.GENERIC_9x3, player, false) {
            init {
                title = Component.literal("소셜 요약 (/guild · /party · /friend)")
                setSlot(
                    11,
                    GuiElementBuilder(Items.SHIELD)
                        .setName(Component.literal(if (member != null) "소속 길드: ${member.guildId.toString().take(8)}" else "길드 미소속").withStyle(ChatFormatting.AQUA))
                        .addLoreLine(Component.literal(if (member != null) (if (member.isLeader) "직책: 길드장" else "직책: 길드원") else "/guild create \"이름\" TAG").withStyle(ChatFormatting.GRAY))
                        .setCallback(Runnable { close(); showGuildInfo(player) })
                        .build()
                )
                setSlot(
                    13,
                    GuiElementBuilder(Items.CAMPFIRE)
                        .setName(Component.literal(if (party != null) "파티: ${party.members.size}명" else "파티 미참여").withStyle(ChatFormatting.GREEN))
                        .addLoreLine(Component.literal("클릭: 파티 상태 출력 (/party)").withStyle(ChatFormatting.GRAY))
                        .setCallback(Runnable { close(); showPartyInfo(player) })
                        .build()
                )
                setSlot(
                    15,
                    GuiElementBuilder(Items.SUNFLOWER)
                        .setName(Component.literal("친구 목록 (/friend)").withStyle(ChatFormatting.YELLOW))
                        .addLoreLine(Component.literal("FRIEND는 IFF 오사 차단을 우회하지 않습니다.").withStyle(ChatFormatting.GRAY))
                        .setCallback(Runnable { close(); showFriendInfo(player) })
                        .build()
                )
            }
        }
        gui.open()
    }

    private fun showGuildInfo(player: ServerPlayer): Int {
        val m = SocialRuntime.snapshotCache.snapshot().guildMemberByUser[player.uuid]
        if (m == null) {
            player.sendSystemMessage(Component.literal("[Guild] 소속 길드가 없습니다. `/guild create \"이름\" TAG`로 창설할 수 있습니다.").withStyle(ChatFormatting.YELLOW))
        } else {
            val role = if (m.isLeader) "길드장" else "길드원"
            player.sendSystemMessage(Component.literal("[Guild] ID=${m.guildId} | $role").withStyle(ChatFormatting.AQUA))
        }
        return 1
    }

    private fun showPartyInfo(player: ServerPlayer): Int {
        val party = SocialRuntime.partyManager.partyOf(player.uuid)
        if (party == null) {
            player.sendSystemMessage(Component.literal("[Party] 참여 중인 파티가 없습니다. (`/party create`)").withStyle(ChatFormatting.YELLOW))
        } else {
            player.sendSystemMessage(
                Component.literal("[Party] ID=${party.partyId.toString().take(8)} | 인원 ${party.members.size}명 | FF=${if (party.friendlyFireAllowed) "ON" else "OFF"}")
                    .withStyle(ChatFormatting.GREEN)
            )
        }
        return 1
    }

    private fun showFriendInfo(player: ServerPlayer): Int {
        player.sendSystemMessage(Component.literal("[Friend] `/friend add <플레이어>` 또는 `/friend accept|remove <플레이어|UUID>`로 친구 관계를 관리하세요.").withStyle(ChatFormatting.AQUA))
        return 1
    }

    private fun resolveOnlineOrUuid(source: CommandSourceStack, raw: String): UUID? {
        val trimmed = raw.trim()
        return source.server.playerList.getPlayerByName(trimmed)?.uuid
            ?: runCatching { UUID.fromString(trimmed) }.getOrNull()
    }

    private fun <T> replyParty(source: CommandSourceStack, res: SocialActionResult<T>): Int {
        if (res.success) {
            source.sendSuccess({ Component.literal("[Party] ${res.message}").withStyle(ChatFormatting.GREEN) }, false)
            return 1
        }
        source.sendFailure(Component.literal("[Party] ${res.message}"))
        return 0
    }

    private fun fail(source: CommandSourceStack, msg: String): Int {
        source.sendFailure(Component.literal(msg))
        return 0
    }

    private fun <T> runAsyncSocial(
        player: ServerPlayer,
        onSuccessServer: (() -> Unit)? = null,
        block: suspend (SocialService, UUID) -> SocialActionResult<T>
    ): Int {
        val wait = cooldown.tryAcquire(player.uuid)
        if (wait > 0L) {
            player.sendSystemMessage(Component.literal("[Social] 잠시 후 다시 시도하세요.").withStyle(ChatFormatting.YELLOW))
            return 0
        }
        val handle = DatabaseManager.handleOrNull() ?: run {
            player.sendSystemMessage(Component.literal("[Social] DB가 준비되지 않았습니다.").withStyle(ChatFormatting.RED))
            return 0
        }
        val server = player.level().server
        val uuid = player.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val res = block(SocialRuntime.createService(handle), uuid)
                if (res.success && onSuccessServer != null) {
                    onSuccessServer()
                }
                ServerSessionGuard.runOnValidatedPlayer(server, uuid, player) { live ->
                    live.sendSystemMessage(
                        Component.literal("[Social] ${res.message}")
                            .withStyle(if (res.success) ChatFormatting.GREEN else ChatFormatting.RED)
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Social command failed for {}", uuid, ex)
                ServerSessionGuard.runOnValidatedPlayer(server, uuid, player) { live ->
                    live.sendSystemMessage(Component.literal("[Social] 처리 중 오류가 발생했습니다.").withStyle(ChatFormatting.RED))
                }
            }
        }
        return 1
    }
}
