package prd.minecraft.suit.zone.command

import com.mojang.brigadier.CommandDispatcher
import com.mojang.brigadier.arguments.BoolArgumentType
import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.arguments.LongArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.minecraft.ChatFormatting
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.commands.SharedSuggestionProvider
import net.minecraft.commands.arguments.EntityArgument
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerPlayer
import net.minecraft.sounds.SoundEvents
import net.minecraft.sounds.SoundSource
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.command.CommandCooldownThrottle
import prd.minecraft.suit.core.command.SuitCommandRegistry
import prd.minecraft.suit.core.gui.SuitGuiApi
import prd.minecraft.suit.core.gui.SuitGuiLayout
import prd.minecraft.suit.core.gui.SuitUiSounds
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.social.SocialRuntime
import prd.minecraft.suit.thread.ServerSessionGuard
import prd.minecraft.suit.zone.world.ZoneEnforcementController
import prd.minecraft.suit.zone.AclEffect
import prd.minecraft.suit.zone.FlagValue
import prd.minecraft.suit.zone.LeaseType
import prd.minecraft.suit.zone.SubzoneRole
import prd.minecraft.suit.zone.ZoneAclSubjectType
import prd.minecraft.suit.zone.ZoneBounds
import prd.minecraft.suit.zone.ZoneFlag
import prd.minecraft.suit.zone.ZoneOperationalState
import prd.minecraft.suit.zone.ZonePermission
import prd.minecraft.suit.zone.ZoneRuntime
import prd.minecraft.suit.zone.ZoneService
import prd.minecraft.suit.zone.ZoneShieldEvaluator
import prd.minecraft.suit.zone.ZoneStateReason
import prd.minecraft.suit.zone.ZoneType
import java.time.Duration
import java.time.Instant
import java.util.UUID
import prd.minecraft.suit.zone.banPlayer
import prd.minecraft.suit.zone.configureShieldParams
import prd.minecraft.suit.zone.createRootZone
import prd.minecraft.suit.zone.createSubzone
import prd.minecraft.suit.zone.deleteZone
import prd.minecraft.suit.zone.grantLease
import prd.minecraft.suit.zone.rechargeShieldBattery
import prd.minecraft.suit.zone.removeAcl
import prd.minecraft.suit.zone.revokeLease
import prd.minecraft.suit.zone.scheduleShieldWindow
import prd.minecraft.suit.zone.setAcl
import prd.minecraft.suit.zone.setFlag
import prd.minecraft.suit.zone.transitionOperationalState
import prd.minecraft.suit.zone.unbanPlayer

/**
 * Unified `/zone` command suite for players, guild `ZONE_MANAGE` officers, and server administrators (`ADR-016`).
 * Strictly enforces `INV-IDN-001` (server-side authenticated UUID), `INV-THR-001` (`SuitCoreRuntime.ioScope`),
 * and `INV-THR-002`/`INV-THR-003` (`ServerSessionGuard` validated server-thread feedback).
 */
object ZoneCommand {
    internal val cooldown = CommandCooldownThrottle(cooldownMs = 1_000L)

    private fun suggestZoneKeys(builder: com.mojang.brigadier.suggestion.SuggestionsBuilder) =
        SharedSuggestionProvider.suggest(
            ZoneRuntime.snapshotCache.snapshot().zonesById.values.map { it.zoneKey }.sorted(),
            builder
        )

    fun register(dispatcher: CommandDispatcher<CommandSourceStack>) {
        val root = Commands.literal("zone")
            .executes { ctx ->
                openZoneGui(ctx.source.playerOrException)
                1
            }
            .then(
                Commands.literal("help").executes { ctx ->
                    SuitCommandRegistry.showHelpTopic(ctx.source, "zone")
                    1
                }
            )
            .then(Commands.literal("info").executes { ctx -> handleInfo(ctx.source) })
            .then(Commands.literal("list").executes { ctx -> handleList(ctx.source) })
            .then(
                Commands.literal("view")
                    .executes { ctx -> handleView(ctx.source, 30) }
                    .then(
                        Commands.argument("seconds", IntegerArgumentType.integer(5, 120))
                            .executes { ctx -> handleView(ctx.source, IntegerArgumentType.getInteger(ctx, "seconds")) }
                    )
            )
            .then(
                Commands.literal("flag")
                    .then(
                        Commands.argument("key", StringArgumentType.word())
                            .suggests { _, b -> suggestZoneKeys(b) }
                            .then(
                                Commands.argument("flag", StringArgumentType.word())
                                    .then(
                                        Commands.argument("value", StringArgumentType.word())
                                            .executes { ctx ->
                                                handleFlag(
                                                    ctx.source,
                                                    StringArgumentType.getString(ctx, "key"),
                                                    StringArgumentType.getString(ctx, "flag"),
                                                    StringArgumentType.getString(ctx, "value")
                                                )
                                            }
                                    )
                            )
                    )
            )
            .then(
                Commands.literal("acl")
                    .then(
                        Commands.argument("key", StringArgumentType.word())
                            .suggests { _, b -> suggestZoneKeys(b) }
                            .then(
                                Commands.argument("subjectType", StringArgumentType.word())
                                    .then(
                                        Commands.argument("target", StringArgumentType.word())
                                            .then(
                                                Commands.argument("permissions", StringArgumentType.string())
                                                    .executes { ctx ->
                                                        handleAcl(
                                                            ctx.source,
                                                            StringArgumentType.getString(ctx, "key"),
                                                            StringArgumentType.getString(ctx, "subjectType"),
                                                            StringArgumentType.getString(ctx, "target"),
                                                            StringArgumentType.getString(ctx, "permissions"),
                                                            "ALLOW"
                                                        )
                                                    }
                                                    .then(
                                                        Commands.argument("effect", StringArgumentType.word())
                                                            .executes { ctx ->
                                                                handleAcl(
                                                                    ctx.source,
                                                                    StringArgumentType.getString(ctx, "key"),
                                                                    StringArgumentType.getString(ctx, "subjectType"),
                                                                    StringArgumentType.getString(ctx, "target"),
                                                                    StringArgumentType.getString(ctx, "permissions"),
                                                                    StringArgumentType.getString(ctx, "effect")
                                                                )
                                                            }
                                                    )
                                            )
                                    )
                            )
                    )
            )
            .then(
                Commands.literal("shield")
                    .then(
                        Commands.literal("status")
                            .then(
                                Commands.argument("key", StringArgumentType.word())
                                    .suggests { _, b -> suggestZoneKeys(b) }
                                    .executes { ctx ->
                                        handleShieldStatus(ctx.source, StringArgumentType.getString(ctx, "key"))
                                    }
                            )
                    )
                    .then(
                        Commands.literal("recharge")
                            .then(
                                Commands.argument("key", StringArgumentType.word())
                                    .suggests { _, b -> suggestZoneKeys(b) }
                                    .then(
                                        Commands.argument("hp", LongArgumentType.longArg(1L, ZoneService.MAX_SHIELD_HP))
                                            .executes { ctx ->
                                                handleShieldRecharge(
                                                    ctx.source,
                                                    StringArgumentType.getString(ctx, "key"),
                                                    LongArgumentType.getLong(ctx, "hp")
                                                )
                                            }
                                    )
                            )
                    )
                    .then(
                        Commands.literal("schedule")
                            .then(
                                Commands.argument("key", StringArgumentType.word())
                                    .suggests { _, b -> suggestZoneKeys(b) }
                                    .then(
                                        Commands.argument("days", StringArgumentType.word())
                                            .suggests { _, b ->
                                                SharedSuggestionProvider.suggest(
                                                    listOf("daily", "weekdays", "weekend", "mon,wed,fri", "sat,sun"),
                                                    b
                                                )
                                            }
                                            .then(
                                                Commands.argument("hhmm", StringArgumentType.word())
                                                    .then(
                                                        Commands.argument("durationMinutes", IntegerArgumentType.integer(30, 360))
                                                            .executes { ctx ->
                                                                handleShieldScheduleHuman(
                                                                    ctx.source,
                                                                    StringArgumentType.getString(ctx, "key"),
                                                                    StringArgumentType.getString(ctx, "days"),
                                                                    StringArgumentType.getString(ctx, "hhmm"),
                                                                    IntegerArgumentType.getInteger(ctx, "durationMinutes")
                                                                )
                                                            }
                                                    )
                                            )
                                    )
                            )
                    )
                    .then(
                        Commands.argument("key", StringArgumentType.word())
                            .suggests { _, b -> suggestZoneKeys(b) }
                            .then(
                                Commands.argument("dayMask", IntegerArgumentType.integer(1, 127))
                                    .then(
                                        Commands.argument("startMinuteUtc", IntegerArgumentType.integer(0, 1439))
                                            .then(
                                                Commands.argument("durationMinutes", IntegerArgumentType.integer(30, 360))
                                                    .executes { ctx ->
                                                        handleShield(
                                                            ctx.source,
                                                            StringArgumentType.getString(ctx, "key"),
                                                            IntegerArgumentType.getInteger(ctx, "dayMask"),
                                                            IntegerArgumentType.getInteger(ctx, "startMinuteUtc"),
                                                            IntegerArgumentType.getInteger(ctx, "durationMinutes")
                                                        )
                                                    }
                                            )
                                    )
                            )
                    )
            )
            .then(
                Commands.literal("lease")
                    .then(
                        Commands.literal("grant")
                            .then(
                                Commands.argument("key", StringArgumentType.word())
                                    .suggests { _, b -> suggestZoneKeys(b) }
                                    .then(
                                        Commands.argument("player", EntityArgument.player())
                                            .then(
                                                Commands.argument("leaseType", StringArgumentType.word())
                                                    .then(
                                                        Commands.argument("minutes", IntegerArgumentType.integer(1, 129600))
                                                            .executes { ctx ->
                                                                handleLeaseGrant(
                                                                    ctx.source,
                                                                    StringArgumentType.getString(ctx, "key"),
                                                                    EntityArgument.getPlayer(ctx, "player"),
                                                                    StringArgumentType.getString(ctx, "leaseType"),
                                                                    IntegerArgumentType.getInteger(ctx, "minutes"),
                                                                    null
                                                                )
                                                            }
                                                            .then(
                                                                Commands.argument("graceMinutes", IntegerArgumentType.integer(0, 10080))
                                                                    .executes { ctx ->
                                                                        handleLeaseGrant(
                                                                            ctx.source,
                                                                            StringArgumentType.getString(ctx, "key"),
                                                                            EntityArgument.getPlayer(ctx, "player"),
                                                                            StringArgumentType.getString(ctx, "leaseType"),
                                                                            IntegerArgumentType.getInteger(ctx, "minutes"),
                                                                            IntegerArgumentType.getInteger(ctx, "graceMinutes")
                                                                        )
                                                                    }
                                                            )
                                                    )
                                            )
                                    )
                            )
                    )
                    .then(
                        Commands.literal("revoke")
                            .then(
                                Commands.argument("leaseId", StringArgumentType.word())
                                    .executes { ctx -> handleLeaseRevoke(ctx.source, StringArgumentType.getString(ctx, "leaseId")) }
                            )
                    )
            )
            .then(
                Commands.literal("ban")
                    .then(
                        Commands.argument("key", StringArgumentType.word())
                            .suggests { _, b -> suggestZoneKeys(b) }
                            .then(
                                Commands.argument("player", EntityArgument.player())
                                    .executes { ctx ->
                                        handleBan(ctx.source, StringArgumentType.getString(ctx, "key"), EntityArgument.getPlayer(ctx, "player"), null, "")
                                    }
                                    .then(
                                        Commands.argument("minutes", IntegerArgumentType.integer(1, 525600))
                                            .executes { ctx ->
                                                handleBan(
                                                    ctx.source,
                                                    StringArgumentType.getString(ctx, "key"),
                                                    EntityArgument.getPlayer(ctx, "player"),
                                                    IntegerArgumentType.getInteger(ctx, "minutes"),
                                                    ""
                                                )
                                            }
                                            .then(
                                                Commands.argument("reason", StringArgumentType.greedyString())
                                                    .executes { ctx ->
                                                        handleBan(
                                                            ctx.source,
                                                            StringArgumentType.getString(ctx, "key"),
                                                            EntityArgument.getPlayer(ctx, "player"),
                                                            IntegerArgumentType.getInteger(ctx, "minutes"),
                                                            StringArgumentType.getString(ctx, "reason")
                                                        )
                                                    }
                                            )
                                    )
                            )
                    )
            )
            .then(
                Commands.literal("unban")
                    .then(
                        Commands.argument("key", StringArgumentType.word())
                            .suggests { _, b -> suggestZoneKeys(b) }
                            .then(
                                Commands.argument("player", EntityArgument.player())
                                    .executes { ctx ->
                                        handleUnban(ctx.source, StringArgumentType.getString(ctx, "key"), EntityArgument.getPlayer(ctx, "player"))
                                    }
                            )
                    )
            )
            .then(buildCreateLiteral())
            .then(buildSubzoneLiteral())
            .then(
                Commands.literal("delete")
                    .then(
                        Commands.argument("key", StringArgumentType.word())
                            .suggests { _, b -> suggestZoneKeys(b) }
                            .executes { ctx ->
                                handleDelete(ctx.source, StringArgumentType.getString(ctx, "key"))
                            }
                    )
            )

        dispatcher.register(root)

        prd.minecraft.suit.core.command.SuitCommandRegistry.registerOpsBranch {
            Commands.literal("zone")
                .requires { src -> prd.minecraft.suit.core.command.SuitCommandAuthz.isAdmin(src) }
                .then(buildCreateLiteral())
                .then(buildSubzoneLiteral())
                .then(
                    Commands.literal("delete")
                        .then(
                            Commands.argument("key", StringArgumentType.word())
                                .then(
                                    Commands.argument("reason", StringArgumentType.greedyString())
                                        .executes { ctx ->
                                            val key = StringArgumentType.getString(ctx, "key")
                                            val reason = StringArgumentType.getString(ctx, "reason")
                                            val src = ctx.source
                                            src.playerOrException
                                            prd.minecraft.suit.core.command.OpsConfirmRegistry.promptConfirmation(
                                                source = src,
                                                summary = "보호구역 삭제: $key",
                                                reason = reason,
                                                authorize = { live -> prd.minecraft.suit.core.command.SuitCommandAuthz.isAdmin(live) }
                                            ) { liveSrc ->
                                                handleDelete(liveSrc, key, reason.trim())
                                            }
                                        }
                                )
                        )
                )
                .then(
                    Commands.literal("state")
                        .then(
                            Commands.argument("key", StringArgumentType.word())
                                .then(
                                    Commands.argument("state", StringArgumentType.word())
                                        .executes { ctx ->
                                            handleState(ctx.source, StringArgumentType.getString(ctx, "key"), StringArgumentType.getString(ctx, "state"), "MANUAL", null)
                                        }
                                        .then(
                                            Commands.argument("reason", StringArgumentType.word())
                                                .executes { ctx ->
                                                    handleState(ctx.source, StringArgumentType.getString(ctx, "key"), StringArgumentType.getString(ctx, "state"), StringArgumentType.getString(ctx, "reason"), null)
                                                }
                                                .then(
                                                    Commands.argument("minutes", IntegerArgumentType.integer(1, 10080))
                                                        .executes { ctx ->
                                                            handleState(ctx.source, StringArgumentType.getString(ctx, "key"), StringArgumentType.getString(ctx, "state"), StringArgumentType.getString(ctx, "reason"), IntegerArgumentType.getInteger(ctx, "minutes"))
                                                        }
                                                )
                                        )
                                )
                        )
                )
                .then(
                    Commands.literal("shield")
                        .then(
                            Commands.literal("config")
                                .then(
                                    Commands.argument("key", StringArgumentType.word())
                                        .then(
                                            Commands.argument("maxHp", LongArgumentType.longArg(0L, ZoneService.MAX_SHIELD_HP))
                                                .executes { ctx ->
                                                    handleShieldConfig(ctx.source, StringArgumentType.getString(ctx, "key"), LongArgumentType.getLong(ctx, "maxHp"), false)
                                                }
                                                .then(
                                                    Commands.argument("invulnerable", BoolArgumentType.bool())
                                                        .executes { ctx ->
                                                            handleShieldConfig(ctx.source, StringArgumentType.getString(ctx, "key"), LongArgumentType.getLong(ctx, "maxHp"), BoolArgumentType.getBool(ctx, "invulnerable"))
                                                        }
                                                )
                                        )
                                )
                        )
                )
        }

        prd.minecraft.suit.core.command.SuitCommandRegistry.registerHelpTopic(
            prd.minecraft.suit.core.command.HelpTopic(
                topic = "zone",
                title = "보호구역 & 방어막 (/zone)",
                summary = "현재 구역 조회, 3D 경계 시각화, 출입·건축 권한(ACL), 방어막 시간대 설정을 제공합니다.",
                examples = listOf(
                    "/zone" to "현재 위치 보호구역 요약 창 열기",
                    "/zone help" to "보호구역 도움말 보기",
                    "/zone info" to "현재 위치 보호구역 상세 정보",
                    "/zone view 30" to "30초간 구역 경계 파티클 표시",
                    "/zone shield schedule " to "방어막 취약 시간 설정: /zone shield schedule <구역> <요일> <HH:MM> <분>",
                    "/zone shield status " to "구역 플라즈마 방어막 상태 확인"
                )
            )
        )
        prd.minecraft.suit.core.command.SuitCommandRegistry.registerMenuEntry(
            prd.minecraft.suit.core.command.MenuEntry(
                id = "zone",
                label = "보호구역 (/zone)",
                description = "현재 구역 상태 · 경계 보기 · 방어막",
                icon = { net.minecraft.world.item.Items.SHIELD },
                order = 30,
                onClick = { p -> openZoneGui(p) }
            )
        )
    }

    private fun zoneTypeLabel(type: ZoneType): String = when (type) {
        ZoneType.DIMENSION -> "차원 구역"
        ZoneType.MOTHERSHIP -> "모선 구역"
        ZoneType.ADMIN_PUBLIC -> "공용 안전구역"
        ZoneType.GUILD_SHIP -> "길드 함선"
        ZoneType.GUILD_OUTPOST -> "길드 전초기지"
        ZoneType.GUILD_SUBZONE -> "길드 하위 구획"
    }

    private fun subzoneRoleLabel(role: SubzoneRole): String = when (role) {
        SubzoneRole.GENERAL -> "일반 구획"
        SubzoneRole.MODULE_BAY -> "모듈 베이"
        SubzoneRole.VAULT -> "금고"
        SubzoneRole.DOCK -> "도크"
        SubzoneRole.CABIN -> "선실"
    }

    private fun operationalStateLabel(state: ZoneOperationalState): String = when (state) {
        ZoneOperationalState.SAFE_HARBOR -> "안전 정박"
        ZoneOperationalState.RESTRICTED -> "출입 제한"
        ZoneOperationalState.SHIELD_ENGAGED -> "방어막 전개 중"
        ZoneOperationalState.DUEL_COMBAT -> "결투 진행 중"
        ZoneOperationalState.BREACHED -> "방어막 붕괴됨"
    }

    private fun allowLabel(allowed: Boolean): String = if (allowed) "허용" else "제한"

    private fun openZoneGui(player: ServerPlayer) {
        SuitGuiApi.prepareGuiOpen(player, "suit_zone_overview")
        val dimId = player.level().dimension().identifier().toString()
        val snap = ZoneRuntime.snapshotCache.snapshot()
        val now = Instant.now()
        val here = ZoneRuntime.policyEvaluator.zonesAt(dimId, player.x, player.y, player.z)
        val gui = object : eu.pb4.sgui.api.gui.SimpleGui(net.minecraft.world.inventory.MenuType.GENERIC_9x3, player, false) {
            init {
                setLockPlayerInventory(true)
                title = Component.literal("보호구역 현황 (/zone)")
                val primary = here.firstOrNull()
                setSlot(
                    11,
                    eu.pb4.sgui.api.elements.GuiElementBuilder(net.minecraft.world.item.Items.COMPASS)
                        .setName(Component.literal(primary?.displayName ?: "야생 (미보호 구역)").withStyle(ChatFormatting.AQUA))
                        .addLoreLine(
                            Component.literal(
                                if (primary != null) {
                                    "상태: ${operationalStateLabel(ZoneRuntime.policyEvaluator.effectiveOperationalState(primary, snap, now))}"
                                } else {
                                    "모든 일반 행동 허용"
                                }
                            ).withStyle(ChatFormatting.GRAY)
                        )
                        .addLoreLine(Component.literal("클릭 시 상세 정보를 채팅에 표시합니다.").withStyle(ChatFormatting.DARK_GRAY))
                        .setCallback(Runnable {
                            SuitUiSounds.playClick(player)
                            close()
                            handleInfo(player.createCommandSourceStack())
                        })
                        .build()
                )
                setSlot(
                    13,
                    eu.pb4.sgui.api.elements.GuiElementBuilder(net.minecraft.world.item.Items.GLOWSTONE_DUST)
                        .setName(Component.literal("구역 경계 보기 (30초)").withStyle(ChatFormatting.YELLOW))
                        .addLoreLine(Component.literal("클릭 시 구역 경계 파티클 표시를 켜거나 끕니다.").withStyle(ChatFormatting.GRAY))
                        .setCallback(Runnable {
                            SuitUiSounds.playClick(player)
                            close()
                            handleView(player.createCommandSourceStack(), 30)
                        })
                        .build()
                )
                setSlot(
                    15,
                    eu.pb4.sgui.api.elements.GuiElementBuilder(net.minecraft.world.item.Items.PAPER)
                        .setName(Component.literal("전체 구역 목록 (${snap.zonesById.size}개)").withStyle(ChatFormatting.GREEN))
                        .addLoreLine(Component.literal("현재 차원의 보호구역 목록을 출력합니다.").withStyle(ChatFormatting.GRAY))
                        .setCallback(Runnable {
                            SuitUiSounds.playClick(player)
                            close()
                            handleList(player.createCommandSourceStack())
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

    private fun handleInfo(source: CommandSourceStack): Int {
        val player = source.playerOrException
        val dimId = player.level().dimension().identifier().toString()
        val now = Instant.now()
        val snapshot = ZoneRuntime.snapshotCache.snapshot()
        val zones = ZoneRuntime.policyEvaluator.zonesAt(dimId, player.x, player.y, player.z)
        if (zones.isEmpty()) {
            player.sendSystemMessage(Component.literal("[보호구역] 현재 위치는 미등록 야생 구역입니다.").withStyle(ChatFormatting.GRAY))
            return 1
        }
        player.sendSystemMessage(Component.literal("=== 현재 위치 보호구역 (${zones.size}계층) ===").withStyle(ChatFormatting.AQUA))
        for (zone in zones) {
            val state = ZoneRuntime.policyEvaluator.effectiveOperationalState(zone, snapshot, now)
            val roleSuffix = zone.subzoneRole?.let { " · ${subzoneRoleLabel(it)}" } ?: ""
            player.sendSystemMessage(
                Component.literal(
                    " - ${zone.displayName} [${zone.zoneKey}] (${zoneTypeLabel(zone.zoneType)}$roleSuffix, ${operationalStateLabel(state)})"
                ).withStyle(ChatFormatting.WHITE)
            )
        }
        val suitPolicy = ZoneRuntime.policyEvaluator.evaluateSuitPolicy(
            player.uuid, dimId, player.x, player.y, player.z, ZoneEnforcementController.isZoneAdmin(player), now
        )
        player.sendSystemMessage(
            Component.literal(
                "   슈트 정책: 비행 ${allowLabel(suitPolicy.flightAllowed)} | 전투모드 ${allowLabel(suitPolicy.combatModeAllowed)} | 무기고 ${allowLabel(suitPolicy.armoryStationAllowed)}"
            ).withStyle(ChatFormatting.YELLOW)
        )
        val primaryRoot = ZoneRuntime.shieldCombatEngine.resolveShieldRoot(zones.first(), snapshot)
        val shield = snapshot.shieldSchedulesByZone[primaryRoot.zoneId]
        if (shield != null) {
            val liveHp = ZoneRuntime.shieldCombatEngine.currentHp(primaryRoot.zoneId)
            val maxHp = ZoneRuntime.shieldCombatEngine.maxHp(primaryRoot.zoneId).coerceAtLeast(1L)
            val pct = (liveHp * 100L / maxHp).coerceIn(0L, 100L)
            val modeLabel = if (shield.shieldInvulnerable) "과충전 무적" else "$liveHp / $maxHp ($pct%)"
            val effectiveWindow = prd.minecraft.suit.zone.ZoneShieldEvaluator.effectiveWindowAt(shield, now)
            player.sendSystemMessage(
                Component.literal(
                    "   플라즈마 방어막 [${primaryRoot.zoneKey}]: $modeLabel | 취약 시간대 UTC ${formatMinuteUtc(effectiveWindow.startMinuteUtc)} (${effectiveWindow.durationMinutes}분)"
                ).withStyle(ChatFormatting.BLUE)
            )
        }
        return 1
    }

    private fun handleList(source: CommandSourceStack): Int {
        val player = source.playerOrException
        val dimId = player.level().dimension().identifier().toString()
        val zones = ZoneRuntime.snapshotCache.snapshot().zonesById.values
            .filter { it.dimensionId == dimId }
            .sortedByDescending { it.priority }
        if (zones.isEmpty()) {
            player.sendSystemMessage(Component.literal("[보호구역] 현재 차원에 등록된 구역이 없습니다.").withStyle(ChatFormatting.GRAY))
            return 1
        }
        player.sendSystemMessage(Component.literal("=== 현재 차원 보호구역 목록 (${zones.size}개) ===").withStyle(ChatFormatting.AQUA))
        for (z in zones.take(25)) {
            player.sendSystemMessage(
                Component.literal(" - ${z.displayName} [${z.zoneKey}] (${zoneTypeLabel(z.zoneType)}, ${operationalStateLabel(z.operationalState)})")
                    .withStyle(ChatFormatting.WHITE)
            )
        }
        return 1
    }

    private fun handleView(source: CommandSourceStack, seconds: Int): Int {
        val player = source.playerOrException
        if (ZoneEnforcementController.isBoundaryViewActive(player.uuid)) {
            ZoneEnforcementController.disableBoundaryView(player.uuid)
            player.sendSystemMessage(Component.literal("[Zone] 3D 경계 파티클 시각화를 껐습니다.").withStyle(ChatFormatting.GRAY))
        } else {
            ZoneEnforcementController.enableBoundaryView(player.uuid, seconds)
            player.sendSystemMessage(
                Component.literal("[Zone] 주변 구역 3D 경계 파티클 시각화를 ${seconds}초간 표시합니다.").withStyle(ChatFormatting.AQUA)
            )
        }
        return 1
    }

    private fun handleCreate(
        source: CommandSourceStack,
        key: String,
        rawType: String,
        x1: Int, y1: Int, z1: Int,
        x2: Int, y2: Int, z2: Int
    ): Int {
        val player = source.playerOrException
        val zoneType = runCatching { ZoneType.valueOf(rawType.uppercase()) }.getOrNull()
            ?: return failSync(player, "유효하지 않은 구역 타입입니다 (MOTHERSHIP, ADMIN_PUBLIC, GUILD_SHIP, GUILD_OUTPOST).")
        val handle = DatabaseManager.handleOrNull() ?: return failSync(player, "데이터베이스가 준비되지 않았습니다.")
        val isAdmin = ZoneEnforcementController.isZoneAdmin(player)
        val ownerGuildId = if (zoneType.isGuildOwned()) SocialRuntime.iffResolver.guildIdOf(player.uuid) else null
        if (zoneType.isGuildOwned() && ownerGuildId == null) {
            return failSync(player, "길드 소속 플레이어만 길드 구역을 생성할 수 있습니다.")
        }
        val bounds = ZoneBounds.Aabb3D(
            minOf(x1, x2), minOf(y1, y2), minOf(z1, z2),
            maxOf(x1, x2), maxOf(y1, y2), maxOf(z1, z2)
        )
        val dimId = player.level().dimension().identifier().toString()
        val server = source.server
        val actorUuid = player.uuid

        return launchZoneWrite(
            server = server,
            player = player,
            errorLog = "Failed to create zone $key",
            errorUserMessage = "구역 생성 중 오류가 발생했습니다."
        ) {
            ZoneRuntime.createService(handle).createRootZone(
                actorUuid = actorUuid,
                isAdmin = isAdmin,
                rawZoneKey = key,
                rawDisplayName = key,
                zoneType = zoneType,
                dimensionId = dimId,
                bounds = bounds,
                ownerGuildId = ownerGuildId
            )
        }
    }

    private fun handleSubzone(
        source: CommandSourceStack,
        parentKey: String,
        key: String,
        rawRole: String,
        x1: Int, y1: Int, z1: Int,
        x2: Int, y2: Int, z2: Int
    ): Int {
        val player = source.playerOrException
        val role = runCatching { SubzoneRole.valueOf(rawRole.uppercase()) }.getOrNull()
            ?: return failSync(player, "유효하지 않은 하위 구역 역할입니다 (GENERAL, MODULE_BAY, VAULT, DOCK, CABIN).")
        val parent = ZoneRuntime.snapshotCache.snapshot().zoneByKey(parentKey)
            ?: return failSync(player, "부모 구역 '$parentKey'을(를) 찾을 수 없습니다.")
        val handle = DatabaseManager.handleOrNull() ?: return failSync(player, "데이터베이스가 준비되지 않았습니다.")
        val isAdmin = ZoneEnforcementController.isZoneAdmin(player)
        val bounds = ZoneBounds.Aabb3D(
            minOf(x1, x2), minOf(y1, y2), minOf(z1, z2),
            maxOf(x1, x2), maxOf(y1, y2), maxOf(z1, z2)
        )
        val server = source.server
        val actorUuid = player.uuid

        return launchZoneWrite(
            server = server,
            player = player,
            errorLog = "Failed to create subzone $key",
            errorUserMessage = "하위 구역 생성 중 오류가 발생했습니다."
        ) {
            ZoneRuntime.createService(handle).createSubzone(
                actorUuid = actorUuid,
                isAdmin = isAdmin,
                parentZoneId = parent.zoneId,
                rawZoneKey = key,
                rawDisplayName = key,
                subzoneRole = role,
                bounds = bounds
            )
        }
    }

    private fun buildCreateLiteral() =
        Commands.literal("create")
            .then(
                Commands.argument("key", StringArgumentType.word())
                    .then(
                        Commands.argument("type", StringArgumentType.word())
                            .then(
                                Commands.argument("x1", IntegerArgumentType.integer())
                                    .then(
                                        Commands.argument("y1", IntegerArgumentType.integer())
                                            .then(
                                                Commands.argument("z1", IntegerArgumentType.integer())
                                                    .then(
                                                        Commands.argument("x2", IntegerArgumentType.integer())
                                                            .then(
                                                                Commands.argument("y2", IntegerArgumentType.integer())
                                                                    .then(
                                                                        Commands.argument("z2", IntegerArgumentType.integer())
                                                                            .executes { ctx ->
                                                                                handleCreate(
                                                                                    ctx.source,
                                                                                    StringArgumentType.getString(ctx, "key"),
                                                                                    StringArgumentType.getString(ctx, "type"),
                                                                                    IntegerArgumentType.getInteger(ctx, "x1"),
                                                                                    IntegerArgumentType.getInteger(ctx, "y1"),
                                                                                    IntegerArgumentType.getInteger(ctx, "z1"),
                                                                                    IntegerArgumentType.getInteger(ctx, "x2"),
                                                                                    IntegerArgumentType.getInteger(ctx, "y2"),
                                                                                    IntegerArgumentType.getInteger(ctx, "z2")
                                                                                )
                                                                            }
                                                                    )
                                                            )
                                                    )
                                            )
                                    )
                            )
                    )
            )

    private fun buildSubzoneLiteral() =
        Commands.literal("subzone")
            .then(
                Commands.argument("parentKey", StringArgumentType.word())
                    .then(
                        Commands.argument("key", StringArgumentType.word())
                            .then(
                                Commands.argument("role", StringArgumentType.word())
                                    .then(
                                        Commands.argument("x1", IntegerArgumentType.integer())
                                            .then(
                                                Commands.argument("y1", IntegerArgumentType.integer())
                                                    .then(
                                                        Commands.argument("z1", IntegerArgumentType.integer())
                                                            .then(
                                                                Commands.argument("x2", IntegerArgumentType.integer())
                                                                    .then(
                                                                        Commands.argument("y2", IntegerArgumentType.integer())
                                                                            .then(
                                                                                Commands.argument("z2", IntegerArgumentType.integer())
                                                                                    .executes { ctx ->
                                                                                        handleSubzone(
                                                                                            ctx.source,
                                                                                            StringArgumentType.getString(ctx, "parentKey"),
                                                                                            StringArgumentType.getString(ctx, "key"),
                                                                                            StringArgumentType.getString(ctx, "role"),
                                                                                            IntegerArgumentType.getInteger(ctx, "x1"),
                                                                                            IntegerArgumentType.getInteger(ctx, "y1"),
                                                                                            IntegerArgumentType.getInteger(ctx, "z1"),
                                                                                            IntegerArgumentType.getInteger(ctx, "x2"),
                                                                                            IntegerArgumentType.getInteger(ctx, "y2"),
                                                                                            IntegerArgumentType.getInteger(ctx, "z2")
                                                                                        )
                                                                                    }
                                                                            )
                                                                    )
                                                            )
                                                    )
                                            )
                                    )
                            )
                    )
            )

    private fun handleDelete(source: CommandSourceStack, key: String, reason: String = ""): Int {
        val player = source.playerOrException
        val zone = ZoneRuntime.snapshotCache.snapshot().zoneByKey(key)
            ?: return failSync(player, "구역 '$key'을(를) 찾을 수 없습니다.")
        val handle = DatabaseManager.handleOrNull() ?: return failSync(player, "데이터베이스가 준비되지 않았습니다.")
        val isAdmin = ZoneEnforcementController.isZoneAdmin(player)
        val server = source.server
        val actorUuid = player.uuid

        return launchZoneWrite(
            server = server,
            player = player,
            errorLog = "Failed to delete zone $key",
            errorUserMessage = "구역 삭제 중 오류가 발생했습니다."
        ) {
            ZoneRuntime.createService(handle).deleteZone(actorUuid, isAdmin, zone.zoneId).also { res ->
                if (res.success && reason.isNotBlank()) {
                    SuitCoreRuntime.logger.warn(
                        "Operator {} deleted zone {} ({}) reason='{}'",
                        actorUuid, key, zone.zoneId, reason
                    )
                }
            }
        }
    }

    private fun handleFlag(source: CommandSourceStack, key: String, rawFlag: String, rawValue: String): Int {
        val player = source.playerOrException
        val zone = ZoneRuntime.snapshotCache.snapshot().zoneByKey(key)
            ?: return failSync(player, "구역 '$key'을(를) 찾을 수 없습니다.")
        val flag = ZoneFlag.fromNameOrNull(rawFlag)
            ?: return failSync(player, "유효하지 않은 플래그입니다: $rawFlag")
        val value = runCatching { FlagValue.valueOf(rawValue.uppercase()) }.getOrNull()
            ?: return failSync(player, "플래그 값은 ALLOW, DENY, INHERIT 중 하나여야 합니다.")
        val handle = DatabaseManager.handleOrNull() ?: return failSync(player, "데이터베이스가 준비되지 않았습니다.")
        val isAdmin = ZoneEnforcementController.isZoneAdmin(player)
        val server = source.server
        val actorUuid = player.uuid

        return launchZoneWrite(
            server = server,
            player = player,
            errorLog = "Failed to set flag $flag on zone $key",
            errorUserMessage = "플래그 설정 중 오류가 발생했습니다."
        ) {
            ZoneRuntime.createService(handle).setFlag(actorUuid, isAdmin, zone.zoneId, flag, value)
        }
    }

    internal fun parsePermissionMask(rawPermissions: String): Long? {
        val tokens = rawPermissions.split(',').map { it.trim().uppercase() }.filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return null
        if (tokens.size == 1 && tokens[0] == "NONE") return 0L
        var mask = 0L
        for (token in tokens) {
            if (token == "ALL") {
                mask = ZonePermission.ALL_MASK
                continue
            }
            if (token == "BREAK") {
                mask = mask or ZonePermission.BUILD.bit
                continue
            }
            val perm = runCatching { ZonePermission.valueOf(token) }.getOrNull() ?: return null
            mask = mask or perm.bit
        }
        return mask.takeIf { it != 0L && ZonePermission.isValidMask(it) }
    }

    private fun handleAcl(
        source: CommandSourceStack,
        key: String,
        rawSubjectType: String,
        rawTarget: String,
        rawPermissions: String,
        rawEffect: String
    ): Int {
        val player = source.playerOrException
        val zone = ZoneRuntime.snapshotCache.snapshot().zoneByKey(key)
            ?: return failSync(player, "구역 '$key'을(를) 찾을 수 없습니다.")
        val subjectType = runCatching { ZoneAclSubjectType.valueOf(rawSubjectType.uppercase()) }.getOrNull()
            ?: return failSync(player, "유효하지 않은 주체 유형입니다 (PLAYER, GUILD, PARTY_OF, ALLIED_GUILDS, EVERYONE).")
        if (subjectType == ZoneAclSubjectType.GUILD_ROLE) {
            return failSync(player, "길드 직책별 권한은 전용 길드 관리 창에서 설정할 수 있습니다.")
        }

        val isRemove = rawPermissions.equals("REMOVE", ignoreCase = true) || rawEffect.equals("REMOVE", ignoreCase = true)
        val mask = if (isRemove) 0L else {
            parsePermissionMask(rawPermissions)
                ?: return failSync(player, "유효한 권한 목록을 콤마로 입력하세요 (ENTRY,BUILD,CONTAINER,INTERACT,COMBAT_BYPASS,MANAGE,ARMORY,ALL 또는 REMOVE).")
        }
        val effect = if (isRemove) null else {
            runCatching { AclEffect.valueOf(rawEffect.uppercase()) }.getOrNull()
                ?: return failSync(player, "효과는 ALLOW, DENY 또는 REMOVE여야 합니다.")
        }

        val subjectId: UUID? = when (subjectType) {
            ZoneAclSubjectType.EVERYONE -> null
            ZoneAclSubjectType.PLAYER, ZoneAclSubjectType.PARTY_OF -> {
                source.server.playerList.getPlayerByName(rawTarget)?.uuid
                    ?: runCatching { UUID.fromString(rawTarget) }.getOrNull()
                    ?: return failSync(player, "대상 플레이어('$rawTarget')를 찾을 수 없습니다 (온라인 닉네임 또는 UUID).")
            }
            ZoneAclSubjectType.GUILD, ZoneAclSubjectType.ALLIED_GUILDS -> {
                if (rawTarget.equals("self", ignoreCase = true)) {
                    zone.ownerGuildId ?: SocialRuntime.iffResolver.guildIdOf(player.uuid)
                        ?: return failSync(player, "본인 길드 ID를 확인할 수 없습니다.")
                } else {
                    runCatching { UUID.fromString(rawTarget) }.getOrNull()
                        ?: return failSync(player, "대상 길드 UUID 또는 'self'를 입력하세요.")
                }
            }
            ZoneAclSubjectType.GUILD_ROLE -> null
        }

        val handle = DatabaseManager.handleOrNull() ?: return failSync(player, "데이터베이스가 준비되지 않았습니다.")
        val isAdmin = ZoneEnforcementController.isZoneAdmin(player)
        val server = source.server
        val actorUuid = player.uuid

        return launchZoneWrite(
            server = server,
            player = player,
            errorLog = "Failed to update ACL on zone $key",
            errorUserMessage = "구역 ACL 처리 중 오류가 발생했습니다."
        ) {
            val svc = ZoneRuntime.createService(handle)
            if (isRemove) {
                svc.removeAcl(
                    actorUuid = actorUuid,
                    isAdmin = isAdmin,
                    zoneId = zone.zoneId,
                    subjectType = subjectType,
                    subjectId = subjectId,
                    subjectSubId = null,
                    effect = null
                )
            } else {
                svc.setAcl(
                    actorUuid = actorUuid,
                    isAdmin = isAdmin,
                    zoneId = zone.zoneId,
                    subjectType = subjectType,
                    subjectId = subjectId,
                    subjectSubId = null,
                    permissionsMask = mask,
                    effect = effect!!
                )
            }
        }
    }

    private fun handleState(
        source: CommandSourceStack,
        key: String,
        rawState: String,
        rawReason: String,
        minutes: Int?
    ): Int {
        val player = source.playerOrException
        val zone = ZoneRuntime.snapshotCache.snapshot().zoneByKey(key)
            ?: return failSync(player, "구역 '$key'을(를) 찾을 수 없습니다.")
        val state = runCatching { ZoneOperationalState.valueOf(rawState.uppercase()) }.getOrNull()
            ?: return failSync(player, "유효하지 않은 상태입니다 (SAFE_HARBOR, RESTRICTED, SHIELD_ENGAGED, DUEL_COMBAT, BREACHED).")
        val reason = runCatching { ZoneStateReason.valueOf(rawReason.uppercase()) }.getOrNull()
            ?: return failSync(player, "유효하지 않은 사유입니다 (MANUAL, DUEL, WAR_SHIELD_TIMER, ADMIN_OVERRIDE).")
        val handle = DatabaseManager.handleOrNull() ?: return failSync(player, "데이터베이스가 준비되지 않았습니다.")
        val isAdmin = ZoneEnforcementController.isZoneAdmin(player)
        val server = source.server
        val actorUuid = player.uuid

        return launchZoneWrite(
            server = server,
            player = player,
            errorLog = "Failed to transition operational state on zone $key",
            errorUserMessage = "구역 상태 전환 중 오류가 발생했습니다."
        ) {
            ZoneRuntime.createService(handle).transitionOperationalState(
                actorUuid = actorUuid,
                isAdmin = isAdmin,
                zoneId = zone.zoneId,
                targetState = state,
                reason = reason,
                duration = minutes?.let { Duration.ofMinutes(it.toLong()) }
            )
        }
    }

    private fun handleShield(
        source: CommandSourceStack,
        key: String,
        dayMask: Int,
        startMinuteUtc: Int,
        durationMinutes: Int
    ): Int {
        val player = source.playerOrException
        val zone = ZoneRuntime.snapshotCache.snapshot().zoneByKey(key)
            ?: return failSync(player, "구역 '$key'을(를) 찾을 수 없습니다.")
        val handle = DatabaseManager.handleOrNull() ?: return failSync(player, "데이터베이스가 준비되지 않았습니다.")
        val isAdmin = ZoneEnforcementController.isZoneAdmin(player)
        val server = source.server
        val actorUuid = player.uuid

        return launchZoneWrite(
            server = server,
            player = player,
            errorLog = "Failed to schedule shield window for zone $key",
            errorUserMessage = "방어막 시간대 예약 중 오류가 발생했습니다."
        ) {
            ZoneRuntime.createService(handle).scheduleShieldWindow(
                actorUuid = actorUuid,
                isAdmin = isAdmin,
                zoneId = zone.zoneId,
                dayMask = dayMask,
                startMinuteUtc = startMinuteUtc,
                durationMinutes = durationMinutes
            )
        }
    }

    private fun parseShieldDayMask(raw: String): Int? {
        val trimmed = raw.trim().lowercase()
        when (trimmed) {
            "daily", "all", "everyday", "매일" -> return 127
            "weekdays", "weekday", "평일" -> return 62 // Mon(2)+Tue(4)+Wed(8)+Thu(16)+Fri(32)
            "weekend", "weekends", "주말" -> return 65 // Sun(1)+Sat(64)
        }
        trimmed.toIntOrNull()?.let { num ->
            return if (num in 1..127) num else null
        }
        var mask = 0
        for (token in trimmed.split(',')) {
            val bit = when (token.trim()) {
                "sun", "sunday", "일" -> 1
                "mon", "monday", "월" -> 2
                "tue", "tuesday", "화" -> 4
                "wed", "wednesday", "수" -> 8
                "thu", "thursday", "목" -> 16
                "fri", "friday", "금" -> 32
                "sat", "saturday", "토" -> 64
                else -> return null
            }
            mask = mask or bit
        }
        return mask.takeIf { it in 1..127 }
    }

    private fun parseShieldStartMinute(raw: String): Int? {
        val trimmed = raw.trim()
        trimmed.toIntOrNull()?.let { m ->
            return if (m in 0..1439) m else null
        }
        val parts = trimmed.split(':')
        if (parts.size != 2) return null
        val hour = parts[0].toIntOrNull() ?: return null
        val min = parts[1].toIntOrNull() ?: return null
        if (hour !in 0..23 || min !in 0..59) return null
        return hour * 60 + min
    }

    private fun formatDayMask(mask: Int): String {
        if (mask == 127) return "매일"
        if (mask == 62) return "평일(월~금)"
        if (mask == 65) return "주말(토·일)"
        val labels = listOf(1 to "일", 2 to "월", 4 to "화", 8 to "수", 16 to "목", 32 to "금", 64 to "토")
        return labels.filter { (bit, _) -> (mask and bit) != 0 }.joinToString(",") { it.second }.ifEmpty { "미설정" }
    }

    private fun handleShieldScheduleHuman(
        source: CommandSourceStack,
        key: String,
        rawDays: String,
        rawHhmm: String,
        durationMinutes: Int
    ): Int {
        val player = source.playerOrException
        val dayMask = parseShieldDayMask(rawDays)
            ?: return failSync(player, "요일 형식이 올바르지 않습니다. (예: daily, weekdays, weekend, mon,wed,fri)")
        val startMinute = parseShieldStartMinute(rawHhmm)
            ?: return failSync(player, "시각 형식은 00:00 ~ 23:59 (UTC) 또는 0~1439여야 합니다.")
        return handleShield(source, key, dayMask, startMinute, durationMinutes)
    }

    private fun handleShieldStatus(source: CommandSourceStack, key: String): Int {
        val player = source.playerOrException
        val snapshot = ZoneRuntime.snapshotCache.snapshot()
        val zone = snapshot.zoneByKey(key)
            ?: return failSync(player, "구역 '$key'을(를) 찾을 수 없습니다.")
        val root = ZoneRuntime.shieldCombatEngine.resolveShieldRoot(zone, snapshot)
        val schedule = snapshot.shieldSchedulesByZone[root.zoneId]
            ?: return failSync(player, "구역 '${root.zoneKey}'에는 플라즈마 방어막 일정이 설정되지 않았습니다.")
        val now = Instant.now()
        val state = ZoneRuntime.policyEvaluator.effectiveOperationalState(root, snapshot, now)
        val liveHp = ZoneRuntime.shieldCombatEngine.currentHp(root.zoneId)
        val maxHp = ZoneRuntime.shieldCombatEngine.maxHp(root.zoneId).coerceAtLeast(1L)
        val pct = (liveHp * 100L / maxHp).coerceIn(0L, 100L)
        val minReboot = ZoneShieldEvaluator.minRebootHp(schedule.shieldMaxHp)

        player.sendSystemMessage(
            Component.literal("=== ${root.displayName} [${root.zoneKey}] 플라즈마 방어막 상태 ===").withStyle(ChatFormatting.AQUA)
        )
        player.sendSystemMessage(
            Component.literal(
                " - 운용 상태: ${operationalStateLabel(state)} | 무적 보호: ${if (schedule.shieldInvulnerable) "활성 (과충전)" else "비활성"}"
            ).withStyle(ChatFormatting.WHITE)
        )
        player.sendSystemMessage(
            Component.literal(
                " - 방어막 내구도: $liveHp / ${schedule.shieldMaxHp} ($pct%) | 재가동 최소 요구: $minReboot (25%)"
            ).withStyle(ChatFormatting.BLUE)
        )
        val lockedUntil = schedule.shieldRebootLockedUntil
        if (lockedUntil != null && now.isBefore(lockedUntil)) {
            val remSec = Duration.between(now, lockedUntil).seconds.coerceAtLeast(1L)
            player.sendSystemMessage(
                Component.literal(" - 과부하 재가동 대기: ${remSec}초 남음").withStyle(ChatFormatting.RED)
            )
        }
        val effectiveWindow = prd.minecraft.suit.zone.ZoneShieldEvaluator.effectiveWindowAt(schedule, now)
        player.sendSystemMessage(
            Component.literal(
                " - 취약 시간대: ${formatDayMask(effectiveWindow.dayMask)}, ${formatMinuteUtc(effectiveWindow.startMinuteUtc)} UTC (${effectiveWindow.durationMinutes}분간)"
            ).withStyle(ChatFormatting.YELLOW)
        )
        val pEff = schedule.pendingEffectiveAt
        val pStart = schedule.pendingStartMinuteUtc
        val pDur = schedule.pendingDurationMinutes
        if (pEff != null && now.isBefore(pEff) && pStart != null && pDur != null) {
            val remainHrs = Duration.between(now, pEff).toHours().coerceAtLeast(1L)
            val pDays = schedule.pendingDayMask?.let { formatDayMask(it) } ?: "유지"
            player.sendSystemMessage(
                Component.literal(
                    " - 예약된 시간대 변경: $pDays, ${formatMinuteUtc(pStart)} UTC (${pDur}분간) — 약 ${remainHrs}시간 후 적용"
                ).withStyle(ChatFormatting.GRAY)
            )
        }
        return 1
    }

    private fun handleShieldRecharge(source: CommandSourceStack, key: String, requestedHp: Long): Int {
        val player = source.playerOrException
        val snapshot = ZoneRuntime.snapshotCache.snapshot()
        val zone = snapshot.zoneByKey(key)
            ?: return failSync(player, "구역 '$key'을(를) 찾을 수 없습니다.")
        val root = ZoneRuntime.shieldCombatEngine.resolveShieldRoot(zone, snapshot)
        val handle = DatabaseManager.handleOrNull() ?: return failSync(player, "데이터베이스가 준비되지 않았습니다.")
        val isAdmin = ZoneEnforcementController.isZoneAdmin(player)
        val server = source.server
        val actorUuid = player.uuid
        val costProvider = ZoneRuntime.shieldBatteryCostProvider

        return launchZoneWrite(
            server = server,
            player = player,
            errorLog = "Failed to recharge shield battery for zone ${root.zoneKey}",
            errorUserMessage = "실드 배터리 충전 중 오류가 발생했습니다.",
            onResult = { srv, p, res ->
                val runtime = ServerSessionGuard.minecraftRuntime(srv)
                ServerSessionGuard.runOnValidatedSession(runtime, actorUuid, p) { livePlayer ->
                    val color = if (res.success) ChatFormatting.AQUA else ChatFormatting.RED
                    livePlayer.sendSystemMessage(Component.literal("[Zone] ${res.message}").withStyle(color))
                    if (res.success && res.data?.rebootedState != null) {
                        livePlayer.level().playSound(
                            null, livePlayer.x, livePlayer.y, livePlayer.z,
                            SoundEvents.BEACON_ACTIVATE, SoundSource.BLOCKS, 1.2f, 1.1f
                        )
                    }
                }
            }
        ) {
            ZoneRuntime.createService(handle).rechargeShieldBattery(
                actorUuid = actorUuid,
                isAdmin = isAdmin,
                zoneId = root.zoneId,
                requestedHp = requestedHp,
                costProvider = costProvider
            )
        }
    }

    private fun handleShieldConfig(
        source: CommandSourceStack,
        key: String,
        maxHp: Long,
        invulnerable: Boolean
    ): Int {
        val player = source.playerOrException
        val snapshot = ZoneRuntime.snapshotCache.snapshot()
        val zone = snapshot.zoneByKey(key)
            ?: return failSync(player, "구역 '$key'을(를) 찾을 수 없습니다.")
        val root = ZoneRuntime.shieldCombatEngine.resolveShieldRoot(zone, snapshot)
        val handle = DatabaseManager.handleOrNull() ?: return failSync(player, "데이터베이스가 준비되지 않았습니다.")
        val isAdmin = ZoneEnforcementController.isZoneAdmin(player)
        val server = source.server
        val actorUuid = player.uuid

        return launchZoneWrite(
            server = server,
            player = player,
            errorLog = "Failed to configure shield params for zone ${root.zoneKey}",
            errorUserMessage = "방어막 구성 변경 중 오류가 발생했습니다."
        ) {
            ZoneRuntime.createService(handle).configureShieldParams(
                actorUuid = actorUuid,
                isAdmin = isAdmin,
                zoneId = root.zoneId,
                maxHp = maxHp,
                currentHp = maxHp,
                invulnerable = invulnerable
            )
        }
    }

    private fun formatMinuteUtc(minuteOfDay: Int): String {
        val clamped = minuteOfDay.coerceIn(0, 1439)
        return String.format("%02d:%02d", clamped / 60, clamped % 60)
    }

    private fun handleLeaseGrant(
        source: CommandSourceStack,
        key: String,
        target: ServerPlayer,
        rawLeaseType: String,
        minutes: Int,
        graceMinutes: Int?
    ): Int {
        val player = source.playerOrException
        val zone = ZoneRuntime.snapshotCache.snapshot().zoneByKey(key)
            ?: return failSync(player, "구역 '$key'을(를) 찾을 수 없습니다.")
        val leaseType = runCatching { LeaseType.valueOf(rawLeaseType.uppercase()) }.getOrNull()
            ?: return failSync(player, "유효하지 않은 임대 유형입니다 (BOARDING_PASS, CABIN_LEASE, DOCK_LEASE).")
        val handle = DatabaseManager.handleOrNull() ?: return failSync(player, "데이터베이스가 준비되지 않았습니다.")
        val isAdmin = ZoneEnforcementController.isZoneAdmin(player)
        val server = source.server
        val actorUuid = player.uuid
        val targetUuid = target.uuid
        val grace = graceMinutes?.let { Duration.ofMinutes(it.toLong()) }
            ?: if (leaseType.isExclusiveSubzoneLease()) prd.minecraft.suit.zone.ZoneService.DEFAULT_EVICTION_GRACE else Duration.ZERO

        return launchZoneWrite(
            server = server,
            player = player,
            errorLog = "Failed to grant lease on zone $key",
            errorUserMessage = "임대/승선권 발급 중 오류가 발생했습니다.",
            onResult = { srv, p, res ->
                val detail = if (res.success && res.data != null) "${res.message} (leaseId=${res.data.leaseId})" else res.message
                sendValidatedMessage(srv, p, res.success, detail)
            }
        ) {
            ZoneRuntime.createService(handle).grantLease(
                actorUuid = actorUuid,
                isAdmin = isAdmin,
                zoneId = zone.zoneId,
                tenantUuid = targetUuid,
                leaseType = leaseType,
                duration = Duration.ofMinutes(minutes.toLong()),
                graceDuration = grace
            )
        }
    }

    private fun handleLeaseRevoke(source: CommandSourceStack, rawLeaseId: String): Int {
        val player = source.playerOrException
        val leaseId = runCatching { UUID.fromString(rawLeaseId) }.getOrNull()
            ?: return failSync(player, "유효한 leaseId UUID가 아닙니다.")
        val handle = DatabaseManager.handleOrNull() ?: return failSync(player, "데이터베이스가 준비되지 않았습니다.")
        val isAdmin = ZoneEnforcementController.isZoneAdmin(player)
        val server = source.server
        val actorUuid = player.uuid

        return launchZoneWrite(
            server = server,
            player = player,
            errorLog = "Failed to revoke lease $leaseId",
            errorUserMessage = "임대 해지 중 오류가 발생했습니다."
        ) {
            ZoneRuntime.createService(handle).revokeLease(actorUuid, isAdmin, leaseId)
        }
    }

    private fun handleBan(
        source: CommandSourceStack,
        key: String,
        target: ServerPlayer,
        minutes: Int?,
        reason: String
    ): Int {
        val player = source.playerOrException
        val zone = ZoneRuntime.snapshotCache.snapshot().zoneByKey(key)
            ?: return failSync(player, "구역 '$key'을(를) 찾을 수 없습니다.")
        val handle = DatabaseManager.handleOrNull() ?: return failSync(player, "데이터베이스가 준비되지 않았습니다.")
        val isAdmin = ZoneEnforcementController.isZoneAdmin(player)
        val server = source.server
        val actorUuid = player.uuid
        val targetUuid = target.uuid

        return launchZoneWrite(
            server = server,
            player = player,
            errorLog = "Failed to ban player $targetUuid from zone $key",
            errorUserMessage = "출입 금지 설정 중 오류가 발생했습니다."
        ) {
            ZoneRuntime.createService(handle).banPlayer(
                actorUuid = actorUuid,
                isAdmin = isAdmin,
                zoneId = zone.zoneId,
                targetUserUuid = targetUuid,
                reason = reason,
                duration = minutes?.let { Duration.ofMinutes(it.toLong()) }
            )
        }
    }

    private fun handleUnban(source: CommandSourceStack, key: String, target: ServerPlayer): Int {
        val player = source.playerOrException
        val zone = ZoneRuntime.snapshotCache.snapshot().zoneByKey(key)
            ?: return failSync(player, "구역 '$key'을(를) 찾을 수 없습니다.")
        val handle = DatabaseManager.handleOrNull() ?: return failSync(player, "데이터베이스가 준비되지 않았습니다.")
        val isAdmin = ZoneEnforcementController.isZoneAdmin(player)
        val server = source.server
        val actorUuid = player.uuid
        val targetUuid = target.uuid

        return launchZoneWrite(
            server = server,
            player = player,
            errorLog = "Failed to unban player $targetUuid from zone $key",
            errorUserMessage = "출입 금지 해제 중 오류가 발생했습니다."
        ) {
            ZoneRuntime.createService(handle).unbanPlayer(actorUuid, isAdmin, zone.zoneId, targetUuid)
        }
    }

    private inline fun <T> launchZoneWrite(
        server: net.minecraft.server.MinecraftServer,
        player: ServerPlayer,
        errorLog: String,
        errorUserMessage: String,
        crossinline onResult: (net.minecraft.server.MinecraftServer, ServerPlayer, prd.minecraft.suit.zone.ZoneActionResult<T>) -> Unit = { s, p, r ->
            sendValidatedMessage(s, p, r.success, r.message)
        },
        crossinline block: suspend () -> prd.minecraft.suit.zone.ZoneActionResult<T>
    ): Int {
        if (SuitCoreRuntime.isShuttingDown) {
            return failSync(player, "서버가 종료 중이어서 구역 변경을 처리할 수 없습니다.")
        }
        val remainingMs = cooldown.tryAcquire(player.uuid)
        if (remainingMs > 0L) {
            return failSync(player, "잠시 후 다시 시도하세요. (${(remainingMs + 999L) / 1000L}초 대기)")
        }
        SuitCoreRuntime.ioScope.launch {
            val res = try {
                block()
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error(errorLog, ex)
                prd.minecraft.suit.zone.ZoneActionResult.fail(errorUserMessage)
            }
            onResult(server, player, res)
        }
        return 1
    }

    private fun failSync(player: ServerPlayer, message: String): Int {
        player.sendSystemMessage(Component.literal("[Zone] $message").withStyle(ChatFormatting.RED))
        return 0
    }

    private fun sendValidatedMessage(server: net.minecraft.server.MinecraftServer, player: ServerPlayer, success: Boolean, message: String) {
        val runtime = ServerSessionGuard.minecraftRuntime(server)
        ServerSessionGuard.runOnValidatedSession(runtime, player.uuid, player) { livePlayer ->
            val color = if (success) ChatFormatting.GREEN else ChatFormatting.RED
            livePlayer.sendSystemMessage(Component.literal("[Zone] $message").withStyle(color))
        }
    }
}
