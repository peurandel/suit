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
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.inventory.InventoryDelivery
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
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to purchase core {} for {}", corePartId, playerUuid, ex)
                ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) {
                    player.sendSystemMessage(Component.literal("[슈트 코어] 코어 구매 중 오류가 발생했습니다.").withStyle(ChatFormatting.RED))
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
}
