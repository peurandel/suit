package prd.minecraft.suit.exosuit.command

import com.mojang.brigadier.CommandDispatcher
import com.mojang.brigadier.arguments.StringArgumentType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.minecraft.ChatFormatting
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.network.chat.Component
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.EquipmentSlot
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.inventory.InventoryDelivery
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.exosuit.ArmoryCommitCoordinator
import prd.minecraft.suit.exosuit.ExosuitCarrierItem
import prd.minecraft.suit.exosuit.StandardSuitMk1Item
import prd.minecraft.suit.exosuit.SuitArmoryService
import prd.minecraft.suit.exosuit.SuitBlueprint
import prd.minecraft.suit.exosuit.SuitBlueprintRegistry
import prd.minecraft.suit.exosuit.SuitCarrierCodec
import prd.minecraft.suit.exosuit.SuitDeliveryReservation
import prd.minecraft.suit.exosuit.SuitFlightController
import prd.minecraft.suit.exosuit.SuitService
import prd.minecraft.suit.exosuit.gui.SuitArmoryGui
import prd.minecraft.suit.thread.ServerSessionGuard
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * `/suit` player command tree + `/ops suit` admin branch + `/suitdev suit` dev branch (`ADR-023`):
 * - `/suit buy|claim|info|blueprint|cipher|core|part`
 * - `/ops suit mint|blueprint|cipher|armory|core|part|stale split`
 * - `/suitdev suit impulse|armory|fire|tactical` (non-PROD / `SUIT_DEV_COMMANDS=true`)
 */
object SuitCommand {
    private val activeSuitClaimPlayers = ConcurrentHashMap.newKeySet<UUID>()

    fun register(dispatcher: CommandDispatcher<CommandSourceStack>) {
        dispatcher.register(
            Commands.literal("suit")
                .then(
                    Commands.literal("buy")
                        .executes { ctx ->
                            val player = ctx.source.playerOrException
                            if (SuitCoreRuntime.isShuttingDown) {
                                ctx.source.sendFailure(Component.literal("[Suit] 서버 종료 중에는 슈트를 구매할 수 없습니다."))
                                return@executes 0
                            }
                            if (!ServerSessionGuard.isLivePlayer(player)) {
                                ctx.source.sendFailure(Component.literal("[Suit] 사망 상태에서는 슈트를 구매할 수 없습니다. 리스폰 후 다시 시도하세요."))
                                return@executes 0
                            }
                            val params = DynamicParameterRegistry.snapshot()
                            if (!params.legacyDirectBuyEnabled) {
                                player.sendSystemMessage(
                                    Component.literal(
                                        "[Suit] 완제품 직구매가 비활성화되어 있습니다. `/suit core buy`로 물리 코어를 구매한 뒤 무기고 설비 블록(Armory Station)에서 조립하세요."
                                    ).withStyle(ChatFormatting.YELLOW)
                                )
                                return@executes 0
                            }
                            val blueprint = SuitBlueprintRegistry.defaultStandardBlueprint()
                            if (!blueprint.active) {
                                ctx.source.sendFailure(Component.literal("[Suit] 기본 슈트 설계도가 단종되어 직구매할 수 없습니다."))
                                return@executes 0
                            }
                            val spec = blueprint.toMk1CompatibilitySpec()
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
                            SuitCoreRuntime.ioScope.launch {
                                try {
                                    val service = SuitService(handle)
                                    val suit = service.purchaseSuitFromBlueprint(playerUuid, blueprint)
                                    if (suit == null) {
                                        ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) {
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
                                        ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) {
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
                                } catch (ex: CancellationException) {
                                    throw ex
                                } catch (ex: Exception) {
                                    SuitCoreRuntime.logger.error("Failed to purchase suit for {}", playerUuid, ex)
                                    ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) {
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
                            if (SuitCoreRuntime.isShuttingDown) {
                                ctx.source.sendFailure(Component.literal("[Suit] 서버 종료 중에는 대기 물품을 수령할 수 없습니다."))
                                return@executes 0
                            }
                            if (!ServerSessionGuard.isLivePlayer(player)) {
                                ctx.source.sendFailure(Component.literal("[Suit] 사망 상태에서는 물품을 수령할 수 없습니다. 리스폰 후 다시 시도하세요."))
                                return@executes 0
                            }
                            val handle = DatabaseManager.handleOrNull()
                            if (handle == null) {
                                ctx.source.sendFailure(Component.literal("[Suit] 데이터베이스가 아직 준비되지 않았습니다."))
                                return@executes 0
                            }

                            val server = ctx.source.server
                            val playerUuid = player.uuid
                            if (!activeSuitClaimPlayers.add(playerUuid)) {
                                player.sendSystemMessage(
                                    Component.literal("[Suit] 이미 대기 물품 수령이 진행 중입니다. 잠시 후 다시 시도하세요.")
                                        .withStyle(ChatFormatting.YELLOW)
                                )
                                return@executes 0
                            }

                            SuitCoreRuntime.ioScope.launch {
                                var handoffToChain = false
                                try {
                                    val suitService = SuitService(handle)
                                    val armoryService = SuitArmoryService(handle)
                                    val claimableSuits = suitService.listClaimableSuitsForOwner(playerUuid)
                                    val claimablePackages = armoryService.listClaimableArmoryDeliveries(playerUuid)
                                    if (claimableSuits.isEmpty() && claimablePackages.isEmpty()) {
                                        ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) {
                                            player.sendSystemMessage(Component.literal("[Suit] 수령 가능한 대기 슈트 또는 무기고 물품이 없습니다."))
                                        }
                                        return@launch
                                    }

                                    handoffToChain = true
                                    claimSuitsSequentially(
                                        server = server,
                                        handle = handle,
                                        player = player,
                                        playerUuid = playerUuid,
                                        suitUuids = claimableSuits.map { it.suitUuid },
                                        armoryDeliveryIds = claimablePackages.map { it.deliveryId },
                                        index = 0,
                                        deliveredCount = 0,
                                        deferredCount = 0
                                    )
                                } catch (ex: CancellationException) {
                                    throw ex
                                } catch (ex: Exception) {
                                    SuitCoreRuntime.logger.error("Failed to claim suits for {}", playerUuid, ex)
                                    ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) {
                                        player.sendSystemMessage(Component.literal("[Suit] 슈트 수령 중 오류가 발생했습니다."))
                                    }
                                } finally {
                                    if (!handoffToChain) {
                                        activeSuitClaimPlayers.remove(playerUuid)
                                    }
                                }
                            }
                            1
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
                                carrier.loadout?.let { loadout ->
                                    val armorCount = listOfNotNull(
                                        carrier.armorSnapshot?.headSnbt,
                                        carrier.armorSnapshot?.chestSnbt,
                                        carrier.armorSnapshot?.legsSnbt,
                                        carrier.armorSnapshot?.feetSnbt
                                    ).size
                                    val sealLabel = if (carrier.sealed) "영구봉인" else "재튜닝가능(${carrier.tuningCount}회)"
                                    player.sendSystemMessage(
                                        Component.literal(
                                            "  ↳ 전개: ${carrier.deploymentMode.displayName} | $sealLabel | 실물갑옷 ${armorCount}/4 | 실탄 -${(loadout.ballisticMitigation * 100).toInt()}% / 폭발 -${(loadout.explosionMitigation * 100).toInt()}% / 반동 -${(loadout.recoilReduction * 100).toInt()}%"
                                        ).withStyle(ChatFormatting.GRAY)
                                    )
                                }
                            } else {
                                player.sendSystemMessage(Component.literal("[Suit] 현재 장착 중인 슈트가 없습니다."))
                            }

                            val handle = DatabaseManager.handleOrNull() ?: return@executes 1
                            val server = ctx.source.server
                            val playerUuid = player.uuid
                            SuitCoreRuntime.ioScope.launch {
                                try {
                                    val records = SuitService(handle).listSuitsForOwner(playerUuid, limit = 5)
                                    ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) {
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
                                } catch (ex: CancellationException) {
                                    throw ex
                                } catch (ex: Exception) {
                                    SuitCoreRuntime.logger.error("Failed to list suits for {}", playerUuid, ex)
                                }
                            }
                            1
                        }
                )
                .then(SuitBlueprintSubcommand.build())
                .then(SuitCipherSubcommand.build())
                .then(SuitArmorySubcommand.buildCore())
                .then(SuitArmorySubcommand.buildPart())
        )

        prd.minecraft.suit.core.command.SuitCommandRegistry.registerOpsBranch {
            Commands.literal("suit")
                .requires { src -> prd.minecraft.suit.core.command.SuitCommandAuthz.isAdmin(src) }
                .then(
                    Commands.literal("mint")
                        .then(
                            Commands.argument("blueprintId", StringArgumentType.word())
                                .then(
                                    Commands.argument("reason", StringArgumentType.greedyString())
                                        .executes { ctx ->
                                            val source = ctx.source
                                            source.playerOrException
                                            val blueprintId = StringArgumentType.getString(ctx, "blueprintId")
                                            val reason = StringArgumentType.getString(ctx, "reason")
                                            if (blueprintId.isBlank() || SuitBlueprintRegistry.resolve(blueprintId) == null) {
                                                source.sendFailure(Component.literal("[Suit Admin] 등록되지 않은 설계도 ID입니다: $blueprintId"))
                                                return@executes 0
                                            }
                                            prd.minecraft.suit.core.command.OpsConfirmRegistry.promptConfirmation(
                                                source = source,
                                                summary = "슈트 즉시 발급: $blueprintId",
                                                reason = reason,
                                                authorize = { live -> prd.minecraft.suit.core.command.SuitCommandAuthz.isAdmin(live) }
                                            ) { liveSrc ->
                                                mintSuitFromBlueprintCommand(liveSrc, blueprintId, reason.trim())
                                            }
                                        }
                                )
                        )
                )
                .then(SuitBlueprintSubcommand.buildOps())
                .then(SuitCipherSubcommand.buildAdminCipher())
                .then(SuitArmorySubcommand.buildAdminArmory())
                .then(SuitArmorySubcommand.buildAdminCore())
                .then(SuitArmorySubcommand.buildAdminPart())
                .then(
                    Commands.literal("stale")
                        .then(
                            Commands.literal("split")
                                .then(
                                    Commands.argument("deliveryId", StringArgumentType.word())
                                        .then(
                                            Commands.argument("remainingIndices", StringArgumentType.string())
                                                .then(
                                                    Commands.argument("reason", StringArgumentType.greedyString())
                                                        .executes { ctx ->
                                                            val deliveryId = StringArgumentType.getString(ctx, "deliveryId")
                                                            val indices = StringArgumentType.getString(ctx, "remainingIndices")
                                                            val reason = StringArgumentType.getString(ctx, "reason")
                                                            prd.minecraft.suit.core.command.OpsConfirmRegistry.promptConfirmation(
                                                                source = ctx.source,
                                                                summary = "무기고 Stale 부분 분할 복구: $deliveryId (indices=$indices)",
                                                                reason = reason,
                                                                authorize = { live -> prd.minecraft.suit.core.command.SuitCommandAuthz.isAdmin(live) }
                                                            ) { liveSrc ->
                                                                resolveStaleArmorySplit(liveSrc, deliveryId, indices, reason.trim())
                                                            }
                                                        }
                                                )
                                        )
                                )
                        )
                )
        }

        prd.minecraft.suit.core.command.SuitCommandRegistry.registerDevBranch {
            Commands.literal("suit")
                .then(
                    Commands.literal("impulse")
                        .executes { ctx ->
                            if (SuitFlightController.tryTriggerImpulse(ctx.source.playerOrException)) 1 else 0
                        }
                )
                .then(SuitArmorySubcommand.buildArmory())
                .then(SuitArmorySubcommand.buildFire())
                .then(SuitArmorySubcommand.buildTactical())
        }

        prd.minecraft.suit.core.command.SuitCommandRegistry.registerHelpTopic(
            prd.minecraft.suit.core.command.HelpTopic(
                topic = "suit",
                title = "엑소슈트 & 청사진 (/suit)",
                summary = "슈트 상태 조회, 미수령 슈트 수령, 코어/부품 목록, 로드아웃 청사진(UUID/SLB1:) 가져오기입니다.",
                examples = listOf(
                    "/suit info" to "장착 중 슈트 상태 및 최근 이력",
                    "/suit claim" to "미수령 슈트/무기고 패키지 수령",
                    "/suit core list" to "슈트 코어 목록 조회",
                    "/suit part list" to "기능 부품 목록 조회",
                    "/suit blueprint info " to "설계도 또는 공유 청사진 UUID 조회",
                    "/suit blueprint import " to "클립보드 청사진(UUID / SLB1:) 가져오기"
                )
            )
        )
        prd.minecraft.suit.core.command.SuitCommandRegistry.registerMenuEntry(
            prd.minecraft.suit.core.command.MenuEntry(
                id = "suit",
                label = "엑소슈트 정보 (/suit)",
                description = "장착 상태 · 미수령 수령 · 청사진",
                icon = { net.minecraft.world.item.Items.NETHERITE_CHESTPLATE },
                order = 20,
                onClick = { p ->
                    p.level().server.commands.performPrefixedCommand(p.createCommandSourceStack(), "suit info")
                }
            )
        )
    }

    private fun mintSuitFromBlueprintCommand(source: CommandSourceStack, blueprintId: String, reason: String): Int {
        if (reason.isBlank()) {
            source.sendFailure(Component.literal("[Suit Admin] 감사 사유(reason)는 필수이며 비워둘 수 없습니다."))
            return 0
        }
        val player = source.playerOrException
        if (SuitCoreRuntime.isShuttingDown) {
            source.sendFailure(Component.literal("[Suit Admin] 서버 종료 중에는 슈트를 발급할 수 없습니다."))
            return 0
        }
        if (!ServerSessionGuard.isLivePlayer(player)) {
            source.sendFailure(Component.literal("[Suit Admin] 사망 상태에서는 슈트를 발급받을 수 없습니다."))
            return 0
        }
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
        SuitCoreRuntime.logger.warn(
            "Admin {} confirmed /ops suit mint blueprint={} (reason='{}')",
            playerUuid, blueprintId, reason
        )
        SuitCoreRuntime.ioScope.launch {
            try {
                val service = SuitService(handle)
                val suit = service.mintSuitFromBlueprint(playerUuid, blueprint)
                val reservation = service.reserveSuitDelivery(playerUuid, suit.suitUuid)
                if (reservation == null) {
                    ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) {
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
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to mint suit {} for {}", blueprintId, playerUuid, ex)
                ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) {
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
        onDisconnected: () -> Unit = {},
        onValidatedResult: (delivered: Boolean) -> Unit
    ) {
        // C-01 defense-in-depth: avoid server.execute bounce during shutdown; release DELIVERING -> AVAILABLE directly on ioScope.
        if (SuitCoreRuntime.isShuttingDown) {
            SuitCoreRuntime.ioScope.launch {
                try {
                    SuitService(handle).finishSuitDelivery(
                        suitUuid = reservation.suitUuid,
                        deliveryToken = reservation.deliveryToken,
                        delivered = false
                    )
                } catch (ex: CancellationException) {
                    throw ex
                } catch (ex: Exception) {
                    SuitCoreRuntime.logger.error(
                        "CRITICAL: finishSuitDelivery shutdown release failed (suitUuid={}, token={})",
                        reservation.suitUuid, reservation.deliveryToken, ex
                    )
                } finally {
                    onDisconnected()
                }
            }
            return
        }

        ServerSessionGuard.runWithSessionCheck(
            runtime = ServerSessionGuard.minecraftRuntime(server),
            playerUuid = playerUuid,
            expectedSession = player,
            onValidSession = { activePlayer ->
                if (SuitCoreRuntime.isShuttingDown) {
                    false
                } else {
                    val boundStack = buildCarrierStackForReservation(reservation)
                    InventoryDelivery.insertUpTo(activePlayer.inventory, boundStack, 1).inserted == 1
                }
            },
            onInvalidSession = { false }
        ) { stillSameSession, delivered ->
            SuitCoreRuntime.ioScope.launch {
                try {
                    var dbAcked = false
                    var lastErr: Exception? = null
                    for (attempt in 1..3) {
                        try {
                            dbAcked = SuitService(handle).finishSuitDelivery(
                                suitUuid = reservation.suitUuid,
                                deliveryToken = reservation.deliveryToken,
                                delivered = delivered
                            )
                            lastErr = null
                            break
                        } catch (ex: CancellationException) {
                            throw ex
                        } catch (ex: Exception) {
                            lastErr = ex
                            if (attempt < 3) kotlinx.coroutines.delay(attempt * 150L)
                        }
                    }
                    if (lastErr != null || !dbAcked) {
                        SuitCoreRuntime.logger.error(
                            "CRITICAL: finishSuitDelivery failed or returned false after insert={} (suitUuid={}, token={}, acked={})",
                            delivered, reservation.suitUuid, reservation.deliveryToken, dbAcked, lastErr
                        )
                    }

                    if (stillSameSession && !SuitCoreRuntime.isShuttingDown) {
                        ServerSessionGuard.runWithSessionCheck(
                            runtime = ServerSessionGuard.minecraftRuntime(server),
                            playerUuid = playerUuid,
                            expectedSession = player,
                            onValidSession = {
                                if (dbAcked) {
                                    onValidatedResult(delivered)
                                } else {
                                    onDisconnected()
                                    player.sendSystemMessage(
                                        Component.literal(
                                            "[Suit] DB 지급 상태 확정이 지연되었습니다(보존됨). 중복 지급 방지를 위해 관리자에게 suitUuid=${reservation.suitUuid} 감사를 요청하세요."
                                        ).withStyle(ChatFormatting.RED)
                                    )
                                }
                                true
                            },
                            onInvalidSession = {
                                onDisconnected()
                                false
                            }
                        ) { _, _ -> }
                    } else {
                        onDisconnected()
                    }
                } catch (ex: CancellationException) {
                    onDisconnected()
                    throw ex
                } catch (ex: Throwable) {
                    onDisconnected()
                    throw ex
                }
            }
        }
    }

    internal fun clearInFlightForShutdown() {
        activeSuitClaimPlayers.clear()
    }

    private fun buildCarrierStackForReservation(reservation: SuitDeliveryReservation): net.minecraft.world.item.ItemStack =
        ExosuitCarrierItem.createFromReservationSnapshot(reservation)

    private fun claimSuitsSequentially(
        server: MinecraftServer,
        handle: DatabaseHandle,
        player: ServerPlayer,
        playerUuid: UUID,
        suitUuids: List<UUID>,
        armoryDeliveryIds: List<UUID>,
        index: Int,
        deliveredCount: Int,
        deferredCount: Int
    ) {
        if (SuitCoreRuntime.isShuttingDown) {
            activeSuitClaimPlayers.remove(playerUuid)
            return
        }
        if (index >= suitUuids.size) {
            claimArmoryDeliveriesSequentially(
                server = server,
                handle = handle,
                player = player,
                playerUuid = playerUuid,
                deliveryIds = armoryDeliveryIds,
                index = 0,
                suitsDelivered = deliveredCount,
                suitsDeferred = deferredCount,
                armoryItemsDelivered = 0,
                armoryItemsDeferred = 0
            )
            return
        }

        val suitUuid = suitUuids[index]
        SuitCoreRuntime.ioScope.launch {
            val reservation = try {
                SuitService(handle).reserveSuitDelivery(playerUuid, suitUuid)
            } catch (ex: CancellationException) {
                activeSuitClaimPlayers.remove(playerUuid)
                throw ex
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to reserve suit {} for {}", suitUuid, playerUuid, ex)
                null
            }

            if (reservation == null) {
                claimSuitsSequentially(
                    server, handle, player, playerUuid, suitUuids, armoryDeliveryIds, index + 1,
                    deliveredCount, deferredCount
                )
                return@launch
            }

            deliverReservedSuit(
                server = server,
                handle = handle,
                player = player,
                playerUuid = playerUuid,
                reservation = reservation,
                onDisconnected = { activeSuitClaimPlayers.remove(playerUuid) }
            ) { delivered ->
                if (!delivered) {
                    // Inventory has no empty slot for remaining suits; stop reserving further suits immediately.
                    val remainingSuits = suitUuids.size - index
                    claimArmoryDeliveriesSequentially(
                        server = server,
                        handle = handle,
                        player = player,
                        playerUuid = playerUuid,
                        deliveryIds = armoryDeliveryIds,
                        index = 0,
                        suitsDelivered = deliveredCount,
                        suitsDeferred = deferredCount + remainingSuits,
                        armoryItemsDelivered = 0,
                        armoryItemsDeferred = 0
                    )
                } else {
                    claimSuitsSequentially(
                        server, handle, player, playerUuid, suitUuids, armoryDeliveryIds, index + 1,
                        deliveredCount + 1, deferredCount
                    )
                }
            }
        }
    }

    private fun claimArmoryDeliveriesSequentially(
        server: MinecraftServer,
        handle: DatabaseHandle,
        player: ServerPlayer,
        playerUuid: UUID,
        deliveryIds: List<UUID>,
        index: Int,
        suitsDelivered: Int,
        suitsDeferred: Int,
        armoryItemsDelivered: Int,
        armoryItemsDeferred: Int
    ) {
        if (SuitCoreRuntime.isShuttingDown) {
            activeSuitClaimPlayers.remove(playerUuid)
            return
        }
        if (index >= deliveryIds.size) {
            activeSuitClaimPlayers.remove(playerUuid)
            ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) {
                val totalDelivered = suitsDelivered + armoryItemsDelivered
                val totalDeferred = suitsDeferred + armoryItemsDeferred
                val detail = buildString {
                    append("슈트 ${suitsDelivered}기")
                    if (armoryItemsDelivered > 0 || deliveryIds.isNotEmpty()) {
                        append(", 무기고 물품 ${armoryItemsDelivered}개")
                    }
                    if (totalDeferred > 0) {
                        append(" (공간 부족 보류 ${totalDeferred}건)")
                    }
                }
                player.sendSystemMessage(
                    Component.literal("[Suit] 대기 물품 수령 완료: $detail")
                        .withStyle(if (totalDelivered > 0) ChatFormatting.GREEN else ChatFormatting.YELLOW)
                )
            }
            return
        }

        val deliveryId = deliveryIds[index]
        SuitCoreRuntime.ioScope.launch {
            val armoryService = SuitArmoryService(handle)
            val reservation = try {
                armoryService.reserveArmoryDelivery(playerUuid, deliveryId)
            } catch (ex: CancellationException) {
                activeSuitClaimPlayers.remove(playerUuid)
                throw ex
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to reserve armory delivery {} for {}", deliveryId, playerUuid, ex)
                null
            }
            if (reservation == null) {
                claimArmoryDeliveriesSequentially(
                    server, handle, player, playerUuid, deliveryIds, index + 1,
                    suitsDelivered, suitsDeferred, armoryItemsDelivered, armoryItemsDeferred
                )
                return@launch
            }

            val coordinator = ArmoryCommitCoordinator(
                armoryService = armoryService,
                suitService = SuitService(handle),
                runtime = ServerSessionGuard.minecraftRuntime(server),
                adapter = SuitArmoryGui.createPlayerDeliveryAdapter(null)
            )
            coordinator.deliverReservedArmoryPackage(playerUuid, player, reservation) { validSession, delivered, remaining ->
                if (!validSession || SuitCoreRuntime.isShuttingDown) {
                    activeSuitClaimPlayers.remove(playerUuid)
                    return@deliverReservedArmoryPackage
                }
                if (delivered == 0 && remaining > 0) {
                    // Inventory could not fit any entry of this package; stop reserving further packages.
                    val remainingPackages = (deliveryIds.size - index - 1).coerceAtLeast(0)
                    claimArmoryDeliveriesSequentially(
                        server = server,
                        handle = handle,
                        player = player,
                        playerUuid = playerUuid,
                        deliveryIds = deliveryIds,
                        index = deliveryIds.size,
                        suitsDelivered = suitsDelivered,
                        suitsDeferred = suitsDeferred,
                        armoryItemsDelivered = armoryItemsDelivered,
                        armoryItemsDeferred = armoryItemsDeferred + remaining + remainingPackages
                    )
                    return@deliverReservedArmoryPackage
                }
                claimArmoryDeliveriesSequentially(
                    server, handle, player, playerUuid, deliveryIds, index + 1,
                    suitsDelivered, suitsDeferred,
                    armoryItemsDelivered + delivered,
                    armoryItemsDeferred + remaining
                )
            }
        }
    }

    private fun resolveStaleArmorySplit(
        source: CommandSourceStack,
        rawUuid: String,
        rawRemainingIndices: String,
        reason: String
    ): Int {
        val targetUuid = runCatching { UUID.fromString(rawUuid.trim()) }.getOrNull()
        if (targetUuid == null) {
            source.sendFailure(Component.literal("[Suit Admin] 유효하지 않은 UUID입니다: $rawUuid"))
            return 0
        }
        val handle = DatabaseManager.handleOrNull()
        if (handle == null) {
            source.sendFailure(Component.literal("[Suit Admin] 데이터베이스가 준비되지 않았습니다."))
            return 0
        }
        val tokens = rawRemainingIndices
            .split(',', ' ')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (tokens.isEmpty()) {
            source.sendFailure(
                Component.literal("[Suit Admin] 사용법: /ops suit stale split <deliveryId> <미지급인덱스,예:\"1,2\"> <reason>")
            )
            return 0
        }
        val parsedIndices = linkedSetOf<Int>()
        for (token in tokens) {
            val idx = token.toIntOrNull()
            if (idx == null || idx < 0) {
                source.sendFailure(Component.literal("[Suit Admin] 유효하지 않은 인덱스입니다: $token (0 이상 정수)"))
                return 0
            }
            parsedIndices.add(idx)
        }
        val minAgeMinutes = DynamicParameterRegistry.snapshot().staleThresholdMinutes
            .coerceIn(1L, SuitService.MAX_STALE_MINUTES)
        val operatorUuid = source.player?.uuid
        val server = source.server
        SuitCoreRuntime.ioScope.launch {
            try {
                val childId = SuitArmoryService(handle).resolveStaleArmoryDeliveryPartial(
                    deliveryId = targetUuid,
                    remainingIndices = parsedIndices,
                    minAgeMinutes = minAgeMinutes
                )
                if (childId != null) {
                    SuitCoreRuntime.logger.warn(
                        "Operator {} manually partial-split stale armory delivery {} (remainingIndices={}, childDeliveryId={}, reason='{}')",
                        operatorUuid ?: "CONSOLE/SYSTEM", targetUuid, parsedIndices, childId, reason
                    )
                }
                server.execute {
                    if (childId != null) {
                        source.sendSuccess(
                            {
                                Component.literal(
                                    "[Suit Admin] 무기고 물품 $targetUuid 부분 복구 완료: 원 행 DELIVERED 확정 + 미지급 인덱스 ${parsedIndices.sorted()} → 신규 AVAILABLE 행 $childId 생성"
                                )
                            },
                            true
                        )
                    } else {
                        source.sendFailure(
                            Component.literal(
                                "[Suit Admin] $targetUuid 을(를) 부분 복구할 수 없습니다. (DELIVERING 무기고 행이 아니거나 최소 대기 시간 ${minAgeMinutes}분 미경과)"
                            )
                        )
                    }
                }
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: IllegalArgumentException) {
                server.execute {
                    source.sendFailure(Component.literal("[Suit Admin] 부분 복구 거부: ${ex.message}"))
                }
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to partial-split stale armory delivery {}", targetUuid, ex)
                server.execute {
                    source.sendFailure(Component.literal("[Suit Admin] stale 부분 복구 중 오류가 발생했습니다."))
                }
            }
        }
        return 1
    }
}
