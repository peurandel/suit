package prd.minecraft.suit.exosuit.command

import com.mojang.brigadier.CommandDispatcher
import com.mojang.brigadier.arguments.StringArgumentType
import eu.pb4.sgui.api.elements.GuiElementBuilder
import eu.pb4.sgui.api.gui.SimpleGui
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.minecraft.ChatFormatting
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.network.chat.Component
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.inventory.MenuType
import net.minecraft.world.item.Items
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.gui.SuitGuiApi
import prd.minecraft.suit.core.gui.SuitGuiLayout
import prd.minecraft.suit.core.gui.SuitUiSounds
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
import prd.minecraft.suit.exosuit.legacyDirectBuyEnabled
import prd.minecraft.suit.thread.ServerSessionGuard
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * `/suit` player command tree + `/ops suit` admin branch + `/suitdev suit` dev branch (`ADR-023`):
 * - `/suit|buy|claim|info|blueprint|cipher|core|part|help`
 * - `/ops suit mint|blueprint|cipher|armory|core|part|stale split`
 * - `/suitdev suit impulse|armory|fire|tactical` (non-PROD / `SUIT_DEV_COMMANDS=true`)
 */
object SuitCommand {
    private val activeSuitClaimPlayers = ConcurrentHashMap.newKeySet<UUID>()

    fun register(dispatcher: CommandDispatcher<CommandSourceStack>) {
        dispatcher.register(
            Commands.literal("suit")
                .executes { ctx ->
                    openSuitOverviewGui(ctx.source.playerOrException)
                    1
                }
                .then(
                    Commands.literal("buy")
                        .executes { ctx ->
                            val player = ctx.source.playerOrException
                            if (SuitCoreRuntime.isShuttingDown) {
                                ctx.source.sendFailure(Component.literal("[슈트] 서버 종료 중에는 슈트를 구매할 수 없습니다."))
                                return@executes 0
                            }
                            if (!ServerSessionGuard.isLivePlayer(player)) {
                                ctx.source.sendFailure(Component.literal("[슈트] 사망 상태에서는 슈트를 구매할 수 없습니다. 리스폰 후 다시 시도하세요."))
                                return@executes 0
                            }
                            val params = DynamicParameterRegistry.snapshot()
                            if (!params.legacyDirectBuyEnabled) {
                                player.sendSystemMessage(
                                    Component.literal(
                                        "[슈트] 완제품 직구매가 비활성화되어 있습니다. /suit core buy 로 물리 코어를 구매한 뒤 무기고 설비 블록에서 조립하세요."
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
                                                    "[슈트] ${spec.displayName} 구매가 완료되었습니다. /suit claim 으로 수령하세요. (코드 ${suit.suitUuid.toString().take(8)})"
                                                ).withStyle(ChatFormatting.YELLOW)
                                            )
                                        }
                                        return@launch
                                    }

                                    deliverReservedSuit(server, handle, player, playerUuid, reservation) { delivered ->
                                        if (delivered) {
                                            player.sendSystemMessage(
                                                Component.literal(
                                                    "[슈트] ${spec.displayName} 구매 및 지급 완료! (-${spec.purchasePrice} 코인, 코드 ${suit.suitUuid.toString().take(8)})"
                                                ).withStyle(ChatFormatting.GREEN)
                                            )
                                        } else {
                                            player.sendSystemMessage(
                                                Component.literal(
                                                    "[슈트] ${spec.displayName} 구매 완료(-${spec.purchasePrice} 코인). 인벤토리 공간 부족으로 보관 중이니 /suit claim 으로 수령하세요. (코드 ${suit.suitUuid.toString().take(8)})"
                                                ).withStyle(ChatFormatting.YELLOW)
                                            )
                                        }
                                    }
                                } catch (ex: CancellationException) {
                                    throw ex
                                } catch (ex: IllegalStateException) {
                                    val msg = ex.message ?: "[슈트] 현재 슈트/무기고 작업이 일시 중단되었습니다."
                                    ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) { live ->
                                        live.sendSystemMessage(Component.literal(msg).withStyle(ChatFormatting.RED))
                                    }
                                } catch (ex: Exception) {
                                    SuitCoreRuntime.logger.error("Failed to purchase suit for {}", playerUuid, ex)
                                    ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) { live ->
                                        live.sendSystemMessage(Component.literal("[슈트] 슈트 구매 중 오류가 발생했습니다.").withStyle(ChatFormatting.RED))
                                    }
                                }
                            }
                            1
                        }
                )
                .then(
                    Commands.literal("claim")
                        .executes { ctx ->
                            triggerClaimAll(ctx.source.playerOrException)
                        }
                )
                .then(
                    Commands.literal("help")
                        .executes { ctx ->
                            prd.minecraft.suit.core.command.SuitCommandRegistry.showHelpTopic(ctx.source, "suit")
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
                                    "연료 ${it.fuel}/${carrier.bakedSpec.maxFuel}, 발열 ${it.heat.toInt()}°C, 추진 ${it.charges}/${carrier.bakedSpec.maxImpulseCharges}"
                                } ?: "대기 중"
                                val cipherInfo = if (carrier.cipher.isEncrypted) {
                                    "암호 잠금 (${carrier.cipher.decryptionProgress}/${carrier.cipher.encryptionStrength})"
                                } else {
                                    "비암호화"
                                }
                                player.sendSystemMessage(
                                    Component.literal(
                                        "[슈트] 장착 중: ${carrier.identity.displayName} (${equippedUuid.toString().take(8)}) | $fuelInfo | $cipherInfo"
                                    ).withStyle(ChatFormatting.AQUA)
                                )
                                carrier.loadout?.let { loadout ->
                                    val armorCount = listOfNotNull(
                                        carrier.armorSnapshot?.headSnbt,
                                        carrier.armorSnapshot?.chestSnbt,
                                        carrier.armorSnapshot?.legsSnbt,
                                        carrier.armorSnapshot?.feetSnbt
                                    ).size
                                    val sealLabel = if (carrier.sealed) "영구 봉인" else "재튜닝 가능(${carrier.tuningCount}회)"
                                    player.sendSystemMessage(
                                        Component.literal(
                                            "  ↳ 전개: ${carrier.deploymentMode.displayName} | $sealLabel | 실물 갑옷 ${armorCount}/4 | 실탄 -${(loadout.ballisticMitigation * 100).toInt()}% / 폭발 -${(loadout.explosionMitigation * 100).toInt()}% / 반동 -${(loadout.recoilReduction * 100).toInt()}%"
                                        ).withStyle(ChatFormatting.GRAY)
                                    )
                                }
                            } else {
                                player.sendSystemMessage(Component.literal("[슈트] 현재 장착 중인 슈트가 없습니다."))
                            }

                            val handle = DatabaseManager.handleOrNull() ?: return@executes 1
                            val server = ctx.source.server
                            val playerUuid = player.uuid
                            SuitCoreRuntime.ioScope.launch {
                                try {
                                    val records = SuitService(handle).listSuitsForOwner(playerUuid, limit = 5)
                                    ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) {
                                        if (records.isNotEmpty()) {
                                            player.sendSystemMessage(Component.literal("[슈트] 최근 슈트 이력 (${records.size}건):"))
                                            for (r in records) {
                                                val stateKr = when (r.status.name) {
                                                    "ACTIVE" -> "가동 중"
                                                    "DESTROYED" -> "파괴됨"
                                                    else -> r.status.name
                                                }
                                                val delivKr = when (r.deliveryStatus.name) {
                                                    "AVAILABLE" -> "수령 대기"
                                                    "DELIVERING" -> "지급 확인 중"
                                                    "DELIVERED" -> "지급 완료"
                                                    else -> r.deliveryStatus.name
                                                }
                                                val cause = r.destructionCause?.let { " (사유: $it)" } ?: ""
                                                player.sendSystemMessage(
                                                    Component.literal(
                                                        "  - ${r.suitUuid.toString().take(8)} | $stateKr / $delivKr$cause"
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
                        .executes { ctx -> mintSuitFromBlueprintCommand(ctx.source, SuitBlueprint.STANDARD_MK1.blueprintId) }
                        .then(
                            Commands.argument("blueprintId", StringArgumentType.word())
                                .executes { ctx -> mintSuitFromBlueprintCommand(ctx.source, StringArgumentType.getString(ctx, "blueprintId")) }
                        )
                )
                .then(SuitBlueprintSubcommand.buildOps())
                .then(SuitCipherSubcommand.buildAdminCipher())
                .then(SuitArmorySubcommand.buildAdminArmory())
                .then(SuitArmorySubcommand.buildAdminCore())
                .then(SuitArmorySubcommand.buildAdminPart())
                .then(SuitArmorySubcommand.buildAdminStarterTerminal())
                .then(SuitArmorySubcommand.buildAdminStarterGrant())
                .then(SuitArmorySubcommand.buildAdminStarterGrantOnline())
                .then(SuitArmorySubcommand.buildAdminStarterCore())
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
                summary = "슈트 상태 조회, 미수령 슈트 수령, 코어/부품 목록, 로드아웃 청사진 가져오기를 관리합니다.",
                examples = listOf(
                    "/suit" to "엑소슈트 통합 관리 GUI 열기",
                    "/suit info" to "장착 중 슈트 상태 및 최근 이력",
                    "/suit claim" to "미수령 슈트 및 무기고 부품 수령",
                    "/suit core list" to "슈트 코어 목록 조회",
                    "/suit part list" to "기능 부품 목록 조회",
                    "/suit blueprint info " to "설계도 또는 공유 청사진 ID 조회",
                    "/suit blueprint import " to "공유받은 청사진 ID 또는 공유 코드 가져오기"
                )
            )
        )
        prd.minecraft.suit.core.command.SuitCommandRegistry.registerMenuEntry(
            prd.minecraft.suit.core.command.MenuEntry(
                id = "suit",
                label = "엑소슈트 관리 (/suit)",
                description = "장착 상태 · 미수령 수령 · 코어 · 부품 · 청사진",
                icon = { Items.NETHERITE_CHESTPLATE },
                order = 20,
                onClick = { p -> openSuitOverviewGui(p) }
            )
        )
    }

    private fun openSuitOverviewGui(player: ServerPlayer) {
        SuitGuiApi.prepareGuiOpen(player, "suit_overview")
        val chest = player.getItemBySlot(EquipmentSlot.CHEST)
        val carrier = SuitCarrierCodec.readActiveFromStack(chest)
        val equippedUuid = carrier?.identity?.suitUuid
        val runtime = equippedUuid?.let { SuitFlightController.getStateSnapshot(it) } ?: carrier?.runtimeState
        val starterEnabled = runCatching {
            DynamicParameterRegistry.snapshot().rawValueOrNull("mothership.starter_supply.enabled")?.toBooleanStrictOrNull() ?: true
        }.getOrDefault(true)

        val gui = object : SimpleGui(MenuType.GENERIC_9x3, player, false) {
            init {
                setLockPlayerInventory(true)
                title = Component.literal("엑소슈트 관리 (/suit)")

                val equippedItem = if (carrier != null && equippedUuid != null) {
                    val fuelStr = runtime?.let {
                        "연료 ${it.fuel}/${carrier.bakedSpec.maxFuel} · 발열 ${it.heat.toInt()}°C · 추진 ${it.charges}/${carrier.bakedSpec.maxImpulseCharges}"
                    } ?: "대기 중"
                    val armorCount = listOfNotNull(
                        carrier.armorSnapshot?.headSnbt,
                        carrier.armorSnapshot?.chestSnbt,
                        carrier.armorSnapshot?.legsSnbt,
                        carrier.armorSnapshot?.feetSnbt
                    ).size
                    val sealLabel = if (carrier.sealed) "영구 봉인" else "재튜닝 가능"
                    GuiElementBuilder(Items.NETHERITE_CHESTPLATE)
                        .setName(Component.literal("장착 중: ${carrier.identity.displayName}").withStyle(ChatFormatting.AQUA))
                        .addLoreLine(Component.literal(fuelStr).withStyle(ChatFormatting.DARK_AQUA))
                        .addLoreLine(Component.literal("전개: ${carrier.deploymentMode.displayName} · $sealLabel · 갑옷 ${armorCount}/4").withStyle(ChatFormatting.GRAY))
                        .addLoreLine(Component.literal("클릭 시 상세 정보 및 최근 이력을 채팅에 표시합니다.").withStyle(ChatFormatting.YELLOW))
                } else {
                    GuiElementBuilder(Items.IRON_CHESTPLATE)
                        .setName(Component.literal("장착 중인 슈트가 없습니다").withStyle(ChatFormatting.YELLOW))
                        .addLoreLine(Component.literal("물리 코어를 구매해 무기고 설비에서 슈트를 조립하세요.").withStyle(ChatFormatting.GRAY))
                        .addLoreLine(
                            Component.literal(
                                if (starterEnabled) "초보자는 /hub supply 에서 초기 보급을 받을 수 있습니다."
                                else "클릭 시 최근 슈트 이력을 조회합니다."
                            ).withStyle(ChatFormatting.AQUA)
                        )
                }
                setSlot(
                    10,
                    equippedItem
                        .setCallback(Runnable {
                            SuitUiSounds.playClick(player)
                            close()
                            player.level().server.commands.performPrefixedCommand(player.createCommandSourceStack(), "suit info")
                        })
                        .build()
                )

                setSlot(
                    11,
                    GuiElementBuilder(Items.CHEST)
                        .setName(Component.literal("대기 슈트·부품 수령").withStyle(ChatFormatting.GREEN))
                        .addLoreLine(Component.literal("미수령 슈트와 반환 부품을 인벤토리로 수령합니다.").withStyle(ChatFormatting.GRAY))
                        .setCallback(Runnable {
                            SuitUiSounds.playClick(player)
                            close()
                            triggerClaimAll(player)
                        })
                        .build()
                )

                setSlot(
                    12,
                    GuiElementBuilder(Items.HEART_OF_THE_SEA)
                        .setName(Component.literal("슈트 코어 목록").withStyle(ChatFormatting.GOLD))
                        .addLoreLine(Component.literal("구매 가능한 코어 종류와 슬롯 사양을 확인합니다.").withStyle(ChatFormatting.GRAY))
                        .setCallback(Runnable {
                            SuitUiSounds.playClick(player)
                            close()
                            player.level().server.commands.performPrefixedCommand(player.createCommandSourceStack(), "suit core list")
                        })
                        .build()
                )

                setSlot(
                    13,
                    GuiElementBuilder(Items.COMPARATOR)
                        .setName(Component.literal("기능 부품 목록").withStyle(ChatFormatting.AQUA))
                        .addLoreLine(Component.literal("장갑 · 추진 · 무장 · 전술 · 소프트웨어 부품을 조회합니다.").withStyle(ChatFormatting.GRAY))
                        .setCallback(Runnable {
                            SuitUiSounds.playClick(player)
                            close()
                            player.level().server.commands.performPrefixedCommand(player.createCommandSourceStack(), "suit part list")
                        })
                        .build()
                )

                setSlot(
                    14,
                    GuiElementBuilder(Items.FILLED_MAP)
                        .setName(Component.literal("내 청사진 목록").withStyle(ChatFormatting.LIGHT_PURPLE))
                        .addLoreLine(Component.literal("저장된 슈트 로드아웃 청사진을 확인합니다.").withStyle(ChatFormatting.GRAY))
                        .setCallback(Runnable {
                            SuitUiSounds.playClick(player)
                            close()
                            player.level().server.commands.performPrefixedCommand(player.createCommandSourceStack(), "suit blueprint list")
                        })
                        .build()
                )

                setSlot(
                    16,
                    GuiElementBuilder(Items.BOOK)
                        .setName(Component.literal("운용 조작 안내").withStyle(ChatFormatting.WHITE))
                        .addLoreLine(Component.literal("1. 웅크리기 + F: 슈트 전투/운용 모드 전환").withStyle(ChatFormatting.GRAY))
                        .addLoreLine(Component.literal("2. 웅크리기 + 점프: 추진 도약 발동").withStyle(ChatFormatting.GRAY))
                        .addLoreLine(Component.literal("3. 무기고 설비 블록을 설치해 슈트를 조립·튜닝하세요.").withStyle(ChatFormatting.AQUA))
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
        SuitUiSounds.playClick(player)
        gui.open()
    }

    fun triggerClaimAll(player: ServerPlayer, onComplete: () -> Unit = {}): Int {
        if (SuitCoreRuntime.isShuttingDown) {
            player.sendSystemMessage(Component.literal("[Suit] 서버 종료 중에는 슈트를 수령할 수 없습니다.").withStyle(ChatFormatting.RED))
            onComplete()
            return 0
        }
        if (!ServerSessionGuard.isLivePlayer(player)) {
            player.sendSystemMessage(Component.literal("[Suit] 사망 상태에서는 슈트를 수령할 수 없습니다. 리스폰 후 다시 시도하세요.").withStyle(ChatFormatting.RED))
            onComplete()
            return 0
        }
        val handle = DatabaseManager.handleOrNull()
        if (handle == null) {
            player.sendSystemMessage(Component.literal("[Suit] 데이터베이스가 준비되지 않았습니다.").withStyle(ChatFormatting.RED))
            onComplete()
            return 0
        }
        val playerUuid = player.uuid
        if (!activeSuitClaimPlayers.add(playerUuid)) {
            player.sendSystemMessage(Component.literal("[Suit] 이미 대기 물품 수령을 처리 중입니다.").withStyle(ChatFormatting.YELLOW))
            onComplete()
            return 0
        }
        val server = player.level().server
        SuitCoreRuntime.ioScope.launch {
            try {
                val suitIds = SuitService(handle).listClaimableSuitsForOwner(playerUuid).map { it.suitUuid }
                val armoryIds = SuitArmoryService(handle).listClaimableArmoryDeliveries(playerUuid).map { it.deliveryId }
                if (suitIds.isEmpty() && armoryIds.isEmpty()) {
                    activeSuitClaimPlayers.remove(playerUuid)
                    ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) { live ->
                        live.sendSystemMessage(
                            Component.literal("[Suit] 수령 가능한 대기 슈트 및 무기고 물품이 없습니다.")
                                .withStyle(ChatFormatting.YELLOW)
                        )
                    }
                    runCatching { server.execute { onComplete() } }
                    return@launch
                }
                claimSuitsSequentially(
                    server = server,
                    handle = handle,
                    player = player,
                    playerUuid = playerUuid,
                    suitUuids = suitIds,
                    armoryDeliveryIds = armoryIds,
                    index = 0,
                    deliveredCount = 0,
                    deferredCount = 0,
                    onComplete = onComplete
                )
            } catch (ex: CancellationException) {
                activeSuitClaimPlayers.remove(playerUuid)
                runCatching { server.execute { onComplete() } }
                throw ex
            } catch (ex: Exception) {
                activeSuitClaimPlayers.remove(playerUuid)
                SuitCoreRuntime.logger.error("Failed to list claimable suits/armory packages for {}", playerUuid, ex)
                ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) { live ->
                    live.sendSystemMessage(
                        Component.literal("[Suit] 수령 목록 조회 중 오류가 발생했습니다.")
                            .withStyle(ChatFormatting.RED)
                    )
                }
                runCatching { server.execute { onComplete() } }
            }
        }
        return 1
    }

    private fun mintSuitFromBlueprintCommand(source: CommandSourceStack, blueprintId: String): Int {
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
        SuitCoreRuntime.ioScope.launch {
            try {
                val service = SuitService(handle)
                val suit = service.mintSuitFromBlueprint(playerUuid, blueprint)
                val reservation = try {
                    service.reserveSuitDelivery(playerUuid, suit.suitUuid)
                } catch (ex: IllegalStateException) {
                    ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) {
                        player.sendSystemMessage(
                            Component.literal(
                                "[슈트 관리] ${blueprint.displayName} 발급은 완료되었으나 즉시 지급이 제한되어 있습니다(${ex.message ?: "동결"}). 동결 해제 후 /suit claim 으로 수령하세요."
                            ).withStyle(ChatFormatting.YELLOW)
                        )
                    }
                    return@launch
                }
                if (reservation == null) {
                    ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) {
                        player.sendSystemMessage(
                            Component.literal(
                                "[슈트 관리] ${blueprint.displayName} 지급 등록이 완료되었습니다. /suit claim 으로 수령하세요."
                            ).withStyle(ChatFormatting.YELLOW)
                        )
                    }
                    return@launch
                }
                deliverReservedSuit(server, handle, player, playerUuid, reservation) { delivered ->
                    val statusMsg = if (delivered) "지급 완료" else "인벤토리 부족 — /suit claim 으로 수령 가능"
                    player.sendSystemMessage(
                        Component.literal(
                            "[슈트 관리] ${blueprint.displayName} $statusMsg"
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
                                            "[슈트] 지급 상태 확정이 지연되어 보류 상태로 안전하게 보존되었습니다. 중복 지급 방지를 위해 관리자에게 문의해 주세요."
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
        deferredCount: Int,
        onComplete: () -> Unit = {}
    ) {
        if (SuitCoreRuntime.isShuttingDown) {
            activeSuitClaimPlayers.remove(playerUuid)
            runCatching { server.execute { onComplete() } }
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
                armoryItemsDeferred = 0,
                onComplete = onComplete
            )
            return
        }

        val suitUuid = suitUuids[index]
        SuitCoreRuntime.ioScope.launch {
            val reservation = try {
                SuitService(handle).reserveSuitDelivery(playerUuid, suitUuid)
            } catch (ex: CancellationException) {
                activeSuitClaimPlayers.remove(playerUuid)
                runCatching { server.execute { onComplete() } }
                throw ex
            } catch (ex: IllegalStateException) {
                activeSuitClaimPlayers.remove(playerUuid)
                val msg = ex.message ?: "[Suit] 현재 슈트 수령이 일시 중단되었습니다."
                ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) { live ->
                    live.sendSystemMessage(Component.literal(msg).withStyle(ChatFormatting.RED))
                }
                runCatching { server.execute { onComplete() } }
                return@launch
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to reserve suit {} for {}", suitUuid, playerUuid, ex)
                null
            }

            if (reservation == null) {
                claimSuitsSequentially(
                    server, handle, player, playerUuid, suitUuids, armoryDeliveryIds, index + 1,
                    deliveredCount, deferredCount, onComplete
                )
                return@launch
            }

            deliverReservedSuit(
                server = server,
                handle = handle,
                player = player,
                playerUuid = playerUuid,
                reservation = reservation,
                onDisconnected = {
                    activeSuitClaimPlayers.remove(playerUuid)
                    runCatching { server.execute { onComplete() } }
                }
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
                        armoryItemsDeferred = 0,
                        onComplete = onComplete
                    )
                } else {
                    claimSuitsSequentially(
                        server, handle, player, playerUuid, suitUuids, armoryDeliveryIds, index + 1,
                        deliveredCount + 1, deferredCount, onComplete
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
        armoryItemsDeferred: Int,
        onComplete: () -> Unit = {}
    ) {
        if (SuitCoreRuntime.isShuttingDown) {
            activeSuitClaimPlayers.remove(playerUuid)
            runCatching { server.execute { onComplete() } }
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
            runCatching { server.execute { onComplete() } }
            return
        }

        val deliveryId = deliveryIds[index]
        SuitCoreRuntime.ioScope.launch {
            val armoryService = SuitArmoryService(handle)
            val reservation = try {
                armoryService.reserveArmoryDelivery(playerUuid, deliveryId)
            } catch (ex: CancellationException) {
                activeSuitClaimPlayers.remove(playerUuid)
                runCatching { server.execute { onComplete() } }
                throw ex
            } catch (ex: IllegalStateException) {
                activeSuitClaimPlayers.remove(playerUuid)
                val msg = ex.message ?: "[Suit] 현재 무기고 물품 수령이 일시 중단되었습니다."
                ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) { live ->
                    live.sendSystemMessage(Component.literal(msg).withStyle(ChatFormatting.RED))
                }
                runCatching { server.execute { onComplete() } }
                return@launch
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to reserve armory delivery {} for {}", deliveryId, playerUuid, ex)
                null
            }
            if (reservation == null) {
                claimArmoryDeliveriesSequentially(
                    server, handle, player, playerUuid, deliveryIds, index + 1,
                    suitsDelivered, suitsDeferred, armoryItemsDelivered, armoryItemsDeferred, onComplete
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
                    runCatching { server.execute { onComplete() } }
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
                        armoryItemsDeferred = armoryItemsDeferred + remaining + remainingPackages,
                        onComplete = onComplete
                    )
                    return@deliverReservedArmoryPackage
                }
                claimArmoryDeliveriesSequentially(
                    server, handle, player, playerUuid, deliveryIds, index + 1,
                    suitsDelivered, suitsDeferred,
                    armoryItemsDelivered + delivered,
                    armoryItemsDeferred + remaining,
                    onComplete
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
