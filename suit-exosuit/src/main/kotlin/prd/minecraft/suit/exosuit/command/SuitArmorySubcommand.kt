package prd.minecraft.suit.exosuit.command

import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.LiteralArgumentBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.minecraft.ChatFormatting
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.network.chat.Component
import net.minecraft.world.item.ItemStack
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.config.ParameterAccessTier
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.command.SuitCommandAuthz
import prd.minecraft.suit.core.inventory.InventoryDelivery
import prd.minecraft.suit.core.module.SuitResearchApi
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.exosuit.ArmoryCommitCoordinator
import prd.minecraft.suit.exosuit.SuitArmoryService
import prd.minecraft.suit.exosuit.SuitCoreItem
import prd.minecraft.suit.exosuit.SuitItems
import prd.minecraft.suit.exosuit.SuitPartCatalog
import prd.minecraft.suit.exosuit.SuitPartItem
import prd.minecraft.suit.exosuit.SuitPartRegistry
import prd.minecraft.suit.exosuit.SuitPartSlot
import prd.minecraft.suit.exosuit.SuitService
import prd.minecraft.suit.exosuit.SuitSlotLimits
import prd.minecraft.suit.exosuit.SuitWeaponController
import prd.minecraft.suit.exosuit.gui.SuitArmoryGui
import prd.minecraft.suit.exosuit.starterCoreDefaultGrants
import prd.minecraft.suit.exosuit.starterCorePartId
import prd.minecraft.suit.exosuit.starterCoreRequiredResearchNode
import prd.minecraft.suit.thread.ServerSessionGuard

/**
 * `/suit` armory/part subcommands (`ADR-023`):
 * - Players: `/suit core list|buy`, `/suit part list`
 * - Ops: `/ops suit armory give`, `/ops suit core mint`, `/ops suit part give|reload|export|import`
 * - Dev: `/suitdev suit armory|fire|tactical`
 */
object SuitArmorySubcommand {
    private fun isOperator(source: CommandSourceStack): Boolean =
        prd.minecraft.suit.core.command.SuitCommandAuthz.isAdmin(source)

    fun buildCore(): LiteralArgumentBuilder<CommandSourceStack> =
        Commands.literal("core")
            .then(
                Commands.literal("list")
                    .executes { ctx -> listCores(ctx.source) }
            )
            .then(
                Commands.literal("buy")
                    .executes { ctx -> buyCore(ctx.source, SuitPartCatalog.CORE_STANDARD_MK1_ID) }
                    .then(
                        Commands.argument("corePartId", StringArgumentType.word())
                            .suggests { _, builder ->
                                prd.minecraft.suit.core.command.SuitCommandAuthz.suggestMatches(
                                    builder,
                                    SuitPartRegistry.activePartsBySlot(SuitPartSlot.CORE).map { it.partId }
                                )
                            }
                            .executes { ctx ->
                                buyCore(ctx.source, StringArgumentType.getString(ctx, "corePartId"))
                            }
                    )
            )

    fun buildPart(): LiteralArgumentBuilder<CommandSourceStack> =
        Commands.literal("part")
            .then(
                Commands.literal("list")
                    .executes { ctx -> listParts(ctx.source, null) }
                    .then(
                        Commands.argument("slot", StringArgumentType.word())
                            .suggests { _, builder ->
                                prd.minecraft.suit.core.command.SuitCommandAuthz.suggestMatches(
                                    builder,
                                    SuitPartSlot.entries.filter { it != SuitPartSlot.CORE }.map { it.name.lowercase() }
                                )
                            }
                            .executes { ctx ->
                                listParts(ctx.source, StringArgumentType.getString(ctx, "slot"))
                            }
                    )
            )

    /**
     * OP-only direct Armory Workbench open (`REQ-3A1-005`).
     * Regular players must interact with a world [prd.minecraft.suit.exosuit.ArmoryStationBlock].
     */
    fun buildArmory(): LiteralArgumentBuilder<CommandSourceStack> =
        Commands.literal("armory")
            .requires(::isOperator)
            .executes { ctx ->
                val player = ctx.source.playerOrException
                SuitArmoryGui.open(player)
                1
            }

    fun buildFire(): LiteralArgumentBuilder<CommandSourceStack> =
        Commands.literal("fire")
            .requires(::isOperator)
            .executes { ctx ->
                val player = ctx.source.playerOrException
                if (SuitWeaponController.tryFireMuzzle(player)) 1 else 0
            }

    fun buildTactical(): LiteralArgumentBuilder<CommandSourceStack> =
        Commands.literal("tactical")
            .requires(::isOperator)
            .then(
                Commands.argument("slot", IntegerArgumentType.integer(1, SuitSlotLimits.MAX_TACTICAL_SLOTS))
                    .executes { ctx ->
                        val player = ctx.source.playerOrException
                        val slot = IntegerArgumentType.getInteger(ctx, "slot")
                        if (SuitWeaponController.tryActivateTactical(player, slot)) 1 else 0
                    }
            )

    fun buildAdminArmory(): LiteralArgumentBuilder<CommandSourceStack> =
        Commands.literal("armory")
            .then(
                Commands.literal("give")
                    .executes { ctx -> adminGiveArmoryStation(ctx.source) }
            )

    fun buildAdminCore(): LiteralArgumentBuilder<CommandSourceStack> =
        Commands.literal("core")
            .then(
                Commands.literal("mint")
                    .executes { ctx -> adminMintCore(ctx.source, SuitPartCatalog.CORE_STANDARD_MK1_ID) }
                    .then(
                        Commands.argument("corePartId", StringArgumentType.word())
                            .executes { ctx ->
                                adminMintCore(ctx.source, StringArgumentType.getString(ctx, "corePartId"))
                            }
                    )
            )

    fun buildAdminPart(): LiteralArgumentBuilder<CommandSourceStack> =
        Commands.literal("part")
            .then(
                Commands.literal("give")
                    .then(
                        Commands.argument("partId", StringArgumentType.word())
                            .executes { ctx ->
                                adminGivePart(ctx.source, StringArgumentType.getString(ctx, "partId"), 1)
                            }
                            .then(
                                Commands.argument("count", IntegerArgumentType.integer(1, 16))
                                    .executes { ctx ->
                                        adminGivePart(
                                            ctx.source,
                                            StringArgumentType.getString(ctx, "partId"),
                                            IntegerArgumentType.getInteger(ctx, "count")
                                        )
                                    }
                            )
                    )
            )
            .then(
                Commands.literal("reload")
                    .executes { ctx -> adminReloadParts(ctx.source) }
            )
            .then(
                Commands.literal("export")
                    .then(
                        Commands.argument("partId", StringArgumentType.word())
                            .executes { ctx ->
                                adminExportPart(ctx.source, StringArgumentType.getString(ctx, "partId"))
                            }
                    )
            )
            .then(
                Commands.literal("import")
                    .then(
                        Commands.argument("json", StringArgumentType.greedyString())
                            .executes { ctx ->
                                adminImportPart(ctx.source, StringArgumentType.getString(ctx, "json"))
                            }
                    )
            )

    fun buildAdminStarterTerminal(): LiteralArgumentBuilder<CommandSourceStack> =
        Commands.literal("starter-terminal")
            .then(
                Commands.literal("give")
                    .executes { ctx -> adminGiveStarterTerminal(ctx.source) }
            )

    fun buildAdminStarterGrant(): LiteralArgumentBuilder<CommandSourceStack> =
        Commands.literal("starter-grant")
            .then(
                Commands.argument("target", StringArgumentType.word())
                    .suggests { ctx, builder ->
                        prd.minecraft.suit.core.command.SuitCommandAuthz.suggestMatches(
                            builder,
                            ctx.source.server.playerList.players.map { it.name.string }
                        )
                    }
                    .executes { ctx ->
                        adminGrantStarterCore(
                            ctx.source,
                            StringArgumentType.getString(ctx, "target"),
                            1,
                            "운영진 초기 코어 수령권 부여"
                        )
                    }
                    .then(
                        Commands.argument("count", IntegerArgumentType.integer(1, 10))
                            .executes { ctx ->
                                adminGrantStarterCore(
                                    ctx.source,
                                    StringArgumentType.getString(ctx, "target"),
                                    IntegerArgumentType.getInteger(ctx, "count"),
                                    "운영진 초기 코어 수령권 부여"
                                )
                            }
                            .then(
                                Commands.argument("reason", StringArgumentType.greedyString())
                                    .executes { ctx ->
                                        adminGrantStarterCore(
                                            ctx.source,
                                            StringArgumentType.getString(ctx, "target"),
                                            IntegerArgumentType.getInteger(ctx, "count"),
                                            StringArgumentType.getString(ctx, "reason")
                                        )
                                    }
                            )
                    )
            )

    fun buildAdminStarterGrantOnline(): LiteralArgumentBuilder<CommandSourceStack> =
        Commands.literal("starter-grant-online")
            .executes { ctx -> adminGrantStarterCoreOnline(ctx.source, 1, "운영진 전체 접속자 코어 수령권 배포") }
            .then(
                Commands.argument("count", IntegerArgumentType.integer(1, 10))
                    .executes { ctx ->
                        adminGrantStarterCoreOnline(
                            ctx.source,
                            IntegerArgumentType.getInteger(ctx, "count"),
                            "운영진 전체 접속자 코어 수령권 배포"
                        )
                    }
                    .then(
                        Commands.argument("reason", StringArgumentType.greedyString())
                            .executes { ctx ->
                                adminGrantStarterCoreOnline(
                                    ctx.source,
                                    IntegerArgumentType.getInteger(ctx, "count"),
                                    StringArgumentType.getString(ctx, "reason")
                                )
                            }
                    )
            )

    fun buildAdminStarterCore(): LiteralArgumentBuilder<CommandSourceStack> =
        Commands.literal("starter-core")
            .then(
                Commands.literal("status")
                    .executes { ctx -> adminStarterCoreStatus(ctx.source) }
            )
            .then(
                Commands.literal("set")
                    .then(
                        Commands.argument("corePartId", StringArgumentType.word())
                            .suggests { _, builder ->
                                prd.minecraft.suit.core.command.SuitCommandAuthz.suggestMatches(
                                    builder,
                                    SuitPartRegistry.activePartsBySlot(SuitPartSlot.CORE).map { it.partId }
                                )
                            }
                            .executes { ctx ->
                                adminSetStarterCore(
                                    ctx.source,
                                    StringArgumentType.getString(ctx, "corePartId"),
                                    "운영진 초기 보급 코어 변경"
                                )
                            }
                            .then(
                                Commands.argument("reason", StringArgumentType.greedyString())
                                    .executes { ctx ->
                                        adminSetStarterCore(
                                            ctx.source,
                                            StringArgumentType.getString(ctx, "corePartId"),
                                            StringArgumentType.getString(ctx, "reason")
                                        )
                                    }
                            )
                    )
            )

    private fun listCores(source: CommandSourceStack): Int {
        val player = source.playerOrException
        if (SuitPartRegistry.isUsingFallbackDefaults()) {
            player.sendSystemMessage(
                Component.literal("[슈트 코어] 기본 부품 카탈로그로 표시 중입니다.")
                    .withStyle(ChatFormatting.YELLOW)
            )
        }
        val cores = SuitPartRegistry.activePartsBySlot(SuitPartSlot.CORE)
        player.sendSystemMessage(Component.literal("[슈트 코어] 구매 가능한 물리 코어 (${cores.size}종):").withStyle(ChatFormatting.GOLD))
        for (core in cores) {
            player.sendSystemMessage(
                Component.literal(
                    "  - ${core.displayName} [${core.partId}] (${core.costCoins} 코인, ${core.deploymentMode.displayName}, 활성 ${core.effectiveActiveSlotCount()}칸 · SW ${core.softwareSlotCount}칸)"
                ).withStyle(ChatFormatting.GRAY)
            )
        }
        return 1
    }

    private fun listParts(source: CommandSourceStack, rawSlot: String?): Int {
        val player = source.playerOrException
        if (SuitPartRegistry.isUsingFallbackDefaults()) {
            player.sendSystemMessage(
                Component.literal("[슈트 부품] 기본 부품 카탈로그로 표시 중입니다.")
                    .withStyle(ChatFormatting.YELLOW)
            )
        }
        val slotFilter = rawSlot?.let {
            runCatching { SuitPartSlot.valueOf(it.uppercase()) }.getOrNull()
        }
        if (rawSlot != null && slotFilter == null) {
            val valid = SuitPartSlot.entries.filter { it != SuitPartSlot.CORE }.joinToString(", ") { it.name.lowercase() }
            source.sendFailure(Component.literal("[슈트 부품] 알 수 없는 슬롯입니다: $rawSlot (가능: $valid)"))
            return 0
        }
        val parts = if (slotFilter != null) {
            SuitPartRegistry.activePartsBySlot(slotFilter)
        } else {
            SuitPartRegistry.allActiveParts().filter { it.slot != SuitPartSlot.CORE }
        }
        player.sendSystemMessage(Component.literal("[슈트 부품] 등록된 부품 목록 (${parts.size}종):").withStyle(ChatFormatting.AQUA))
        for (p in parts) {
            val slotKr = when (p.slot) {
                SuitPartSlot.CORE -> "코어"
                SuitPartSlot.ARMOR -> "장갑"
                SuitPartSlot.PROPULSION -> "추진"
                SuitPartSlot.FRAME -> "프레임"
                SuitPartSlot.MUZZLE -> "무장"
                SuitPartSlot.TACTICAL -> "전술"
                SuitPartSlot.SOFTWARE -> "소프트웨어"
            }
            player.sendSystemMessage(
                Component.literal("  - [$slotKr] ${p.displayName} (${p.costCoins} 코인) — ${p.summary}")
                    .withStyle(ChatFormatting.GRAY)
            )
        }
        return 1
    }

    private fun buyCore(source: CommandSourceStack, corePartId: String): Int {
        val player = source.playerOrException
        if (SuitCoreRuntime.isShuttingDown) {
            source.sendFailure(Component.literal("[Suit Core] 서버 종료 중에는 물리 코어를 구매할 수 없습니다."))
            return 0
        }
        if (!ServerSessionGuard.isLivePlayer(player)) {
            source.sendFailure(Component.literal("[Suit Core] 사망 상태에서는 코어를 구매할 수 없습니다. 리스폰 후 다시 시도하세요."))
            return 0
        }
        val coreDef = SuitPartRegistry.findCore(corePartId)
        if (coreDef == null) {
            source.sendFailure(Component.literal("[Suit Core] 알 수 없는 코어 ID입니다: $corePartId"))
            return 0
        }
        val template = SuitCoreItem.createCoreStack(java.util.UUID.randomUUID(), coreDef)
        if (!InventoryDelivery.canFitAll(player.inventory, template, 1)) {
            source.sendFailure(Component.literal("[Suit Core] 물리 코어를 수령할 인벤토리 빈 슬롯이 1칸 필요합니다."))
            return 0
        }
        val handle = DatabaseManager.handleOrNull()
        if (handle == null) {
            source.sendFailure(Component.literal("[Suit Core] 데이터베이스가 아직 준비되지 않았습니다."))
            return 0
        }
        val server = source.server
        val playerUuid = player.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val armoryService = SuitArmoryService(handle)
                val purchased = armoryService.purchaseCoreAndReserve(playerUuid, coreDef.partId)
                if (purchased == null) {
                    ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) {
                        player.sendSystemMessage(
                            Component.literal("[Suit Core] 잔고가 부족합니다. (${coreDef.displayName}: ${coreDef.costCoins} 코인)")
                                .withStyle(ChatFormatting.RED)
                        )
                    }
                    return@launch
                }

                // 3-step persisted delivery (REQ-ALIGN-01, INV-CNC-003): disconnect or full inventory reverts to AVAILABLE for /suit claim
                val coordinator = ArmoryCommitCoordinator(
                    armoryService = armoryService,
                    suitService = SuitService(handle),
                    runtime = ServerSessionGuard.minecraftRuntime(server),
                    adapter = SuitArmoryGui.createPlayerDeliveryAdapter(null)
                )
                coordinator.deliverReservedArmoryPackage(
                    playerUuid = playerUuid,
                    expectedSession = player,
                    reservation = purchased.delivery
                ) { validSession, deliveredCount, _ ->
                    if (!validSession) return@deliverReservedArmoryPackage
                    val shortId = purchased.core.coreUuid.toString().take(8)
                    if (deliveredCount > 0) {
                        player.sendSystemMessage(
                            Component.literal(
                                "[슈트 코어] 물리 코어 ${coreDef.displayName} 구매 완료! (-${coreDef.costCoins} 코인, 코드 $shortId) 무기고 설비 블록에 투입하세요."
                            ).withStyle(ChatFormatting.GREEN)
                        )
                    } else {
                        player.sendSystemMessage(
                            Component.literal(
                                "[슈트 코어] 물리 코어 ${coreDef.displayName} 구매 완료(-${coreDef.costCoins} 코인). 인벤토리 부족으로 보관 중이니 /suit claim 으로 수령하세요. (코드 $shortId)"
                            ).withStyle(ChatFormatting.YELLOW)
                        )
                    }
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: IllegalStateException) {
                val msg = ex.message ?: "[슈트 코어] 현재 무기고 작업이 일시 중단되었습니다."
                ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) { live ->
                    live.sendSystemMessage(Component.literal(msg).withStyle(ChatFormatting.RED))
                }
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to purchase core {} for {}", corePartId, playerUuid, ex)
                ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) { live ->
                    live.sendSystemMessage(Component.literal("[슈트 코어] 코어 구매 중 오류가 발생했습니다.").withStyle(ChatFormatting.RED))
                }
            }
        }
        return 1
    }

    private fun adminGiveArmoryStation(source: CommandSourceStack): Int {
        val player = source.playerOrException
        if (!ServerSessionGuard.isLivePlayer(player)) {
            source.sendFailure(Component.literal("[Suit Admin] 사망 상태에서는 아이템을 지급받을 수 없습니다."))
            return 0
        }
        val stack = ItemStack(SuitItems.ARMORY_STATION_ITEM, 1)
        val result = InventoryDelivery.insertUpTo(player.inventory, stack, 1)
        if (result.inserted == 0) {
            source.sendFailure(Component.literal("[Suit Admin] 인벤토리에 빈 공간이 없습니다."))
            return 0
        }
        player.inventory.setChanged()
        player.sendSystemMessage(
            Component.literal("[Suit Admin] 무기고 설비 블록(suit:armory_station) 지급 완료").withStyle(ChatFormatting.GREEN)
        )
        return 1
    }

    private fun adminMintCore(source: CommandSourceStack, corePartId: String): Int {
        val player = source.playerOrException
        if (SuitCoreRuntime.isShuttingDown) {
            source.sendFailure(Component.literal("[Suit Admin] 서버 종료 중에는 코어를 발급할 수 없습니다."))
            return 0
        }
        if (!ServerSessionGuard.isLivePlayer(player)) {
            source.sendFailure(Component.literal("[Suit Admin] 사망 상태에서는 코어를 발급받을 수 없습니다."))
            return 0
        }
        val coreDef = SuitPartRegistry.findCore(corePartId)
        if (coreDef == null) {
            source.sendFailure(Component.literal("[Suit Admin] 알 수 없는 코어 ID입니다: $corePartId"))
            return 0
        }
        val handle = DatabaseManager.handleOrNull()
        if (handle == null) {
            source.sendFailure(Component.literal("[Suit Admin] 데이터베이스가 준비되지 않았습니다."))
            return 0
        }
        val server = source.server
        val playerUuid = player.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val core = SuitArmoryService(handle).mintCore(playerUuid, coreDef.partId)
                ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) {
                    val stack = SuitCoreItem.createCoreStackFromRecord(core)
                    val res = InventoryDelivery.insertUpTo(player.inventory, stack, 1)
                    if (res.remainder > 0) player.spawnAtLocation(player.level(), stack.copyWithCount(res.remainder))
                    player.inventory.setChanged()
                    player.sendSystemMessage(
                        Component.literal("[Suit Admin] 물리 코어 ${coreDef.displayName} 발급 완료 (UUID: ${core.coreUuid.toString().take(8)})")
                            .withStyle(ChatFormatting.GREEN)
                    )
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed admin mint core {} for {}", corePartId, playerUuid, ex)
            }
        }
        return 1
    }

    private fun adminGivePart(source: CommandSourceStack, partId: String, count: Int): Int {
        val player = source.playerOrException
        if (!ServerSessionGuard.isLivePlayer(player)) {
            source.sendFailure(Component.literal("[Suit Admin] 사망 상태에서는 부품을 지급받을 수 없습니다."))
            return 0
        }
        val partDef = SuitPartRegistry.findPart(partId)
        if (partDef == null) {
            source.sendFailure(Component.literal("[Suit Admin] 알 수 없는 부품 ID입니다: $partId"))
            return 0
        }
        if (partDef.slot == SuitPartSlot.CORE) {
            source.sendFailure(Component.literal("[Suit Admin] 코어는 `/ops suit core mint $partId`로 발급하세요."))
            return 0
        }
        val stack = SuitPartItem.createPartStack(partDef, count)
        val result = InventoryDelivery.insertUpTo(player.inventory, stack, count)
        if (result.inserted == 0) {
            source.sendFailure(Component.literal("[Suit Admin] 인벤토리에 빈 공간이 없습니다."))
            return 0
        }
        player.inventory.setChanged()
        player.sendSystemMessage(
            Component.literal("[Suit Admin] ${partDef.displayName} (rev.${partDef.revision}) x${result.inserted} 지급 완료")
                .withStyle(ChatFormatting.GREEN)
        )
        return 1
    }

    private fun adminReloadParts(source: CommandSourceStack): Int {
        val handle = DatabaseManager.handleOrNull()
        if (handle == null) {
            source.sendFailure(Component.literal("[Suit Admin] 데이터베이스가 준비되지 않았습니다."))
            return 0
        }
        val server = source.server
        SuitCoreRuntime.ioScope.launch {
            try {
                val snap = SuitPartRegistry.loadFromDatabase(handle)
                server.execute {
                    source.sendSuccess(
                        { Component.literal("[Suit Admin] suit_part_definitions 리로드 완료 (활성 ${snap.allActive().size}종)") },
                        true
                    )
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to reload suit_part_definitions", ex)
                server.execute {
                    source.sendFailure(Component.literal("[Suit Admin] 부품 정의 리로드 실패: ${ex.message}"))
                }
            }
        }
        return 1
    }

    private fun adminExportPart(source: CommandSourceStack, partId: String): Int {
        val json = SuitPartRegistry.exportPartJson(partId)
        if (json == null) {
            source.sendFailure(Component.literal("[Suit Admin] 등록되지 않은 부품 ID입니다: $partId"))
            return 0
        }
        source.sendSuccess({ Component.literal(json) }, false)
        return 1
    }

    private fun adminImportPart(source: CommandSourceStack, rawJson: String): Int {
        if (SuitCoreRuntime.isShuttingDown) {
            source.sendFailure(Component.literal("[Suit Admin] 서버 종료 중에는 부품 정의를 임포트할 수 없습니다."))
            return 0
        }
        val handle = DatabaseManager.handleOrNull()
        if (handle == null) {
            source.sendFailure(Component.literal("[Suit Admin] 데이터베이스가 준비되지 않았습니다."))
            return 0
        }
        val server = source.server
        SuitCoreRuntime.ioScope.launch {
            try {
                val saved = SuitPartRegistry.importPartJson(handle, rawJson)
                server.execute {
                    source.sendSuccess(
                        {
                            Component.literal(
                                "[Suit Admin] 부품 정의 반영 완료: ${saved.partId} (rev.${saved.revision}, slot=${saved.slot})"
                            )
                        },
                        true
                    )
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                server.execute {
                    source.sendFailure(Component.literal("[Suit Admin] 부품 JSON 임포트 실패: ${ex.message}"))
                }
            }
        }
        return 1
    }

    private fun adminGiveStarterTerminal(source: CommandSourceStack): Int {
        val player = source.playerOrException
        if (!ServerSessionGuard.isLivePlayer(player)) {
            source.sendFailure(Component.literal("[Suit Admin] 사망 상태에서는 코어 단말기를 지급받을 수 없습니다."))
            return 0
        }
        val stack = ItemStack(SuitItems.STARTER_CORE_TERMINAL_ITEM, 1)
        val result = InventoryDelivery.insertUpTo(player.inventory, stack, 1)
        if (result.inserted == 0) {
            source.sendFailure(Component.literal("[Suit Admin] 인벤토리에 빈 공간이 없습니다."))
            return 0
        }
        player.inventory.setChanged()
        player.sendSystemMessage(
            Component.literal("[Suit Admin] 초기 슈트 코어 지급 단말기(Starter Core Terminal) 지급 완료")
                .withStyle(ChatFormatting.AQUA)
        )
        return 1
    }

    private fun adminGrantStarterCore(
        source: CommandSourceStack,
        rawTarget: String,
        count: Int,
        reason: String
    ): Int {
        val handle = DatabaseManager.handleOrNull()
        if (handle == null) {
            source.sendFailure(Component.literal("[Suit Admin] 데이터베이스가 준비되지 않았습니다."))
            return 0
        }
        val targetUuid = SuitCommandAuthz.resolvePlayerUuid(source, rawTarget)
        if (targetUuid == null) {
            source.sendFailure(Component.literal("[Suit Admin] 대상 플레이어를 찾을 수 없습니다: $rawTarget"))
            return 0
        }
        val actorUuid = SuitCommandAuthz.actorUuidOrNull(source)
        val server = source.server
        val trimmedReason = reason.trim().ifEmpty { "운영진 초기 코어 수령권 부여" }
        SuitCoreRuntime.ioScope.launch {
            try {
                val (remaining, total) = SuitArmoryService(handle).grantStarterCoreAllowance(
                    targetUuid = targetUuid,
                    delta = count,
                    actorUuid = actorUuid,
                    reason = trimmedReason
                )
                server.execute {
                    source.sendSuccess(
                        {
                            Component.literal(
                                "[Suit Admin] ${rawTarget}(${targetUuid.toString().take(8)})에게 초기 코어 수령권 +${count}회 부여 완료 (잔여 ${remaining}회 / 누적 ${total}회)"
                            )
                        },
                        true
                    )
                    val targetPlayer = server.playerList.getPlayer(targetUuid)
                    if (targetPlayer != null && ServerSessionGuard.isLivePlayer(targetPlayer)) {
                        targetPlayer.sendSystemMessage(
                            Component.literal("[코어 단말기] 초기 슈트 코어 수령권 ${count}회가 지급되었습니다. (잔여 ${remaining}회)")
                                .withStyle(ChatFormatting.AQUA)
                        )
                    }
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed starter-grant for {}", targetUuid, ex)
                server.execute {
                    source.sendFailure(Component.literal("[Suit Admin] 초기 코어 수령권 부여 실패: ${ex.message}"))
                }
            }
        }
        return 1
    }

    private fun adminGrantStarterCoreOnline(
        source: CommandSourceStack,
        count: Int,
        reason: String
    ): Int {
        val handle = DatabaseManager.handleOrNull()
        if (handle == null) {
            source.sendFailure(Component.literal("[Suit Admin] 데이터베이스가 준비되지 않았습니다."))
            return 0
        }
        val server = source.server
        // INV-THR-002: capture online player UUIDs on the server thread before dispatching to ioScope.
        val targets = server.playerList.players.map { it.uuid to it.name.string }
        if (targets.isEmpty()) {
            source.sendFailure(Component.literal("[Suit Admin] 현재 접속 중인 플레이어가 없습니다."))
            return 0
        }
        val actorUuid = SuitCommandAuthz.actorUuidOrNull(source)
        val trimmedReason = reason.trim().ifEmpty { "운영진 전체 접속자 코어 수령권 배포" }
        SuitCoreRuntime.ioScope.launch {
            var succeeded = 0
            val armoryService = SuitArmoryService(handle)
            val grantedList = mutableListOf<Pair<java.util.UUID, Int>>()
            try {
                for ((targetUuid, _) in targets) {
                    val (remaining, _) = armoryService.grantStarterCoreAllowance(
                        targetUuid = targetUuid,
                        delta = count,
                        actorUuid = actorUuid,
                        reason = trimmedReason
                    )
                    grantedList.add(targetUuid to remaining)
                    succeeded++
                }
                server.execute {
                    for ((targetUuid, remaining) in grantedList) {
                        val livePlayer = server.playerList.getPlayer(targetUuid)
                        if (livePlayer != null && ServerSessionGuard.isLivePlayer(livePlayer)) {
                            livePlayer.sendSystemMessage(
                                Component.literal("[코어 단말기] 전체 접속자 보상: 초기 슈트 코어 수령권 +${count}회 (잔여 ${remaining}회)")
                                    .withStyle(ChatFormatting.AQUA)
                            )
                        }
                    }
                    source.sendSuccess(
                        {
                            Component.literal(
                                "[Suit Admin] 접속자 ${succeeded}/${targets.size}명에게 초기 코어 수령권 +${count}회 부여 완료"
                            )
                        },
                        true
                    )
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed online starter-grant batch (succeeded={})", succeeded, ex)
                server.execute {
                    source.sendFailure(
                        Component.literal("[Suit Admin] 접속자 일괄 수령권 부여 중 오류 발생 (${succeeded}/${targets.size}명 완료): ${ex.message}")
                    )
                }
            }
        }
        return 1
    }

    private fun adminStarterCoreStatus(source: CommandSourceStack): Int {
        val snap = DynamicParameterRegistry.snapshot()
        val corePartId = snap.starterCorePartId
        val coreDef = SuitPartRegistry.findCore(corePartId)
        val reqNode = snap.starterCoreRequiredResearchNode
        val unlocked = reqNode.equals("NONE", ignoreCase = true) || SuitResearchApi.isUnlocked(reqNode)
        val defaultGrants = snap.starterCoreDefaultGrants
        val coreLabel = coreDef?.let { "${it.displayName} (${it.partId})" } ?: "$corePartId [미등록]"
        val researchLabel = if (reqNode.equals("NONE", ignoreCase = true)) {
            "없음 (NONE)"
        } else {
            "$reqNode (${if (unlocked) "해금됨" else "미해금"})"
        }
        source.sendSuccess(
            {
                Component.literal(
                    "[Suit Admin] 초기 코어 정책 — 지급 코어: $coreLabel | 기본 횟수: ${defaultGrants}회 | 연구 조건: $researchLabel"
                )
            },
            false
        )
        return 1
    }

    private fun adminSetStarterCore(
        source: CommandSourceStack,
        corePartId: String,
        reason: String
    ): Int {
        val trimmedId = corePartId.trim()
        val coreDef = SuitPartRegistry.findCore(trimmedId)
        if (coreDef == null) {
            source.sendFailure(Component.literal("[Suit Admin] 유효한 코어 부품 ID가 아닙니다: $corePartId"))
            return 0
        }
        val handle = DatabaseManager.handleOrNull()
        if (handle == null) {
            source.sendFailure(Component.literal("[Suit Admin] 데이터베이스가 준비되지 않았습니다."))
            return 0
        }
        val actorUuid = SuitCommandAuthz.actorUuidOrNull(source)
        val server = source.server
        val trimmedReason = reason.trim().ifEmpty { "운영진 초기 보급 코어 변경" }
        SuitCoreRuntime.ioScope.launch {
            try {
                val updated = DynamicParameterRegistry.updateParameter(
                    db = handle,
                    paramKey = "suit.starter_core.part_id",
                    newValue = coreDef.partId,
                    actorUuid = actorUuid,
                    reason = trimmedReason,
                    allowedTiers = setOf(ParameterAccessTier.COUNCIL, ParameterAccessTier.DEV_DEBUG)
                )
                server.execute {
                    source.sendSuccess(
                        {
                            Component.literal(
                                "[Suit Admin] 초기 보급 코어 변경 완료: ${updated.paramValue} (${coreDef.displayName}, rev.${coreDef.revision})"
                            )
                        },
                        true
                    )
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed starter-core set to {}", trimmedId, ex)
                server.execute {
                    source.sendFailure(Component.literal("[Suit Admin] 초기 보급 코어 변경 실패: ${ex.message}"))
                }
            }
        }
        return 1
    }
}
