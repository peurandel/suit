package prd.minecraft.suit.exosuit

import eu.pb4.polymer.core.api.block.PolymerBlock
import eu.pb4.polymer.core.api.item.PolymerItem
import eu.pb4.sgui.api.elements.GuiElementBuilder
import eu.pb4.sgui.api.gui.SimpleGui
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.fabricmc.fabric.api.networking.v1.context.PacketContext
import net.minecraft.ChatFormatting
import net.minecraft.core.BlockPos
import net.minecraft.core.HolderLookup
import net.minecraft.core.component.DataComponents
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.InteractionResult
import net.minecraft.world.entity.player.Player
import net.minecraft.world.inventory.MenuType
import net.minecraft.world.item.BlockItem
import net.minecraft.world.item.Item
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.phys.BlockHitResult
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.authz.AuthzSubject
import prd.minecraft.suit.core.authz.SuitAuthzEngine
import prd.minecraft.suit.core.gui.SuitGuiApi
import prd.minecraft.suit.core.gui.SuitGuiLayout
import prd.minecraft.suit.core.gui.SuitUiSounds
import prd.minecraft.suit.core.inventory.InventoryDelivery
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.exosuit.gui.SuitArmoryGui
import prd.minecraft.suit.thread.ServerSessionGuard
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Server-side Polymer Spawn Starter Core Terminal block (`suit:starter_core_terminal`, `ADR-028` Q3/Q3b).
 *
 * Projects cleanly as a vanilla Beacon with zero client mod required.
 * Right-clicking opens a server-side confirmation UI showing the active configured starter core
 * (`suit.starter_core.part_id`), research gate (`suit.starter_core.required_research_node`),
 * and the player's remaining claim quota (`suit_starter_core_grants`), dispensing a persistent
 * PostgreSQL-backed physical `SuitCoreItem` via 3-step `armory_deliveries` reservation.
 */
class StarterCoreTerminalBlock(properties: Properties) : Block(properties), PolymerBlock {
    override fun getPolymerBlockState(state: BlockState, context: PacketContext?): BlockState =
        Blocks.BEACON.defaultBlockState()

    override fun useWithoutItem(
        state: BlockState,
        level: Level,
        pos: BlockPos,
        player: Player,
        hitResult: BlockHitResult
    ): InteractionResult {
        if (level.isClientSide) return InteractionResult.SUCCESS
        val serverPlayer = player as? ServerPlayer ?: return InteractionResult.PASS
        StarterCoreTerminalRuntime.open(serverPlayer)
        return InteractionResult.CONSUME
    }
}

class StarterCoreTerminalBlockItem(
    block: Block,
    properties: Properties
) : BlockItem(block, properties), PolymerItem {
    override fun getPolymerItem(itemStack: ItemStack, context: PacketContext): Item = Items.BEACON

    override fun modifyBasePolymerItemStack(
        out: ItemStack,
        stack: ItemStack,
        context: PacketContext,
        lookup: HolderLookup.Provider
    ) {
        out.set(
            DataComponents.CUSTOM_NAME,
            Component.literal("초기 슈트 코어 지급 단말기 (Starter Core Terminal)").withStyle(ChatFormatting.AQUA)
        )
    }

    override fun modifyClientTooltip(
        tooltip: MutableList<Component>,
        stack: ItemStack,
        context: PacketContext
    ) {
        tooltip.add(Component.literal("스폰/거점에 설치 후 우클릭하여 초기 물리 슈트 코어를 수령합니다.").withStyle(ChatFormatting.AQUA))
        tooltip.add(Component.literal("운영/의회 설정(suit.starter_core.*)에 따라 티어가 자동 반영됩니다.").withStyle(ChatFormatting.GRAY))
    }
}

object StarterCoreTerminalRuntime {
    private val inFlightClaims = ConcurrentHashMap.newKeySet<UUID>()

    fun clearInFlightForShutdown() {
        inFlightClaims.clear()
    }

    fun open(player: ServerPlayer) {
        if (SuitCoreRuntime.isShuttingDown || !ServerSessionGuard.isLivePlayer(player)) return
        if (SuitAuthzEngine.check(AuthzSubject.user(player.uuid), "server", "global", "banned")) {
            SuitUiSounds.playError(player)
            player.sendSystemMessage(
                Component.literal("[코어 단말기] 서비스 이용 제한(banned) 상태에서는 코어를 수령할 수 없습니다.")
                    .withStyle(ChatFormatting.RED)
            )
            return
        }
        val handle = DatabaseManager.handleOrNull() ?: run {
            player.sendSystemMessage(Component.literal("[코어 단말기] 서버 저장소가 아직 준비되지 않았습니다.").withStyle(ChatFormatting.RED))
            return
        }

        val server = player.level().server
        val playerUuid = player.uuid
        SuitCoreRuntime.ioScope.launch {
            try {
                val status = SuitArmoryService(handle).getStarterCoreGrantStatus(playerUuid)
                ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) { live ->
                    if (!SuitCoreRuntime.isShuttingDown && ServerSessionGuard.isLivePlayer(live)) {
                        openGui(live, status, handle)
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                SuitCoreRuntime.logger.error("Failed to open StarterCoreTerminal for {}", playerUuid, ex)
                ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) { live ->
                    live.sendSystemMessage(
                        Component.literal("[코어 단말기] 수령 가능 정보를 조회하는 중 오류가 발생했습니다.").withStyle(ChatFormatting.RED)
                    )
                }
            }
        }
    }

    private fun openGui(
        player: ServerPlayer,
        status: StarterCoreGrantStatus,
        handle: DatabaseHandle
    ) {
        SuitGuiApi.prepareGuiOpen(player, "suit_starter_core_terminal")
        val gui = object : SimpleGui(MenuType.GENERIC_9x3, player, false) {
            init {
                setLockPlayerInventory(true)
                title = Component.literal("초기 슈트 코어 지급 단말기")

                val coreDef = SuitPartRegistry.findCore(status.activeCorePartId)
                val infoItem = GuiElementBuilder(Items.NETHER_STAR)
                    .setName(Component.literal("지급 코어: ${status.activeCoreDisplayName}").withStyle(ChatFormatting.AQUA))
                    .addLoreLine(Component.literal("코어 ID: ${status.activeCorePartId}").withStyle(ChatFormatting.DARK_AQUA))
                    .addLoreLine(Component.literal(status.activeCoreSummary).withStyle(ChatFormatting.GRAY))
                if (coreDef != null) {
                    infoItem.addLoreLine(
                        Component.literal(
                            "전개: ${coreDef.deploymentMode.displayName} | 활성 ${coreDef.effectiveActiveSlotCount()}칸 · SW ${coreDef.softwareSlotCount}칸"
                        ).withStyle(ChatFormatting.YELLOW)
                    )
                }
                if (!status.requiredResearchNode.equals("NONE", ignoreCase = true)) {
                    infoItem.addLoreLine(
                        Component.literal(
                            "필요 연구: ${status.requiredResearchNode} (${if (status.researchUnlocked) "해금됨" else "미해금"})"
                        ).withStyle(if (status.researchUnlocked) ChatFormatting.GREEN else ChatFormatting.RED)
                    )
                }
                setSlot(11, infoItem.build())

                val quotaItem = GuiElementBuilder(Items.BOOK)
                    .setName(Component.literal("내 수령 잔여 횟수: ${status.remainingGrants}회").withStyle(ChatFormatting.GOLD))
                    .addLoreLine(Component.literal("총 부여: ${status.totalGranted}회 | 수령 완료: ${status.totalClaimed}회").withStyle(ChatFormatting.GRAY))
                    .addLoreLine(Component.literal("수령된 코어는 즉시 DB에 등록(INV-CORE-ONCE)되어 복제가 차단됩니다.").withStyle(ChatFormatting.DARK_GRAY))
                    .build()
                setSlot(13, quotaItem)

                val canClaim = coreDef != null && status.researchUnlocked && status.remainingGrants > 0
                val btnItem = GuiElementBuilder(
                    when {
                        coreDef == null -> Items.BARRIER
                        !status.researchUnlocked -> Items.IRON_BARS
                        status.remainingGrants <= 0 -> Items.GLASS_PANE
                        else -> Items.EMERALD_BLOCK
                    }
                )
                when {
                    coreDef == null -> {
                        btnItem.setName(Component.literal("코어 설정 오류 (${status.activeCorePartId})").withStyle(ChatFormatting.RED))
                        btnItem.addLoreLine(Component.literal("관리자에게 /ops suit starter-core set 조치를 요청하세요.").withStyle(ChatFormatting.GRAY))
                    }
                    !status.researchUnlocked -> {
                        btnItem.setName(Component.literal("연구 해금 대기 중").withStyle(ChatFormatting.RED))
                        btnItem.addLoreLine(Component.literal("연구 노드 '${status.requiredResearchNode}' 해금 후 수령 가능합니다.").withStyle(ChatFormatting.GRAY))
                    }
                    status.remainingGrants <= 0 -> {
                        btnItem.setName(Component.literal("수령 횟수 모두 소진됨").withStyle(ChatFormatting.GRAY))
                        btnItem.addLoreLine(Component.literal("추가 코어는 `/suit core buy` 또는 `/ops suit starter-grant`가 필요합니다.").withStyle(ChatFormatting.DARK_GRAY))
                    }
                    else -> {
                        btnItem.glow()
                        btnItem.setName(Component.literal("무료 초기 코어 수령 (${status.activeCoreDisplayName})").withStyle(ChatFormatting.GREEN))
                        btnItem.addLoreLine(Component.literal("클릭 시 물리 슈트 코어 1개를 발급합니다.").withStyle(ChatFormatting.YELLOW))
                        btnItem.setCallback(Runnable {
                            SuitUiSounds.playClick(player)
                            close()
                            executeClaim(player, handle)
                        })
                    }
                }
                setSlot(15, btnItem.build())

                SuitGuiLayout.renderBottomBar(
                    gui = this,
                    onClose = {
                        SuitUiSounds.playClick(player)
                        close()
                    }
                )
            }

            override fun onTick() {
                if (SuitCoreRuntime.isShuttingDown || !ServerSessionGuard.isLivePlayer(player)) {
                    close()
                    return
                }
                super.onTick()
            }
        }
        gui.open()
    }

    private fun executeClaim(player: ServerPlayer, handle: DatabaseHandle) {
        if (SuitCoreRuntime.isShuttingDown || !ServerSessionGuard.isLivePlayer(player)) return
        if (SuitAuthzEngine.check(AuthzSubject.user(player.uuid), "server", "global", "banned")) {
            SuitUiSounds.playError(player)
            player.sendSystemMessage(Component.literal("[코어 단말기] 이용 제한 상태에서는 수령할 수 없습니다.").withStyle(ChatFormatting.RED))
            return
        }
        val playerUuid = player.uuid
        if (!inFlightClaims.add(playerUuid)) {
            player.sendSystemMessage(Component.literal("[코어 단말기] 이미 코어 수령 요청을 처리하고 있습니다.").withStyle(ChatFormatting.YELLOW))
            return
        }

        val server = player.level().server
        val idempotencyKey = UUID.randomUUID()
        SuitCoreRuntime.ioScope.launch {
            var deferredLockRelease = false
            try {
                val armoryService = SuitArmoryService(handle)
                val outcome = armoryService.claimStarterCoreAndReserve(
                    claimantUuid = playerUuid,
                    idempotencyKey = idempotencyKey
                )
                when (outcome) {
                    is StarterCoreClaimResult.Reserved -> {
                        val coordinator = ArmoryCommitCoordinator(
                            armoryService = armoryService,
                            suitService = SuitService(handle),
                            runtime = ServerSessionGuard.minecraftRuntime(server),
                            adapter = SuitArmoryGui.createPlayerDeliveryAdapter(null)
                        )
                        try {
                            deferredLockRelease = true
                            coordinator.deliverReservedArmoryPackage(
                                playerUuid = playerUuid,
                                expectedSession = player,
                                reservation = outcome.delivery
                            ) { validSession, deliveredCount, _ ->
                                inFlightClaims.remove(playerUuid)
                                if (!validSession) return@deliverReservedArmoryPackage
                                val shortId = outcome.core.coreUuid.toString().take(8)
                                if (deliveredCount > 0) {
                                    SuitUiSounds.playSuccess(player)
                                    player.sendSystemMessage(
                                        Component.literal(
                                            "[코어 단말기] 초기 코어 발급 완료! (코드 $shortId, 남은 수령권 ${outcome.remainingAfter}회) 무기고 설비에 투입해 조립하세요."
                                        ).withStyle(ChatFormatting.GREEN)
                                    )
                                } else {
                                    SuitUiSounds.playToggle(player)
                                    player.sendSystemMessage(
                                        Component.literal(
                                            "[코어 단말기] 초기 코어가 발급되었으나 인벤토리가 가득 차 `/claim` 수령함에 안전 보관했습니다. (코드 $shortId)"
                                        ).withStyle(ChatFormatting.YELLOW)
                                    )
                                }
                            }
                        } catch (t: Throwable) {
                            deferredLockRelease = false
                            throw t
                        }
                    }

                    is StarterCoreClaimResult.NoGrantsRemaining -> {
                        ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) { live ->
                            SuitUiSounds.playError(live)
                            live.sendSystemMessage(
                                Component.literal(
                                    "[코어 단말기] 남은 코어 수령권이 없습니다. (부여 ${outcome.totalGranted}회 / 수령 ${outcome.totalClaimed}회)"
                                ).withStyle(ChatFormatting.RED)
                            )
                        }
                    }

                    is StarterCoreClaimResult.ResearchLocked -> {
                        ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) { live ->
                            SuitUiSounds.playError(live)
                            live.sendSystemMessage(
                                Component.literal(
                                    "[코어 단말기] 연구 노드 '${outcome.requiredNodeKey}'가 아직 해금되지 않았습니다."
                                ).withStyle(ChatFormatting.RED)
                            )
                        }
                    }

                    is StarterCoreClaimResult.InvalidCoreConfig -> {
                        ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) { live ->
                            SuitUiSounds.playError(live)
                            live.sendSystemMessage(
                                Component.literal(
                                    "[코어 단말기] 설정된 초기 코어 ID '${outcome.corePartId}'가 유효하지 않습니다. 운영진에게 문의하세요."
                                ).withStyle(ChatFormatting.RED)
                            )
                        }
                    }
                }
            } catch (ce: CancellationException) {
                deferredLockRelease = false
                throw ce
            } catch (ex: IllegalStateException) {
                deferredLockRelease = false
                val msg = ex.message ?: "[코어 단말기] 현재 코어 발급이 일시 중단되었습니다."
                ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) { live ->
                    SuitUiSounds.playError(live)
                    live.sendSystemMessage(Component.literal(msg).withStyle(ChatFormatting.RED))
                }
            } catch (ex: Exception) {
                deferredLockRelease = false
                SuitCoreRuntime.logger.error("Failed StarterCoreTerminal claim for {}", playerUuid, ex)
                ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) { live ->
                    SuitUiSounds.playError(live)
                    live.sendSystemMessage(
                        Component.literal("[코어 단말기] 코어 발급 중 오류가 발생했습니다.").withStyle(ChatFormatting.RED)
                    )
                }
            } finally {
                if (!deferredLockRelease) {
                    inFlightClaims.remove(playerUuid)
                }
            }
        }
    }
}
