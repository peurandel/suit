package prd.minecraft.suit.command

import com.mojang.brigadier.CommandDispatcher
import com.mojang.brigadier.arguments.StringArgumentType
import kotlinx.coroutines.launch
import net.minecraft.ChatFormatting
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.network.chat.Component
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import net.minecraft.server.permissions.Permissions
import net.minecraft.world.entity.EquipmentSlot
import prd.minecraft.suit.Suit
import prd.minecraft.suit.bazaar.BazaarCoordinator
import prd.minecraft.suit.bazaar.InventoryDelivery
import prd.minecraft.suit.bazaar.StaleDeliveryMonitor
import prd.minecraft.suit.bazaar.StaleResolutionAction
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.exosuit.ExosuitCarrierItem
import prd.minecraft.suit.exosuit.StandardSuitMk1Item
import prd.minecraft.suit.exosuit.SuitAssemblyComposer
import prd.minecraft.suit.exosuit.SuitBlueprint
import prd.minecraft.suit.exosuit.SuitBlueprintRegistry
import prd.minecraft.suit.exosuit.SuitCarrierCodec
import prd.minecraft.suit.exosuit.SuitDeliveryReservation
import prd.minecraft.suit.exosuit.SuitFlightController
import prd.minecraft.suit.exosuit.SuitMk1Spec
import prd.minecraft.suit.exosuit.SuitPartCatalog
import prd.minecraft.suit.exosuit.SuitPartLoadout
import prd.minecraft.suit.exosuit.SuitService
import prd.minecraft.suit.thread.ServerSessionGuard
import java.util.UUID

/**
 * `/suit` command tree:
 * - `/suit buy` -> Phase 2 MVP direct purchase (core + armory assembly deferred to Phase 3 parts)
 * - `/suit claim` -> claims pending AVAILABLE suits into main inventory
 * - `/suit impulse` -> triggers Impulse thruster jump
 * - `/suit info` -> shows equipped carrier suit status & player's suit records
 * - `/suit config ...` -> dynamic system/governance parameter inspection & OP updates
 * - `/suit blueprint ...` -> permanent blueprint library inspection & OP management
 * - `/suit cipher ...` -> suit cipher inspection & OP decryption/rekey/unlock verification
 * - `/suit admin mint [blueprintId]` -> operator-only direct mint from blueprint + 3-step delivery
 * - `/suit admin cipher key <uuid> [label]` -> operator-only physical cipher key mint
 * - `/suit admin stale list|resolve` -> read-only stale DELIVERING audit & manual resolution (INV-CNC-005)
 */
object SuitCommand {
    fun register(dispatcher: CommandDispatcher<CommandSourceStack>) {
        dispatcher.register(
            Commands.literal("suit")
                .then(
                    Commands.literal("buy")
                        .executes { ctx ->
                            val player = ctx.source.playerOrException
                            val spec = SuitMk1Spec.DEFAULT
                            val template = StandardSuitMk1Item.createBoundStack(player.uuid, spec.modelId)

                            // Require 1 free main inventory slot before debiting PostgreSQL balance (INV-INST-001).
                            if (!InventoryDelivery.canFitAll(player.inventory, template, 1)) {
                                player.sendSystemMessage(
                                    Component.literal("[Suit] 인벤토리에 빈 슬롯이 1칸 이상 필요합니다.").withStyle(ChatFormatting.RED)
                                )
                                return@executes 0
                            }

                            val handle = DatabaseManager.handleOrNull()
                            if (handle == null) {
                                ctx.source.sendFailure(Component.literal("[Suit] 데이터베이스가 아직 준비되지 않았습니다."))
                                return@executes 0
                            }

                            val server = ctx.source.server
                            val playerUuid = player.uuid
                            Suit.ioScope.launch {
                                try {
                                    val service = SuitService(handle)
                                    val suit = service.purchaseSuit(playerUuid, spec)
                                    if (suit == null) {
                                        BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
                                            player.sendSystemMessage(
                                                Component.literal(
                                                    "[Suit] 잔고가 부족합니다. (${spec.displayName} 가격: ${spec.purchasePrice} 코인)"
                                                ).withStyle(ChatFormatting.RED)
                                            )
                                        }
                                        return@launch
                                    }

                                    val reservation = service.reserveSuitDelivery(playerUuid, suit.suitUuid)
                                    if (reservation == null) {
                                        BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
                                            player.sendSystemMessage(
                                                Component.literal(
                                                    "[Suit] ${spec.displayName} 구매가 완료되었습니다. `/suit claim`으로 수령하세요. (UUID: ${suit.suitUuid.toString().take(8)})"
                                                ).withStyle(ChatFormatting.YELLOW)
                                            )
                                        }
                                        return@launch
                                    }

                                    deliverReservedSuit(server, handle, player, playerUuid, reservation) { delivered ->
                                        if (delivered) {
                                            player.sendSystemMessage(
                                                Component.literal(
                                                    "[Suit] ${spec.displayName} 구매 및 지급 완료! (-${spec.purchasePrice} 코인, UUID: ${suit.suitUuid.toString().take(8)})"
                                                ).withStyle(ChatFormatting.GREEN)
                                            )
                                        } else {
                                            player.sendSystemMessage(
                                                Component.literal(
                                                    "[Suit] ${spec.displayName} 구매 완료(-${spec.purchasePrice} 코인). 인벤토리 공간 부족으로 보관 중이니 `/suit claim`으로 수령하세요. (UUID: ${suit.suitUuid.toString().take(8)})"
                                                ).withStyle(ChatFormatting.YELLOW)
                                            )
                                        }
                                    }
                                } catch (ex: Exception) {
                                    Suit.logger.error("Failed to purchase suit for {}", playerUuid, ex)
                                    BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
                                        player.sendSystemMessage(Component.literal("[Suit] 슈트 구매 중 오류가 발생했습니다."))
                                    }
                                }
                            }
                            1
                        }
                )
                .then(
                    Commands.literal("claim")
                        .executes { ctx ->
                            val player = ctx.source.playerOrException
                            val handle = DatabaseManager.handleOrNull()
                            if (handle == null) {
                                ctx.source.sendFailure(Component.literal("[Suit] 데이터베이스가 아직 준비되지 않았습니다."))
                                return@executes 0
                            }

                            val server = ctx.source.server
                            val playerUuid = player.uuid
                            Suit.ioScope.launch {
                                try {
                                    val service = SuitService(handle)
                                    val claimable = service.listClaimableSuitsForOwner(playerUuid)
                                    if (claimable.isEmpty()) {
                                        BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
                                            player.sendSystemMessage(Component.literal("[Suit] 수령 가능한 대기 슈트가 없습니다."))
                                        }
                                        return@launch
                                    }

                                    claimSuitsSequentially(
                                        server = server,
                                        handle = handle,
                                        player = player,
                                        playerUuid = playerUuid,
                                        suitUuids = claimable.map { it.suitUuid },
                                        index = 0,
                                        deliveredCount = 0,
                                        deferredCount = 0
                                    )
                                } catch (ex: Exception) {
                                    Suit.logger.error("Failed to claim suits for {}", playerUuid, ex)
                                    BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
                                        player.sendSystemMessage(Component.literal("[Suit] 슈트 수령 중 오류가 발생했습니다."))
                                    }
                                }
                            }
                            1
                        }
                )
                .then(
                    Commands.literal("impulse")
                        .executes { ctx ->
                            val player = ctx.source.playerOrException
                            if (SuitFlightController.tryTriggerImpulse(player)) 1 else 0
                        }
                )
                .then(
                    Commands.literal("info")
                        .executes { ctx ->
                            val player = ctx.source.playerOrException
                            val chest = player.getItemBySlot(EquipmentSlot.CHEST)
                            val carrier = SuitCarrierCodec.readActiveFromStack(chest)
                            val equippedUuid = carrier?.identity?.suitUuid
                            val runtime = equippedUuid?.let { SuitFlightController.getStateSnapshot(it) }
                                ?: carrier?.runtimeState
                            if (carrier != null && equippedUuid != null) {
                                val fuelInfo = runtime?.let {
                                    "연료 ${it.fuel}/${carrier.bakedSpec.maxFuel}, 발열 ${it.heat.toInt()}°C, 스택 ${it.charges}/${carrier.bakedSpec.maxImpulseCharges}"
                                } ?: "대기 중"
                                val cipherInfo = if (carrier.cipher.isEncrypted) {
                                    "암호 ${carrier.cipher.encryptionUuid.toString().take(8)} (${carrier.cipher.decryptionProgress}/${carrier.cipher.encryptionStrength})"
                                } else {
                                    "비암호화"
                                }
                                player.sendSystemMessage(
                                    Component.literal(
                                        "[Suit] 장착 중: ${carrier.identity.displayName} [${carrier.identity.blueprintId} rev.${carrier.identity.blueprintRevision}] (${equippedUuid.toString().take(8)}) | $fuelInfo | $cipherInfo"
                                    ).withStyle(ChatFormatting.AQUA)
                                )
                            } else {
                                player.sendSystemMessage(Component.literal("[Suit] 현재 장착 중인 슈트가 없습니다."))
                            }

                            val handle = DatabaseManager.handleOrNull() ?: return@executes 1
                            val server = ctx.source.server
                            val playerUuid = player.uuid
                            Suit.ioScope.launch {
                                try {
                                    val records = SuitService(handle).listSuitsForOwner(playerUuid).take(5)
                                    BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
                                        if (records.isNotEmpty()) {
                                            player.sendSystemMessage(Component.literal("[Suit] 최근 슈트 이력 (${records.size}건):"))
                                            for (r in records) {
                                                val cause = r.destructionCause?.let { " (원인: $it)" } ?: ""
                                                player.sendSystemMessage(
                                                    Component.literal(
                                                        "  - ${r.suitUuid.toString().take(8)} [${r.modelId}] ${r.status}/${r.deliveryStatus}$cause"
                                                    )
                                                )
                                            }
                                        }
                                    }
                                } catch (ex: Exception) {
                                    Suit.logger.error("Failed to list suits for {}", playerUuid, ex)
                                }
                            }
                            1
                        }
                )
                .then(SuitConfigSubcommand.build())
                .then(SuitBlueprintSubcommand.build())
                .then(SuitCipherSubcommand.build())
                .then(SuitArmorySubcommand.buildCore())
                .then(SuitArmorySubcommand.buildPart())
                .then(SuitArmorySubcommand.buildArmory())
                .then(SuitArmorySubcommand.buildFire())
                .then(SuitArmorySubcommand.buildTactical())
                .then(
                    Commands.literal("admin")
                        .requires { source ->
                            source.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER) ||
                                source.permissions().hasPermission(Permissions.COMMANDS_ADMIN)
                        }
                        .then(
                            Commands.literal("mint")
                                .executes { ctx ->
                                    mintSuitFromBlueprintCommand(
                                        ctx.source,
                                        SuitBlueprint.STANDARD_MK1.blueprintId
                                    )
                                }
                                .then(
                                    Commands.argument("blueprintId", StringArgumentType.word())
                                        .executes { ctx ->
                                            mintSuitFromBlueprintCommand(
                                                ctx.source,
                                                StringArgumentType.getString(ctx, "blueprintId")
                                            )
                                        }
                                )
                        )
                        .then(SuitCipherSubcommand.buildAdminCipher())
                        .then(SuitArmorySubcommand.buildAdminArmory())
                        .then(SuitArmorySubcommand.buildAdminCore())
                        .then(SuitArmorySubcommand.buildAdminPart())
                        .then(
                            Commands.literal("stale")
                                .then(
                                    Commands.literal("list")
                                        .executes { ctx ->
                                            listStaleSuits(ctx.source)
                                        }
                                )
                                .then(
                                    Commands.literal("resolve")
                                        .then(
                                            Commands.argument("suitUuid", StringArgumentType.word())
                                                .then(
                                                    Commands.argument("action", StringArgumentType.word())
                                                        .executes { ctx ->
                                                            resolveStaleSuit(
                                                                ctx.source,
                                                                StringArgumentType.getString(ctx, "suitUuid"),
                                                                StringArgumentType.getString(ctx, "action")
                                                            )
                                                        }
                                                )
                                        )
                                )
                        )
                )
        )
    }

    private fun mintSuitFromBlueprintCommand(source: CommandSourceStack, blueprintId: String): Int {
        val player = source.playerOrException
        val blueprint = SuitBlueprintRegistry.resolve(blueprintId)
        if (blueprint == null) {
            source.sendFailure(Component.literal("[Suit Admin] 등록되지 않은 설계도 ID입니다: $blueprintId"))
            return 0
        }
        val handle = DatabaseManager.handleOrNull()
        if (handle == null) {
            source.sendFailure(Component.literal("[Suit Admin] 데이터베이스가 준비되지 않았습니다."))
            return 0
        }
        val server = source.server
        val playerUuid = player.uuid
        Suit.ioScope.launch {
            try {
                val service = SuitService(handle)
                val suit = service.mintSuitFromBlueprint(playerUuid, blueprint)
                val reservation = service.reserveSuitDelivery(playerUuid, suit.suitUuid)
                if (reservation == null) {
                    BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
                        player.sendSystemMessage(
                            Component.literal(
                                "[Suit Admin] ${blueprint.displayName} 생성 완료 (UUID: ${suit.suitUuid}). `/suit claim`으로 수령하세요."
                            ).withStyle(ChatFormatting.YELLOW)
                        )
                    }
                    return@launch
                }
                deliverReservedSuit(server, handle, player, playerUuid, reservation) { delivered ->
                    val statusMsg = if (delivered) "지급 완료" else "인벤토리 부족 — /suit claim 으로 수령 가능"
                    player.sendSystemMessage(
                        Component.literal(
                            "[Suit Admin] ${blueprint.displayName} [${blueprint.blueprintId} rev.${blueprint.revision}] $statusMsg (UUID: ${suit.suitUuid})"
                        ).withStyle(if (delivered) ChatFormatting.GREEN else ChatFormatting.YELLOW)
                    )
                }
            } catch (ex: Exception) {
                Suit.logger.error("Failed to mint suit {} for {}", blueprintId, playerUuid, ex)
                BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
                    player.sendSystemMessage(
                        Component.literal("[Suit Admin] 슈트 발급 중 오류가 발생했습니다.").withStyle(ChatFormatting.RED)
                    )
                }
            }
        }
        return 1
    }

    internal fun deliverReservedSuit(
        server: MinecraftServer,
        handle: DatabaseHandle,
        player: ServerPlayer,
        playerUuid: UUID,
        reservation: SuitDeliveryReservation,
        onValidatedResult: (delivered: Boolean) -> Unit
    ) {
        ServerSessionGuard.runWithSessionCheck(
            runtime = ServerSessionGuard.minecraftRuntime(server),
            playerUuid = playerUuid,
            expectedSession = player,
            onValidSession = { activePlayer ->
                val boundStack = buildCarrierStackForReservation(reservation)
                InventoryDelivery.insertUpTo(activePlayer.inventory, boundStack, 1).inserted == 1
            },
            onInvalidSession = { false }
        ) { stillSameSession, delivered ->
            Suit.ioScope.launch {
                try {
                    SuitService(handle).finishSuitDelivery(
                        suitUuid = reservation.suitUuid,
                        deliveryToken = reservation.deliveryToken,
                        delivered = delivered
                    )
                } catch (ex: Exception) {
                    Suit.logger.error(
                        "CRITICAL: finishSuitDelivery failed after insert={} (suitUuid={}, token={})",
                        delivered, reservation.suitUuid, reservation.deliveryToken, ex
                    )
                }

                if (stillSameSession) {
                    BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
                        onValidatedResult(delivered)
                    }
                }
            }
        }
    }

    private fun buildCarrierStackForReservation(reservation: SuitDeliveryReservation): net.minecraft.world.item.ItemStack =
        ExosuitCarrierItem.createFromReservationSnapshot(reservation)

    private fun claimSuitsSequentially(
        server: MinecraftServer,
        handle: DatabaseHandle,
        player: ServerPlayer,
        playerUuid: UUID,
        suitUuids: List<UUID>,
        index: Int,
        deliveredCount: Int,
        deferredCount: Int
    ) {
        if (index >= suitUuids.size) {
            BazaarCoordinator.runOnValidatedPlayer(server, playerUuid, player) {
                val suffix = if (deferredCount > 0) " (공간 부족 보류 ${deferredCount}기)" else ""
                player.sendSystemMessage(
                    Component.literal("[Suit] 대기 슈트 수령 완료: ${deliveredCount}기 지급$suffix")
                        .withStyle(if (deliveredCount > 0) ChatFormatting.GREEN else ChatFormatting.YELLOW)
                )
            }
            return
        }

        val suitUuid = suitUuids[index]
        Suit.ioScope.launch {
            val reservation = try {
                SuitService(handle).reserveSuitDelivery(playerUuid, suitUuid)
            } catch (ex: Exception) {
                Suit.logger.error("Failed to reserve suit {} for {}", suitUuid, playerUuid, ex)
                null
            }

            if (reservation == null) {
                claimSuitsSequentially(
                    server, handle, player, playerUuid, suitUuids, index + 1,
                    deliveredCount, deferredCount
                )
                return@launch
            }

            deliverReservedSuit(server, handle, player, playerUuid, reservation) { delivered ->
                val nextDelivered = if (delivered) deliveredCount + 1 else deliveredCount
                val nextDeferred = if (delivered) deferredCount else deferredCount + 1
                claimSuitsSequentially(
                    server, handle, player, playerUuid, suitUuids, index + 1,
                    nextDelivered, nextDeferred
                )
            }
        }
    }

    private fun listStaleSuits(source: CommandSourceStack): Int {
        val handle = DatabaseManager.handleOrNull()
        if (handle == null) {
            source.sendFailure(Component.literal("[Suit Admin] 데이터베이스가 준비되지 않았습니다."))
            return 0
        }
        val minutes = DynamicParameterRegistry.snapshot().staleThresholdMinutes
        val server = source.server
        Suit.ioScope.launch {
            try {
                val stale = SuitService(handle).findStaleSuitDeliveries(minutes)
                server.execute {
                    if (stale.isEmpty()) {
                        source.sendSuccess(
                            { Component.literal("[Suit Admin] ${minutes}분 초과 stale DELIVERING 슈트가 없습니다.") },
                            false
                        )
                    } else {
                        source.sendSuccess(
                            { Component.literal("[Suit Admin] Stale DELIVERING 슈트 ${stale.size}건:") },
                            false
                        )
                        for (record in stale) {
                            source.sendSuccess(
                                { Component.literal("  ${StaleDeliveryMonitor.formatStaleSuitSummary(record)}") },
                                false
                            )
                        }
                    }
                }
            } catch (ex: Exception) {
                Suit.logger.error("Failed to list stale suit deliveries", ex)
                server.execute {
                    source.sendFailure(Component.literal("[Suit Admin] stale 슈트 조회 중 오류가 발생했습니다."))
                }
            }
        }
        return 1
    }

    private fun resolveStaleSuit(source: CommandSourceStack, rawUuid: String, rawAction: String): Int {
        val suitUuid = runCatching { UUID.fromString(rawUuid) }.getOrNull()
        if (suitUuid == null) {
            source.sendFailure(Component.literal("[Suit Admin] 유효하지 않은 UUID입니다: $rawUuid"))
            return 0
        }
        val action = when (rawAction.lowercase()) {
            "confirm", "confirm_delivered" -> StaleResolutionAction.CONFIRM_DELIVERED
            "reopen", "reopen_available" -> StaleResolutionAction.REOPEN_AVAILABLE
            else -> {
                source.sendFailure(Component.literal("[Suit Admin] action은 confirm 또는 reopen이어야 합니다."))
                return 0
            }
        }
        val handle = DatabaseManager.handleOrNull()
        if (handle == null) {
            source.sendFailure(Component.literal("[Suit Admin] 데이터베이스가 준비되지 않았습니다."))
            return 0
        }

        val server = source.server
        Suit.ioScope.launch {
            try {
                val resolved = SuitService(handle).resolveStaleSuitDelivery(suitUuid, action)
                server.execute {
                    if (resolved) {
                        source.sendSuccess(
                            { Component.literal("[Suit Admin] 슈트 $suitUuid 정산 상태를 $action 으로 수동 처리했습니다.") },
                            true
                        )
                    } else {
                        source.sendFailure(
                            Component.literal("[Suit Admin] 슈트 $suitUuid 을(를) 처리할 수 없습니다. (DELIVERING 상태가 아니거나 없음)")
                        )
                    }
                }
            } catch (ex: Exception) {
                Suit.logger.error("Failed to resolve stale suit {}", suitUuid, ex)
                server.execute {
                    source.sendFailure(Component.literal("[Suit Admin] stale 슈트 처리 중 오류가 발생했습니다."))
                }
            }
        }
        return 1
    }
}
