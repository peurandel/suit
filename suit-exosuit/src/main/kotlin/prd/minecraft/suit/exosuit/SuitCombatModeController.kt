package prd.minecraft.suit.exosuit

import net.fabricmc.fabric.api.event.player.AttackEntityCallback
import net.fabricmc.fabric.api.event.player.UseEntityCallback
import net.minecraft.ChatFormatting
import net.minecraft.core.component.DataComponents
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.network.chat.Component
import net.minecraft.network.protocol.game.ClientboundContainerSetSlotPacket
import net.minecraft.resources.Identifier
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.InteractionResult
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.item.Item
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import prd.minecraft.suit.core.inventory.InventoryDelivery
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

sealed class CombatHotbarAction {
    data object FireMuzzle : CombatHotbarAction()
    data class ActivateTactical(val slot1Based: Int) : CombatHotbarAction()
    data object UnequipOrDock : CombatHotbarAction()
    data object EmptySlot : CombatHotbarAction()
}

data class VirtualHotbarSlot(
    val hotbarIndex: Int,
    val action: CombatHotbarAction,
    val iconStack: ItemStack
)

/**
 * Zero-Inventory-Mutation Combat Mode controller (`REQ-3A1-008`, `INV-COMBAT-HUD-SAFE`).
 *
 * - Toggled via `Sneak + F` (Swap Hands packet intercepted on server thread).
 * - Projects a virtual hotbar (`1=Muzzle, 2..1+K=Tactical, 9=Unequip/Dock`) purely via
 *   `ClientboundContainerSetSlotPacket` without EVER mutating `player.inventory` slots 0..8.
 * - Immediately restores real hotbar packets on exit, inventory click, unequip, death, disconnect, or shutdown.
 */
object SuitCombatModeController {
    const val UNEQUIP_HOTBAR_INDEX: Int = 8 // 9th hotbar slot (0-indexed)
    private const val PLAYER_MENU_HOTBAR_OFFSET: Int = 36

    private class CachedVirtualHotbar(
        val loadoutRef: SuitPartLoadout?,
        val deploymentMode: SuitDeploymentMode,
        val slots: Array<VirtualHotbarSlot>
    )

    private val activeCombatPlayers = ConcurrentHashMap.newKeySet<UUID>()
    private val lastCombatRightClickTick = ConcurrentHashMap<UUID, Int>()
    private val lastCombatExitTick = ConcurrentHashMap<UUID, Int>()
    private val cachedVirtualHotbars = ConcurrentHashMap<UUID, CachedVirtualHotbar>()

    fun register() {
        // M-6: Prevent real hidden hotbar items from melee-attacking or right-click-interacting with entities
        // (e.g., shearing/feeding/trading/mounting/sword-hitting) while Combat Mode virtual hotbar is active.
        AttackEntityCallback.EVENT.register { player, _, _, _, _ ->
            if (player is ServerPlayer && activeCombatPlayers.contains(player.uuid)) {
                reprojectVirtualHotbar(player)
                InteractionResult.FAIL
            } else {
                InteractionResult.PASS
            }
        }
        UseEntityCallback.EVENT.register { player, _, _, _, _ ->
            if (player is ServerPlayer && activeCombatPlayers.contains(player.uuid)) {
                reprojectVirtualHotbar(player)
                InteractionResult.FAIL
            } else {
                InteractionResult.PASS
            }
        }
    }

    fun isInCombatMode(playerUuid: UUID): Boolean = activeCombatPlayers.contains(playerUuid)

    /**
     * Records a server tick on which a Combat Mode right-click was handled (`M-6`), preventing
     * a subsequent `ServerboundUseItemPacket` in the same tick from double-firing or consuming
     * the real hidden hotbar item after Slot-9 unequip.
     */
    fun recordCombatRightClickTick(playerUuid: UUID, tickCount: Int) {
        lastCombatRightClickTick[playerUuid] = tickCount
    }

    fun recordCombatExitTick(playerUuid: UUID, tickCount: Int) {
        lastCombatExitTick[playerUuid] = tickCount
    }

    fun shouldSuppressSameTickUseItem(playerUuid: UUID, tickCount: Int): Boolean =
        lastCombatRightClickTick[playerUuid] == tickCount || lastCombatExitTick[playerUuid] == tickCount

    /**
     * Re-sends the virtual combat hotbar to counter client-side inventory prediction after blocked
     * drop/swap/mine/entity-interact attempts while staying in Combat Mode (`M-6`).
     */
    fun reprojectVirtualHotbar(player: ServerPlayer) {
        if (!activeCombatPlayers.contains(player.uuid)) return
        val chest = player.getItemBySlot(EquipmentSlot.CHEST)
        val carrier = SuitFlightController.getCachedWornCarrier(player, chest)
        if (carrier == null || carrier.loadout == null) {
            exitCombatMode(player, notify = false)
            return
        }
        sendVirtualHotbar(player, carrier)
    }

    /**
     * Pure deterministic single-slot virtual hotbar builder (`OPT-01`).
     */
    fun buildVirtualHotbarSlot(carrier: SuitCarrierData, hotbarIndex: Int): VirtualHotbarSlot? {
        if (hotbarIndex !in 0..UNEQUIP_HOTBAR_INDEX) return null
        val loadout = carrier.loadout
        return when {
            hotbarIndex == 0 -> {
                val muzzleDef = loadout?.resolvePart(loadout.muzzlePartId)
                val muzzleItem = resolveItem(muzzleDef?.projectionItemId, Items.CROSSBOW)
                val muzzleStack = ItemStack(muzzleItem, 1).apply {
                    set(
                        DataComponents.CUSTOM_NAME,
                        Component.literal("[1] 포구: ${muzzleDef?.displayName ?: "미장착"} (우클릭 사격)").withStyle(ChatFormatting.RED)
                    )
                }
                VirtualHotbarSlot(
                    hotbarIndex = 0,
                    action = if (muzzleDef != null) CombatHotbarAction.FireMuzzle else CombatHotbarAction.EmptySlot,
                    iconStack = muzzleStack
                )
            }
            hotbarIndex == UNEQUIP_HOTBAR_INDEX -> {
                val dockIcon = when (carrier.deploymentMode) {
                    SuitDeploymentMode.ARMOR_STAND_DOCK -> Items.ARMOR_STAND
                    SuitDeploymentMode.NANO_DEPLOY -> Items.AMETHYST_SHARD
                    else -> Items.CHEST_MINECART
                }
                val unequipStack = ItemStack(dockIcon, 1).apply {
                    set(
                        DataComponents.CUSTOM_NAME,
                        Component.literal("[9] 슈트 해제 / 도킹 (${carrier.deploymentMode.displayName})").withStyle(ChatFormatting.YELLOW)
                    )
                }
                VirtualHotbarSlot(
                    hotbarIndex = UNEQUIP_HOTBAR_INDEX,
                    action = CombatHotbarAction.UnequipOrDock,
                    iconStack = unequipStack
                )
            }
            else -> {
                val tacIdx0 = hotbarIndex - 1
                val tacticalIds = loadout?.tacticalPartIds ?: emptyList()
                val tacticalCap = (loadout?.tacticalSlotCapacity ?: SuitSlotLimits.DEFAULT_TACTICAL_SLOTS)
                    .coerceIn(0, SuitSlotLimits.MAX_TACTICAL_SLOTS)
                val tacDef = if (tacIdx0 < tacticalCap) {
                    tacticalIds.getOrNull(tacIdx0)?.let { loadout?.resolvePart(it) }
                } else {
                    null
                }
                if (tacDef != null) {
                    val tacStack = ItemStack(resolveItem(tacDef.projectionItemId, Items.AMETHYST_SHARD), 1).apply {
                        set(
                            DataComponents.CUSTOM_NAME,
                            Component.literal("[${hotbarIndex + 1}] 모듈: ${tacDef.displayName} (우클릭 발동)")
                                .withStyle(ChatFormatting.LIGHT_PURPLE)
                        )
                    }
                    VirtualHotbarSlot(
                        hotbarIndex = hotbarIndex,
                        action = CombatHotbarAction.ActivateTactical(tacIdx0 + 1),
                        iconStack = tacStack
                    )
                } else {
                    val emptyStack = ItemStack(Items.GLASS_PANE, 1).apply {
                        set(
                            DataComponents.CUSTOM_NAME,
                            Component.literal("[${hotbarIndex + 1}] 빈 슈트 슬롯").withStyle(ChatFormatting.DARK_GRAY)
                        )
                    }
                    VirtualHotbarSlot(
                        hotbarIndex = hotbarIndex,
                        action = CombatHotbarAction.EmptySlot,
                        iconStack = emptyStack
                    )
                }
            }
        }
    }

    /**
     * Pure deterministic virtual hotbar builder for unit testing and server-side packet projection.
     */
    fun buildVirtualHotbar(carrier: SuitCarrierData): List<VirtualHotbarSlot> =
        (0..UNEQUIP_HOTBAR_INDEX).mapNotNull { buildVirtualHotbarSlot(carrier, it) }

    /**
     * Pure deterministic 9-slot combat action resolver (operable without ItemStack component binding).
     */
    fun resolveAllActions(carrier: SuitCarrierData): List<CombatHotbarAction> {
        val loadout = carrier.loadout
        val muzzleDef = loadout?.resolvePart(loadout.muzzlePartId)
        val tacticalIds = loadout?.tacticalPartIds ?: emptyList()
        val tacticalCap = (loadout?.tacticalSlotCapacity ?: SuitSlotLimits.DEFAULT_TACTICAL_SLOTS)
            .coerceIn(0, SuitSlotLimits.MAX_TACTICAL_SLOTS)
        return (0..8).map { idx ->
            when {
                idx == 0 -> if (muzzleDef != null) CombatHotbarAction.FireMuzzle else CombatHotbarAction.EmptySlot
                idx in 1 until UNEQUIP_HOTBAR_INDEX -> {
                    val tacIdx0 = idx - 1
                    val tacDef = if (tacIdx0 < tacticalCap) {
                        tacticalIds.getOrNull(tacIdx0)?.let { loadout?.resolvePart(it) }
                    } else {
                        null
                    }
                    if (tacDef != null) CombatHotbarAction.ActivateTactical(tacIdx0 + 1) else CombatHotbarAction.EmptySlot
                }
                idx == UNEQUIP_HOTBAR_INDEX -> CombatHotbarAction.UnequipOrDock
                else -> CombatHotbarAction.EmptySlot
            }
        }
    }

    fun resolveAction(carrier: SuitCarrierData, selectedHotbarIndex: Int): CombatHotbarAction {
        if (selectedHotbarIndex !in 0..8) return CombatHotbarAction.EmptySlot
        val loadout = carrier.loadout
        return when {
            selectedHotbarIndex == 0 ->
                if (loadout?.resolvePart(loadout.muzzlePartId) != null) CombatHotbarAction.FireMuzzle else CombatHotbarAction.EmptySlot
            selectedHotbarIndex == UNEQUIP_HOTBAR_INDEX -> CombatHotbarAction.UnequipOrDock
            else -> {
                val tacIdx0 = selectedHotbarIndex - 1
                val tacticalCap = (loadout?.tacticalSlotCapacity ?: SuitSlotLimits.DEFAULT_TACTICAL_SLOTS)
                    .coerceIn(0, SuitSlotLimits.MAX_TACTICAL_SLOTS)
                val tacDef = if (tacIdx0 < tacticalCap) {
                    loadout?.tacticalPartIds?.getOrNull(tacIdx0)?.let { loadout.resolvePart(it) }
                } else {
                    null
                }
                if (tacDef != null) CombatHotbarAction.ActivateTactical(tacIdx0 + 1) else CombatHotbarAction.EmptySlot
            }
        }
    }

    /**
     * Toggles Combat Mode on `Sneak + F`. Returns true if the swap-hands packet was consumed.
     */
    fun toggleCombatMode(player: ServerPlayer): Boolean {
        if (activeCombatPlayers.contains(player.uuid)) {
            exitCombatMode(player, notify = true)
            return true
        }
        if (!SuitFlightController.canOperateAsPlayer(player.isSpectator, player.isAlive, player.isDeadOrDying)) {
            return false
        }
        val chest = player.getItemBySlot(EquipmentSlot.CHEST)
        val carrier = SuitFlightController.getCachedWornCarrier(player, chest) ?: return false
        if (carrier.loadout == null) {
            player.sendOverlayMessage(
                Component.literal("[Suit] 무기고에서 조립된 슈트만 전투 모드를 활성화할 수 있습니다.").withStyle(ChatFormatting.YELLOW)
            )
            return true
        }
        if (!SuitFlightController.isActiveAuthorizedWearer(player, carrier.identity.suitUuid)) {
            player.sendOverlayMessage(
                Component.literal("[Suit] 중복 식별자 슈트는 전투/운용 모드를 열 수 없습니다.").withStyle(ChatFormatting.RED)
            )
            return true
        }
        if (!CipherKeyAuthorization.canOperateSuit(carrier.cipher, CipherKeyAuthorization.collectHeldKeyUuids(player))) {
            player.sendOverlayMessage(
                Component.literal("[Suit] 암호화 키가 없어 전투/운용 모드를 열 수 없습니다.").withStyle(ChatFormatting.RED)
            )
            return true
        }
        val dimId = player.level().dimension().identifier().toString()
        val suitZonePolicy = prd.minecraft.suit.zone.ZoneRuntime.policyEvaluator.evaluateSuitPolicy(
            playerUuid = player.uuid,
            dimensionId = dimId,
            x = player.x,
            y = player.y,
            z = player.z,
            isAdminBypass = prd.minecraft.suit.zone.world.ZoneEnforcementController.isZoneAdmin(player)
        )
        if (!suitZonePolicy.combatModeAllowed) {
            player.sendOverlayMessage(
                Component.literal("[${suitZonePolicy.primaryZone?.displayName ?: "Zone"}] 무장 해제 구역에서는 전투 모드를 켤 수 없습니다.")
                    .withStyle(ChatFormatting.YELLOW)
            )
            return true
        }

        activeCombatPlayers.add(player.uuid)
        sendVirtualHotbar(player, carrier)
        val activeTacticals = minOf(carrier.loadout.tacticalPartIds.size, carrier.loadout.tacticalSlotCapacity, SuitSlotLimits.MAX_TACTICAL_SLOTS)
        player.sendOverlayMessage(
            Component.literal("[Suit 운용 모드 ON] 1=주장비 | 2..${1 + activeTacticals}=모듈 | 9=해제 (웅크리기+F 해제)")
                .withStyle(ChatFormatting.GOLD)
        )
        return true
    }

    fun exitCombatMode(player: ServerPlayer, notify: Boolean = false) {
        if (!activeCombatPlayers.remove(player.uuid)) return
        cachedVirtualHotbars.remove(player.uuid)
        lastCombatExitTick[player.uuid] = player.level().server.tickCount
        restoreRealHotbar(player)
        if (notify) {
            player.sendOverlayMessage(
                Component.literal("[Suit 전투 모드 OFF] 일반 야생 핫바로 복원되었습니다.").withStyle(ChatFormatting.AQUA)
            )
        }
    }

    fun clearPlayer(playerUuid: UUID) {
        activeCombatPlayers.remove(playerUuid)
        cachedVirtualHotbars.remove(playerUuid)
        lastCombatRightClickTick.remove(playerUuid)
        lastCombatExitTick.remove(playerUuid)
    }

    fun clearAll() {
        activeCombatPlayers.clear()
        cachedVirtualHotbars.clear()
        lastCombatRightClickTick.clear()
        lastCombatExitTick.clear()
    }

    /**
     * Handles right-click while in Combat Mode without touching `player.inventory` (`INV-COMBAT-HUD-SAFE`).
     */
    fun handleCombatRightClick(player: ServerPlayer): Boolean {
        if (!activeCombatPlayers.contains(player.uuid)) return false
        if (!SuitFlightController.canOperateAsPlayer(player.isSpectator, player.isAlive, player.isDeadOrDying)) {
            exitCombatMode(player, notify = false)
            return false
        }
        val chest = player.getItemBySlot(EquipmentSlot.CHEST)
        val carrier = SuitFlightController.getCachedWornCarrier(player, chest)
        if (carrier == null || carrier.loadout == null) {
            exitCombatMode(player, notify = false)
            return false
        }

        val selected = player.inventory.selectedSlot
        when (val action = resolveAction(carrier, selected)) {
            CombatHotbarAction.FireMuzzle -> {
                SuitWeaponController.tryFireMuzzle(player)
                // O-07 / OPT-01: Resend only the clicked hotbar slot from cached projection.
                sendSingleVirtualHotbarSlot(player, carrier, selected)
            }
            is CombatHotbarAction.ActivateTactical -> {
                SuitWeaponController.tryActivateTactical(player, action.slot1Based)
                sendSingleVirtualHotbarSlot(player, carrier, selected)
            }
            CombatHotbarAction.UnequipOrDock -> {
                handleUnequipAction(player, chest, carrier)
            }
            CombatHotbarAction.EmptySlot -> {
                sendSingleVirtualHotbarSlot(player, carrier, selected)
            }
        }
        return true
    }

    private fun handleUnequipAction(player: ServerPlayer, chestStack: ItemStack, carrier: SuitCarrierData) {
        if (!SuitDeploymentController.checkEquipOrUnequipForPlayer(player, carrier, notify = true)) {
            sendSingleVirtualHotbarSlot(player, carrier, player.inventory.selectedSlot)
            return
        }
        if (!SuitFlightController.checkUnequipAllowed(player, notify = true)) {
            sendSingleVirtualHotbarSlot(player, carrier, player.inventory.selectedSlot)
            return
        }
        if (!InventoryDelivery.canFitAll(player.inventory, chestStack, 1)) {
            player.sendOverlayMessage(
                Component.literal("[Suit] 인벤토리에 빈 슬롯이 1칸 이상 있어야 슈트를 해제할 수 있습니다.").withStyle(ChatFormatting.RED)
            )
            sendSingleVirtualHotbarSlot(player, carrier, player.inventory.selectedSlot)
            return
        }
        val toStore = chestStack.copy()
        var nanoNotice = ""
        if (carrier.deploymentMode == SuitDeploymentMode.NANO_DEPLOY &&
            carrier.nanoState?.deployed == true &&
            carrier.loadout?.resolvePart(carrier.loadout.corePartId)?.usesNanoparticles == true
        ) {
            val retract = SuitNanoparticleEngine.retractNanoArmor(
                state = carrier.nanoState,
                usesNanoparticles = true,
                remainingDurabilityRatios = NanoArmorPiece.entries.associateWith { 1.0 }
            )
            if (retract.success) {
                SuitCarrierCodec.updateNanoState(toStore, retract.nextState)
                nanoNotice = " · 나노입자 +${retract.refundedNano} 회수"
            }
        }
        SuitCarrierCodec.clearAuthorizedWearerUuid(toStore)
        player.setItemSlot(EquipmentSlot.CHEST, ItemStack.EMPTY)
        InventoryDelivery.insertUpTo(player.inventory, toStore, 1)
        player.inventory.setChanged()
        SuitFlightController.onSuitUnequipped(player)
        exitCombatMode(player, notify = false)
        player.sendOverlayMessage(
            Component.literal("[Suit] ${carrier.identity.displayName} 해제 완료 (${carrier.deploymentMode.displayName}$nanoNotice)")
                .withStyle(ChatFormatting.YELLOW)
        )
    }

    private fun getOrBuildCachedHotbar(playerUuid: UUID, carrier: SuitCarrierData): Array<VirtualHotbarSlot> {
        val existing = cachedVirtualHotbars[playerUuid]
        if (existing != null &&
            existing.loadoutRef === carrier.loadout &&
            existing.deploymentMode == carrier.deploymentMode
        ) {
            return existing.slots
        }
        val built = Array(UNEQUIP_HOTBAR_INDEX + 1) { idx ->
            buildVirtualHotbarSlot(carrier, idx)
                ?: VirtualHotbarSlot(idx, CombatHotbarAction.EmptySlot, ItemStack.EMPTY)
        }
        cachedVirtualHotbars[playerUuid] = CachedVirtualHotbar(carrier.loadout, carrier.deploymentMode, built)
        return built
    }

    private fun sendSingleVirtualHotbarSlot(player: ServerPlayer, carrier: SuitCarrierData, hotbarIndex: Int) {
        if (hotbarIndex !in 0..UNEQUIP_HOTBAR_INDEX) return
        val slot = getOrBuildCachedHotbar(player.uuid, carrier)[hotbarIndex]
        val containerId = player.inventoryMenu.containerId
        val stateId = player.inventoryMenu.incrementStateId()
        player.connection.send(
            ClientboundContainerSetSlotPacket(
                containerId,
                stateId,
                PLAYER_MENU_HOTBAR_OFFSET + slot.hotbarIndex,
                slot.iconStack
            )
        )
    }

    private fun sendVirtualHotbar(player: ServerPlayer, carrier: SuitCarrierData) {
        val virtualSlots = getOrBuildCachedHotbar(player.uuid, carrier)
        val containerId = player.inventoryMenu.containerId
        val stateId = player.inventoryMenu.incrementStateId()
        for (slot in virtualSlots) {
            player.connection.send(
                ClientboundContainerSetSlotPacket(
                    containerId,
                    stateId,
                    PLAYER_MENU_HOTBAR_OFFSET + slot.hotbarIndex,
                    slot.iconStack
                )
            )
        }
    }

    private fun restoreRealHotbar(player: ServerPlayer) {
        val containerId = player.inventoryMenu.containerId
        val stateId = player.inventoryMenu.incrementStateId()
        for (hotbarIdx in 0..8) {
            // OPT-01: ClientboundContainerSetSlotPacket defensively copies the ItemStack in its constructor.
            val realStack = player.inventory.getItem(hotbarIdx)
            player.connection.send(
                ClientboundContainerSetSlotPacket(
                    containerId,
                    stateId,
                    PLAYER_MENU_HOTBAR_OFFSET + hotbarIdx,
                    realStack
                )
            )
        }
    }

    private fun resolveItem(itemId: String?, fallback: Item): Item {
        if (itemId.isNullOrBlank()) return fallback
        val id = runCatching { Identifier.parse(itemId) }.getOrNull() ?: return fallback
        val resolved = BuiltInRegistries.ITEM.getOptional(id).orElse(fallback)
        return if (resolved == Items.AIR) fallback else resolved
    }
}
