package prd.minecraft.suit.command

import com.mojang.brigadier.CommandDispatcher
import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import kotlinx.coroutines.launch
import net.minecraft.ChatFormatting
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.commands.arguments.EntityArgument
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerPlayer
import prd.minecraft.suit.Suit
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.social.SocialRuntime
import prd.minecraft.suit.thread.ServerSessionGuard
import prd.minecraft.suit.world.ZoneEnforcementController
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
import prd.minecraft.suit.zone.ZoneStateReason
import prd.minecraft.suit.zone.ZoneType
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Unified `/zone` command suite for players, guild `ZONE_MANAGE` officers, and server administrators (`ADR-016`).
 * Strictly enforces `INV-IDN-001` (server-side authenticated UUID), `INV-THR-001` (`Suit.ioScope`),
 * and `INV-THR-002`/`INV-THR-003` (`ServerSessionGuard` validated server-thread feedback).
 */
object ZoneCommand {
    fun register(dispatcher: CommandDispatcher<CommandSourceStack>) {
        val root = Commands.literal("zone")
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
            )
            .then(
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
            )
            .then(
                Commands.literal("delete")
                    .then(
                        Commands.argument("key", StringArgumentType.word())
                            .executes { ctx -> handleDelete(ctx.source, StringArgumentType.getString(ctx, "key")) }
                    )
            )
            .then(
                Commands.literal("flag")
                    .then(
                        Commands.argument("key", StringArgumentType.word())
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
                            .then(
                                Commands.argument("subjectType", StringArgumentType.word())
                                    .then(
                                        Commands.argument("target", StringArgumentType.word())
                                            .then(
                                                Commands.argument("permissions", StringArgumentType.word())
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
                Commands.literal("state")
                    .then(
                        Commands.argument("key", StringArgumentType.word())
                            .then(
                                Commands.argument("state", StringArgumentType.word())
                                    .executes { ctx ->
                                        handleState(
                                            ctx.source,
                                            StringArgumentType.getString(ctx, "key"),
                                            StringArgumentType.getString(ctx, "state"),
                                            "MANUAL",
                                            null
                                        )
                                    }
                                    .then(
                                        Commands.argument("reason", StringArgumentType.word())
                                            .executes { ctx ->
                                                handleState(
                                                    ctx.source,
                                                    StringArgumentType.getString(ctx, "key"),
                                                    StringArgumentType.getString(ctx, "state"),
                                                    StringArgumentType.getString(ctx, "reason"),
                                                    null
                                                )
                                            }
                                            .then(
                                                Commands.argument("minutes", IntegerArgumentType.integer(1, 10080))
                                                    .executes { ctx ->
                                                        handleState(
                                                            ctx.source,
                                                            StringArgumentType.getString(ctx, "key"),
                                                            StringArgumentType.getString(ctx, "state"),
                                                            StringArgumentType.getString(ctx, "reason"),
                                                            IntegerArgumentType.getInteger(ctx, "minutes")
                                                        )
                                                    }
                                            )
                                    )
                            )
                    )
            )
            .then(
                Commands.literal("shield")
                    .then(
                        Commands.argument("key", StringArgumentType.word())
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
                            .then(
                                Commands.argument("player", EntityArgument.player())
                                    .executes { ctx ->
                                        handleUnban(ctx.source, StringArgumentType.getString(ctx, "key"), EntityArgument.getPlayer(ctx, "player"))
                                    }
                            )
                    )
            )

        dispatcher.register(root)
    }

    private fun handleInfo(source: CommandSourceStack): Int {
        val player = source.playerOrException
        val dimId = player.level().dimension().identifier().toString()
        val now = Instant.now()
        val snapshot = ZoneRuntime.snapshotCache.snapshot()
        val zones = ZoneRuntime.policyEvaluator.zonesAt(dimId, player.x, player.y, player.z)
        if (zones.isEmpty()) {
            player.sendSystemMessage(Component.literal("[Zone] 현재 위치는 미등록 무법지대(Wilderness)입니다.").withStyle(ChatFormatting.GRAY))
            return 1
        }
        player.sendSystemMessage(Component.literal("=== 현재 위치 보호구역 (${zones.size}계층) ===").withStyle(ChatFormatting.AQUA))
        for (zone in zones) {
            val state = ZoneRuntime.policyEvaluator.effectiveOperationalState(zone, snapshot, now)
            val roleSuffix = zone.subzoneRole?.let { " / ${it.name}" } ?: ""
            player.sendSystemMessage(
                Component.literal(
                    " - [${zone.zoneKey}] ${zone.displayName} (${zone.zoneType.name}$roleSuffix, prio=${zone.priority}, state=${state.name})"
                ).withStyle(ChatFormatting.WHITE)
            )
        }
        val suitPolicy = ZoneRuntime.policyEvaluator.evaluateSuitPolicy(
            player.uuid, dimId, player.x, player.y, player.z, ZoneEnforcementController.isZoneAdmin(player), now
        )
        player.sendSystemMessage(
            Component.literal(
                "   슈트 정책: 비행=${suitPolicy.flightAllowed} | 전투모드=${suitPolicy.combatModeAllowed} | 무기고=${suitPolicy.armoryStationAllowed}"
            ).withStyle(ChatFormatting.YELLOW)
        )
        return 1
    }

    private fun handleList(source: CommandSourceStack): Int {
        val player = source.playerOrException
        val dimId = player.level().dimension().identifier().toString()
        val zones = ZoneRuntime.snapshotCache.snapshot().zonesById.values
            .filter { it.dimensionId == dimId }
            .sortedByDescending { it.priority }
        if (zones.isEmpty()) {
            player.sendSystemMessage(Component.literal("[Zone] 현재 차원($dimId)에 등록된 DB 구역이 없습니다.").withStyle(ChatFormatting.GRAY))
            return 1
        }
        player.sendSystemMessage(Component.literal("=== $dimId 구역 목록 (${zones.size}) ===").withStyle(ChatFormatting.AQUA))
        for (z in zones.take(25)) {
            player.sendSystemMessage(
                Component.literal(" - ${z.zoneKey} (${z.zoneType.name}, prio=${z.priority}, state=${z.operationalState.name})")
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

        Suit.ioScope.launch {
            val res = runCatching {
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
            }.getOrElse { ex ->
                Suit.logger.error("Failed to create zone {}", key, ex)
                prd.minecraft.suit.zone.ZoneActionResult.fail("구역 생성 중 오류가 발생했습니다.")
            }
            sendValidatedMessage(server, player, res.success, res.message)
        }
        return 1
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

        Suit.ioScope.launch {
            val res = runCatching {
                ZoneRuntime.createService(handle).createSubzone(
                    actorUuid = actorUuid,
                    isAdmin = isAdmin,
                    parentZoneId = parent.zoneId,
                    rawZoneKey = key,
                    rawDisplayName = key,
                    subzoneRole = role,
                    bounds = bounds
                )
            }.getOrElse { ex ->
                Suit.logger.error("Failed to create subzone {}", key, ex)
                prd.minecraft.suit.zone.ZoneActionResult.fail("하위 구역 생성 중 오류가 발생했습니다.")
            }
            sendValidatedMessage(server, player, res.success, res.message)
        }
        return 1
    }

    private fun handleDelete(source: CommandSourceStack, key: String): Int {
        val player = source.playerOrException
        val zone = ZoneRuntime.snapshotCache.snapshot().zoneByKey(key)
            ?: return failSync(player, "구역 '$key'을(를) 찾을 수 없습니다.")
        val handle = DatabaseManager.handleOrNull() ?: return failSync(player, "데이터베이스가 준비되지 않았습니다.")
        val isAdmin = ZoneEnforcementController.isZoneAdmin(player)
        val server = source.server
        val actorUuid = player.uuid

        Suit.ioScope.launch {
            val res = runCatching { ZoneRuntime.createService(handle).deleteZone(actorUuid, isAdmin, zone.zoneId) }
                .getOrElse { prd.minecraft.suit.zone.ZoneActionResult.fail("구역 삭제 중 오류가 발생했습니다.") }
            sendValidatedMessage(server, player, res.success, res.message)
        }
        return 1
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

        Suit.ioScope.launch {
            val res = runCatching { ZoneRuntime.createService(handle).setFlag(actorUuid, isAdmin, zone.zoneId, flag, value) }
                .getOrElse { prd.minecraft.suit.zone.ZoneActionResult.fail("플래그 설정 중 오류가 발생했습니다.") }
            sendValidatedMessage(server, player, res.success, res.message)
        }
        return 1
    }

    internal fun parsePermissionMask(rawPermissions: String): Long? {
        val tokens = rawPermissions.split(',').map { it.trim().uppercase() }.filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return null
        var mask = 0L
        for (token in tokens) {
            if (token == "ALL") {
                mask = ZonePermission.ALL_MASK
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
            return failSync(player, "GUILD_ROLE ACL은 길드 역할 ID 지정이 필요하여 API/GUI로 관리합니다.")
        }
        val mask = parsePermissionMask(rawPermissions)
            ?: return failSync(player, "유효한 권한 목록을 콤마로 입력하세요 (ENTRY,BUILD,CONTAINER,INTERACT,COMBAT_BYPASS,MANAGE,ARMORY,ALL).")
        val effect = runCatching { AclEffect.valueOf(rawEffect.uppercase()) }.getOrNull()
            ?: return failSync(player, "효과는 ALLOW 또는 DENY여야 합니다.")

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

        Suit.ioScope.launch {
            val res = runCatching {
                ZoneRuntime.createService(handle).setAcl(
                    actorUuid = actorUuid,
                    isAdmin = isAdmin,
                    zoneId = zone.zoneId,
                    subjectType = subjectType,
                    subjectId = subjectId,
                    subjectSubId = null,
                    permissionsMask = mask,
                    effect = effect
                )
            }.getOrElse { prd.minecraft.suit.zone.ZoneActionResult.fail("구역 ACL 설정 중 오류가 발생했습니다.") }
            sendValidatedMessage(server, player, res.success, res.message)
        }
        return 1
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
            ?: return failSync(player, "유효하지 않은 상태입니다 (SAFE_HARBOR, RESTRICTED, DUEL_COMBAT, BREACHED).")
        val reason = runCatching { ZoneStateReason.valueOf(rawReason.uppercase()) }.getOrNull()
            ?: return failSync(player, "유효하지 않은 사유입니다 (MANUAL, DUEL, WAR_SHIELD_TIMER, ADMIN_OVERRIDE).")
        val handle = DatabaseManager.handleOrNull() ?: return failSync(player, "데이터베이스가 준비되지 않았습니다.")
        val isAdmin = ZoneEnforcementController.isZoneAdmin(player)
        val server = source.server
        val actorUuid = player.uuid

        Suit.ioScope.launch {
            val res = runCatching {
                ZoneRuntime.createService(handle).transitionOperationalState(
                    actorUuid = actorUuid,
                    isAdmin = isAdmin,
                    zoneId = zone.zoneId,
                    targetState = state,
                    reason = reason,
                    duration = minutes?.let { Duration.ofMinutes(it.toLong()) }
                )
            }.getOrElse { prd.minecraft.suit.zone.ZoneActionResult.fail("구역 상태 전환 중 오류가 발생했습니다.") }
            sendValidatedMessage(server, player, res.success, res.message)
        }
        return 1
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

        Suit.ioScope.launch {
            val res = runCatching {
                ZoneRuntime.createService(handle).scheduleShieldWindow(
                    actorUuid = actorUuid,
                    isAdmin = isAdmin,
                    zoneId = zone.zoneId,
                    dayMask = dayMask,
                    startMinuteUtc = startMinuteUtc,
                    durationMinutes = durationMinutes
                )
            }.getOrElse { prd.minecraft.suit.zone.ZoneActionResult.fail("방어막 시간대 예약 중 오류가 발생했습니다.") }
            sendValidatedMessage(server, player, res.success, res.message)
        }
        return 1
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

        Suit.ioScope.launch {
            val res = runCatching {
                ZoneRuntime.createService(handle).grantLease(
                    actorUuid = actorUuid,
                    isAdmin = isAdmin,
                    zoneId = zone.zoneId,
                    tenantUuid = targetUuid,
                    leaseType = leaseType,
                    duration = Duration.ofMinutes(minutes.toLong()),
                    graceDuration = grace
                )
            }.getOrElse { prd.minecraft.suit.zone.ZoneActionResult.fail("임대/승선권 발급 중 오류가 발생했습니다.") }
            val detail = if (res.success && res.data != null) "${res.message} (leaseId=${res.data!!.leaseId})" else res.message
            sendValidatedMessage(server, player, res.success, detail)
        }
        return 1
    }

    private fun handleLeaseRevoke(source: CommandSourceStack, rawLeaseId: String): Int {
        val player = source.playerOrException
        val leaseId = runCatching { UUID.fromString(rawLeaseId) }.getOrNull()
            ?: return failSync(player, "유효한 leaseId UUID가 아닙니다.")
        val handle = DatabaseManager.handleOrNull() ?: return failSync(player, "데이터베이스가 준비되지 않았습니다.")
        val isAdmin = ZoneEnforcementController.isZoneAdmin(player)
        val server = source.server
        val actorUuid = player.uuid

        Suit.ioScope.launch {
            val res = runCatching { ZoneRuntime.createService(handle).revokeLease(actorUuid, isAdmin, leaseId) }
                .getOrElse { prd.minecraft.suit.zone.ZoneActionResult.fail("임대 해지 중 오류가 발생했습니다.") }
            sendValidatedMessage(server, player, res.success, res.message)
        }
        return 1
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

        Suit.ioScope.launch {
            val res = runCatching {
                ZoneRuntime.createService(handle).banPlayer(
                    actorUuid = actorUuid,
                    isAdmin = isAdmin,
                    zoneId = zone.zoneId,
                    targetUserUuid = targetUuid,
                    reason = reason,
                    duration = minutes?.let { Duration.ofMinutes(it.toLong()) }
                )
            }.getOrElse { prd.minecraft.suit.zone.ZoneActionResult.fail("출입 금지 설정 중 오류가 발생했습니다.") }
            sendValidatedMessage(server, player, res.success, res.message)
        }
        return 1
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

        Suit.ioScope.launch {
            val res = runCatching {
                ZoneRuntime.createService(handle).unbanPlayer(actorUuid, isAdmin, zone.zoneId, targetUuid)
            }.getOrElse { prd.minecraft.suit.zone.ZoneActionResult.fail("출입 금지 해제 중 오류가 발생했습니다.") }
            sendValidatedMessage(server, player, res.success, res.message)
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
