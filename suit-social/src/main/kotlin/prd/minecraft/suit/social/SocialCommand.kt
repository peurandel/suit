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
import net.minecraft.commands.SharedSuggestionProvider
import net.minecraft.commands.arguments.EntityArgument
import net.minecraft.network.chat.ClickEvent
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
import prd.minecraft.suit.core.gui.SuitGuiLayout
import prd.minecraft.suit.core.gui.SuitUiSounds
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
            then(
                Commands.literal("help").executes { ctx ->
                    SuitCommandRegistry.showHelpTopic(ctx.source, "social")
                    1
                }
            )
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
                                val snap = SocialRuntime.snapshotCache.snapshot()
                                val guildId = snap.guildMemberByUser[actor.uuid]?.guildId
                                if (guildId == null) {
                                    ctx.source.sendFailure(Component.literal("[길드] 소속된 길드가 없습니다."))
                                    return@executes 0
                                }
                                val guildLabel = snap.guildInfoById[guildId]?.let { "${it.name} [${it.tag}]" } ?: "길드"
                                val actorName = actor.scoreboardName
                                val targetUuid = target.uuid
                                val server = ctx.source.server
                                runAsyncSocial(actor, onSuccessServer = {
                                    ServerSessionGuard.runOnValidatedPlayer(server, targetUuid, target) { liveTarget ->
                                        val acceptBtn = Component.literal("[수락]")
                                            .withStyle { s ->
                                                s.withColor(ChatFormatting.GREEN)
                                                    .withBold(true)
                                                    .withClickEvent(ClickEvent.RunCommand("/guild accept $guildId"))
                                            }
                                        liveTarget.sendSystemMessage(
                                            Component.literal("[길드] ${actorName}님이 '$guildLabel'에 초대했습니다. ")
                                                .withStyle(ChatFormatting.AQUA)
                                                .append(acceptBtn)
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
                                    ?: return@executes fail(ctx.source, "[길드] 올바르지 않은 초대 코드입니다.")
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
                            ?: return@executes fail(ctx.source, "[길드] 소속된 길드가 없습니다.")
                        runAsyncSocial(actor) { svc, p -> svc.disbandGuild(p, guildId) }
                    }
            )
            then(
                Commands.literal("chat")
                    .executes { ctx ->
                        ctx.source.sendSuccess({ Component.literal("[길드] 사용법: /gc <메시지> (또는 /guild chat <메시지>)").withStyle(ChatFormatting.YELLOW) }, false)
                        1
                    }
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
            executes { ctx ->
                ctx.source.sendSuccess({ Component.literal("[길드] 사용법: /gc <메시지> (또는 /guild chat <메시지>)").withStyle(ChatFormatting.YELLOW) }, false)
                1
            }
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
            then(
                Commands.literal("help").executes { ctx ->
                    SuitCommandRegistry.showHelpTopic(ctx.source, "social")
                    1
                }
            )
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
                                    actor.sendSystemMessage(Component.literal("[파티] 잠시 후 다시 시도하세요.").withStyle(ChatFormatting.YELLOW))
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
                                                .withClickEvent(ClickEvent.RunCommand("/party accept $pid"))
                                        }
                                    target.sendSystemMessage(
                                        Component.literal("[파티] ${actor.scoreboardName}님이 파티에 초대했습니다. ")
                                            .withStyle(ChatFormatting.AQUA)
                                            .append(acceptBtn)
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
                                    ?: return@executes fail(ctx.source, "[파티] 올바르지 않은 초대 코드입니다.")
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
                    .executes { ctx ->
                        ctx.source.sendSuccess({ Component.literal("[파티] 사용법: /pc <메시지> (또는 /party chat <메시지>)").withStyle(ChatFormatting.YELLOW) }, false)
                        1
                    }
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
            executes { ctx ->
                ctx.source.sendSuccess({ Component.literal("[파티] 사용법: /pc <메시지> (또는 /party chat <메시지>)").withStyle(ChatFormatting.YELLOW) }, false)
                1
            }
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
                Commands.literal("help").executes { ctx ->
                    SuitCommandRegistry.showHelpTopic(ctx.source, "social")
                    1
                }
            )
            then(
                Commands.literal("add")
                    .then(
                        Commands.argument("target", EntityArgument.player())
                            .executes { ctx ->
                                val actor = ctx.source.playerOrException
                                val actorName = actor.scoreboardName
                                val actorUuid = actor.uuid
                                val target = EntityArgument.getPlayer(ctx, "target")
                                val targetUuid = target.uuid
                                val server = ctx.source.server
                                runAsyncSocial(actor, onSuccessWithData = { status ->
                                    ServerSessionGuard.runOnValidatedPlayer(server, targetUuid, target) { liveTarget ->
                                        if (status == FriendStatus.ACCEPTED) {
                                            liveTarget.sendSystemMessage(
                                                Component.literal("[친구] ${actorName}님이 친구 요청을 수락해 친구가 되었습니다!")
                                                    .withStyle(ChatFormatting.GREEN)
                                            )
                                        } else {
                                            val acceptBtn = Component.literal("[수락]")
                                                .withStyle { s ->
                                                    s.withColor(ChatFormatting.GREEN)
                                                        .withBold(true)
                                                        .withClickEvent(ClickEvent.RunCommand("/friend accept $actorUuid"))
                                                }
                                            val declineBtn = Component.literal("[거절]")
                                                .withStyle { s ->
                                                    s.withColor(ChatFormatting.RED)
                                                        .withBold(true)
                                                        .withClickEvent(ClickEvent.RunCommand("/friend decline $actorUuid"))
                                                }
                                            liveTarget.sendSystemMessage(
                                                Component.literal("[친구] ${actorName}님이 친구 요청을 보냈습니다. ")
                                                    .withStyle(ChatFormatting.AQUA)
                                                    .append(acceptBtn)
                                                    .append(Component.literal(" "))
                                                    .append(declineBtn)
                                            )
                                        }
                                    }
                                }) { svc, p -> svc.sendFriendRequest(p, targetUuid) }
                            }
                    )
            )
            then(
                Commands.literal("accept")
                    .then(
                        Commands.argument("target", StringArgumentType.word())
                            .suggests { ctx, b ->
                                SharedSuggestionProvider.suggest(
                                    ctx.source.server.playerList.players.map { it.scoreboardName },
                                    b
                                )
                            }
                            .executes { ctx ->
                                val targetUuid = resolveOnlineOrUuid(ctx.source, StringArgumentType.getString(ctx, "target"))
                                    ?: return@executes fail(ctx.source, "[친구] 대상을 찾을 수 없습니다.")
                                runAsyncSocial(ctx.source.playerOrException) { svc, p -> svc.acceptFriendRequest(p, targetUuid) }
                            }
                    )
            )
            then(
                Commands.literal("decline")
                    .then(
                        Commands.argument("target", StringArgumentType.word())
                            .suggests { ctx, b ->
                                SharedSuggestionProvider.suggest(
                                    ctx.source.server.playerList.players.map { it.scoreboardName },
                                    b
                                )
                            }
                            .executes { ctx ->
                                val targetUuid = resolveOnlineOrUuid(ctx.source, StringArgumentType.getString(ctx, "target"))
                                    ?: return@executes fail(ctx.source, "[친구] 대상을 찾을 수 없습니다.")
                                runAsyncSocial(ctx.source.playerOrException) { svc, p -> svc.declineFriendRequest(p, targetUuid) }
                            }
                    )
            )
            then(
                Commands.literal("remove")
                    .then(
                        Commands.argument("target", StringArgumentType.word())
                            .suggests { ctx, b ->
                                SharedSuggestionProvider.suggest(
                                    ctx.source.server.playerList.players.map { it.scoreboardName },
                                    b
                                )
                            }
                            .executes { ctx ->
                                val targetUuid = resolveOnlineOrUuid(ctx.source, StringArgumentType.getString(ctx, "target"))
                                    ?: return@executes fail(ctx.source, "[친구] 대상을 찾을 수 없습니다.")
                                runAsyncSocial(ctx.source.playerOrException) { svc, p -> svc.removeFriend(p, targetUuid) }
                            }
                    )
            )
            then(
                Commands.literal("block")
                    .then(
                        Commands.argument("target", StringArgumentType.word())
                            .suggests { ctx, b ->
                                val selfUuid = ctx.source.player?.uuid
                                SharedSuggestionProvider.suggest(
                                    ctx.source.server.playerList.players
                                        .filter { it.uuid != selfUuid }
                                        .map { it.scoreboardName },
                                    b
                                )
                            }
                            .executes { ctx ->
                                val actor = ctx.source.playerOrException
                                val targetUuid = resolveOnlineOrUuid(ctx.source, StringArgumentType.getString(ctx, "target"))
                                    ?: return@executes fail(ctx.source, "[차단] 대상을 찾을 수 없습니다.")
                                runAsyncSocial(actor) { svc, p -> svc.blockPlayer(p, targetUuid) }
                            }
                    )
            )
            then(
                Commands.literal("unblock")
                    .then(
                        Commands.argument("target", StringArgumentType.word())
                            .suggests { ctx, b ->
                                val selfUuid = ctx.source.player?.uuid
                                val blockedIds = if (selfUuid != null) {
                                    SocialRuntime.snapshotCache.snapshot().blocksByBlocker[selfUuid].orEmpty()
                                } else emptySet()
                                val server = ctx.source.server
                                val candidates = buildList {
                                    for (id in blockedIds) {
                                        val online = server.playerList.getPlayer(id)
                                        if (online != null) add(online.scoreboardName)
                                        add(id.toString())
                                    }
                                    for (p in server.playerList.players) {
                                        if (p.uuid != selfUuid) add(p.scoreboardName)
                                    }
                                }.distinct()
                                SharedSuggestionProvider.suggest(candidates, b)
                            }
                            .executes { ctx ->
                                val actor = ctx.source.playerOrException
                                val targetUuid = resolveOnlineOrUuid(ctx.source, StringArgumentType.getString(ctx, "target"))
                                    ?: return@executes fail(ctx.source, "[차단] 대상을 찾을 수 없습니다.")
                                runAsyncSocial(actor) { svc, p -> svc.unblockPlayer(p, targetUuid) }
                            }
                    )
            )
            then(
                Commands.literal("blocklist")
                    .executes { ctx -> showBlockList(ctx.source.playerOrException) }
            )
        }

        SuitCommandRegistry.registerMenuEntry(
            MenuEntry(
                id = "social",
                label = "길드 · 파티 · 친구 (/guild)",
                description = "소속 길드 · 파티 · 아군 관계",
                icon = { Items.PLAYER_HEAD },
                order = 40,
                onClick = { p -> openSocialGui(p) }
            )
        )
        SuitCommandRegistry.registerHelpTopic(
            HelpTopic(
                topic = "social",
                title = "소셜 (/guild, /party, /friend)",
                summary = "길드(/g, /gc), 파티(/p, /pc), 친구·차단(/f)을 관리합니다. 아군 보호는 파티·길드·동맹·용병에 적용됩니다.",
                examples = listOf(
                    "/guild" to "소셜 요약 창 열기 (별칭: /g)",
                    "/guild create " to "길드 창설: /guild create \"이름\" 태그",
                    "/gc " to "길드 채팅 (/guild chat <메시지>)",
                    "/party create" to "파티 생성 (별칭: /p)",
                    "/pc " to "파티 채팅 (/party chat <메시지>)",
                    "/party invite " to "파티 초대",
                    "/friend" to "친구 목록 및 대기 요청 확인 (별칭: /f)",
                    "/friend add " to "친구 요청 보내기",
                    "/friend block " to "플레이어 차단 (길드·파티·귓속말 차단)",
                    "/friend blocklist" to "차단 목록 확인 및 해제 (/friend unblock <대상>)"
                )
            )
        )
    }

    private fun openSocialGui(player: ServerPlayer) {
        SuitGuiApi.prepareGuiOpen(player, "suit_social_overview")
        val snap = SocialRuntime.snapshotCache.snapshot()
        val member = snap.guildMemberByUser[player.uuid]
        val guildInfo = member?.let { snap.guildInfoById[it.guildId] }
        val party = SocialRuntime.partyManager.partyOf(player.uuid)
        val gui = object : SimpleGui(MenuType.GENERIC_9x3, player, false) {
            init {
                setLockPlayerInventory(true)
                title = Component.literal("소셜 요약 (/guild · /party · /friend)")
                setSlot(
                    11,
                    GuiElementBuilder(Items.SHIELD)
                        .setName(
                            Component.literal(
                                if (member != null) {
                                    "소속 길드: ${guildInfo?.let { "${it.name} [${it.tag}]" } ?: "길드"}"
                                } else {
                                    "길드 미소속"
                                }
                            ).withStyle(ChatFormatting.AQUA)
                        )
                        .addLoreLine(
                            Component.literal(
                                if (member != null) {
                                    if (member.isLeader) "직책: 길드장" else "직책: 길드원"
                                } else {
                                    "/guild create \"이름\" 태그 로 창설"
                                }
                            ).withStyle(ChatFormatting.GRAY)
                        )
                        .setCallback(Runnable {
                            SuitUiSounds.playClick(player)
                            close()
                            showGuildInfo(player)
                        })
                        .build()
                )
                setSlot(
                    13,
                    GuiElementBuilder(Items.CAMPFIRE)
                        .setName(Component.literal(if (party != null) "파티: ${party.members.size}명" else "파티 미참여").withStyle(ChatFormatting.GREEN))
                        .addLoreLine(Component.literal("클릭 시 파티 상태를 채팅에 표시합니다.").withStyle(ChatFormatting.GRAY))
                        .setCallback(Runnable {
                            SuitUiSounds.playClick(player)
                            close()
                            showPartyInfo(player)
                        })
                        .build()
                )
                setSlot(
                    15,
                    GuiElementBuilder(Items.SUNFLOWER)
                        .setName(Component.literal("친구 목록 (/friend)").withStyle(ChatFormatting.YELLOW))
                        .addLoreLine(Component.literal("친구는 파티/길드 아군 보호 대상에서 제외됩니다.").withStyle(ChatFormatting.GRAY))
                        .setCallback(Runnable {
                            SuitUiSounds.playClick(player)
                            close()
                            showFriendInfo(player)
                        })
                        .build()
                )
                SuitGuiLayout.renderBottomBar(
                    gui = this,
                    onClose = {
                        SuitUiSounds.playClick(player)
                        close()
                    }
                )
            }
        }
        gui.open()
    }

    private fun showGuildInfo(player: ServerPlayer): Int {
        val snap = SocialRuntime.snapshotCache.snapshot()
        val m = snap.guildMemberByUser[player.uuid]
        if (m == null) {
            player.sendSystemMessage(Component.literal("[길드] 소속된 길드가 없습니다. /guild create \"이름\" 태그 로 창설할 수 있습니다.").withStyle(ChatFormatting.YELLOW))
        } else {
            val gInfo = snap.guildInfoById[m.guildId]
            val role = if (m.isLeader) "길드장" else "길드원"
            val label = gInfo?.let { "${it.name} [${it.tag}]" } ?: "길드"
            player.sendSystemMessage(Component.literal("[길드] $label | 직책: $role").withStyle(ChatFormatting.AQUA))
        }
        return 1
    }

    private fun showPartyInfo(player: ServerPlayer): Int {
        val party = SocialRuntime.partyManager.partyOf(player.uuid)
        if (party == null) {
            player.sendSystemMessage(Component.literal("[파티] 참여 중인 파티가 없습니다. /party create 로 생성할 수 있습니다.").withStyle(ChatFormatting.YELLOW))
        } else {
            player.sendSystemMessage(
                Component.literal("[파티] 현재 인원 ${party.members.size}명 | 아군 피해: ${if (party.friendlyFireAllowed) "허용" else "차단"}")
                    .withStyle(ChatFormatting.GREEN)
            )
        }
        return 1
    }

    private fun showFriendInfo(player: ServerPlayer): Int {
        val handle = DatabaseManager.handleOrNull() ?: run {
            player.sendSystemMessage(Component.literal("[친구] 시스템이 아직 초기화되지 않았습니다.").withStyle(ChatFormatting.RED))
            return 0
        }
        val wait = cooldown.tryAcquire(player.uuid)
        if (wait > 0L) {
            player.sendSystemMessage(Component.literal("[친구] 잠시 후 다시 시도하세요.").withStyle(ChatFormatting.YELLOW))
            return 0
        }
        val server = player.level().server
        val uuid = player.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val overview = SocialRuntime.createService(handle).listFriendOverview(uuid)
                ServerSessionGuard.runOnValidatedPlayer(server, uuid, player) { live ->
                    fun displayName(entry: FriendOverviewEntry): String =
                        server.playerList.getPlayer(entry.peerUuid)?.scoreboardName
                            ?: entry.peerName
                            ?: "모험가"

                    live.sendSystemMessage(
                        Component.literal("=== [친구 목록] (${overview.accepted.size}명) ===").withStyle(ChatFormatting.AQUA)
                    )
                    if (overview.accepted.isEmpty()) {
                        live.sendSystemMessage(
                            Component.literal(" - 등록된 친구가 없습니다. /friend add <닉네임> 으로 요청할 수 있습니다.").withStyle(ChatFormatting.GRAY)
                        )
                    } else {
                        for (f in overview.accepted.take(20)) {
                            val online = server.playerList.getPlayer(f.peerUuid) != null
                            val statusTag = if (online) "온라인" else "오프라인"
                            live.sendSystemMessage(
                                Component.literal(" - ${displayName(f)} ($statusTag)")
                                    .withStyle(if (online) ChatFormatting.GREEN else ChatFormatting.GRAY)
                            )
                        }
                    }
                    if (overview.incomingPending.isNotEmpty()) {
                        live.sendSystemMessage(
                            Component.literal(" - 받은 친구 요청 (${overview.incomingPending.size}건):").withStyle(ChatFormatting.YELLOW)
                        )
                        for (req in overview.incomingPending.take(10)) {
                            val line = Component.literal("   · ${displayName(req)} ")
                                .withStyle(ChatFormatting.WHITE)
                                .append(
                                    Component.literal("[수락]").withStyle { s ->
                                        s.withColor(ChatFormatting.GREEN)
                                            .withBold(true)
                                            .withClickEvent(ClickEvent.RunCommand("/friend accept ${req.peerUuid}"))
                                    }
                                )
                                .append(Component.literal(" "))
                                .append(
                                    Component.literal("[거절]").withStyle { s ->
                                        s.withColor(ChatFormatting.RED)
                                            .withBold(true)
                                            .withClickEvent(ClickEvent.RunCommand("/friend decline ${req.peerUuid}"))
                                    }
                                )
                            live.sendSystemMessage(line)
                        }
                    }
                    if (overview.outgoingPending.isNotEmpty()) {
                        live.sendSystemMessage(
                            Component.literal(
                                " - 보낸 요청 대기 중: ${overview.outgoingPending.joinToString(", ") { displayName(it) }}"
                            ).withStyle(ChatFormatting.DARK_GRAY)
                        )
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to list friends for {}", uuid, ex)
                ServerSessionGuard.runOnValidatedPlayer(server, uuid, player) { live ->
                    live.sendSystemMessage(Component.literal("[친구] 목록을 불러오는 중 오류가 발생했습니다.").withStyle(ChatFormatting.RED))
                }
            }
        }
        return 1
    }

    private fun showBlockList(player: ServerPlayer): Int {
        val handle = DatabaseManager.handleOrNull() ?: run {
            player.sendSystemMessage(Component.literal("[차단] 시스템이 아직 초기화되지 않았습니다.").withStyle(ChatFormatting.RED))
            return 0
        }
        val wait = cooldown.tryAcquire(player.uuid)
        if (wait > 0L) {
            player.sendSystemMessage(Component.literal("[차단] 잠시 후 다시 시도하세요.").withStyle(ChatFormatting.YELLOW))
            return 0
        }
        val server = player.level().server
        val uuid = player.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val blocked = SocialRuntime.createService(handle).listBlockedUsers(uuid)
                ServerSessionGuard.runOnValidatedPlayer(server, uuid, player) { live ->
                    live.sendSystemMessage(
                        Component.literal("=== [차단 목록] (${blocked.size}명) ===").withStyle(ChatFormatting.GOLD)
                    )
                    if (blocked.isEmpty()) {
                        live.sendSystemMessage(
                            Component.literal(" - 차단한 플레이어가 없습니다. (/friend block <대상>)").withStyle(ChatFormatting.GRAY)
                        )
                    } else {
                        for ((targetUuid, dbName) in blocked) {
                            val name = server.playerList.getPlayer(targetUuid)?.scoreboardName
                                ?: dbName
                                ?: targetUuid.toString().take(8)
                            val unblockBtn = Component.literal("[해제]").withStyle { s ->
                                s.withColor(ChatFormatting.GREEN)
                                    .withBold(true)
                                    .withClickEvent(ClickEvent.RunCommand("/friend unblock $targetUuid"))
                            }
                            live.sendSystemMessage(
                                Component.literal(" - $name ").withStyle(ChatFormatting.GRAY).append(unblockBtn)
                            )
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to list blocked users for {}", uuid, ex)
                ServerSessionGuard.runOnValidatedPlayer(server, uuid, player) { live ->
                    live.sendSystemMessage(Component.literal("[차단] 목록 조회 중 오류가 발생했습니다.").withStyle(ChatFormatting.RED))
                }
            }
        }
        return 1
    }

    private fun resolveOnlineOrUuid(source: CommandSourceStack, raw: String): UUID? {
        val trimmed = raw.trim()
        return source.server.playerList.getPlayerByName(trimmed)?.uuid
            ?: runCatching { UUID.fromString(trimmed) }.getOrNull()
    }

    private fun <T> replyParty(source: CommandSourceStack, res: SocialActionResult<T>): Int {
        if (res.success) {
            source.sendSuccess({ Component.literal("[파티] ${res.message}").withStyle(ChatFormatting.GREEN) }, false)
            return 1
        }
        source.sendFailure(Component.literal("[파티] ${res.message}"))
        return 0
    }

    private fun fail(source: CommandSourceStack, msg: String): Int {
        source.sendFailure(Component.literal(msg))
        return 0
    }

    private fun <T> runAsyncSocial(
        player: ServerPlayer,
        onSuccessServer: (() -> Unit)? = null,
        onSuccessWithData: ((T?) -> Unit)? = null,
        block: suspend (SocialService, UUID) -> SocialActionResult<T>
    ): Int {
        val wait = cooldown.tryAcquire(player.uuid)
        if (wait > 0L) {
            player.sendSystemMessage(Component.literal("[소셜] 잠시 후 다시 시도하세요.").withStyle(ChatFormatting.YELLOW))
            return 0
        }
        val handle = DatabaseManager.handleOrNull() ?: run {
            player.sendSystemMessage(Component.literal("[소셜] 시스템이 아직 초기화되지 않았습니다.").withStyle(ChatFormatting.RED))
            return 0
        }
        val server = player.level().server
        val uuid = player.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val res = block(SocialRuntime.createService(handle), uuid)
                if (res.success) {
                    onSuccessServer?.invoke()
                    onSuccessWithData?.invoke(res.data)
                }
                ServerSessionGuard.runOnValidatedPlayer(server, uuid, player) { live ->
                    live.sendSystemMessage(
                        Component.literal("[소셜] ${res.message}")
                            .withStyle(if (res.success) ChatFormatting.GREEN else ChatFormatting.RED)
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Social command failed for {}", uuid, ex)
                ServerSessionGuard.runOnValidatedPlayer(server, uuid, player) { live ->
                    live.sendSystemMessage(Component.literal("[소셜] 처리 중 오류가 발생했습니다.").withStyle(ChatFormatting.RED))
                }
            }
        }
        return 1
    }
}
