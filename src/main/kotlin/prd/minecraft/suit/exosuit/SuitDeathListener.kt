package prd.minecraft.suit.exosuit

import kotlinx.coroutines.launch
import net.minecraft.ChatFormatting
import net.minecraft.core.HolderLookup
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.damagesource.DamageSource
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.item.ItemStack
import prd.minecraft.suit.Suit
import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.database.DatabaseManager
import java.util.UUID
import kotlin.random.Random

/**
 * Enforces Exosuit Core Permadeath + 1-time 4-piece Armor & Recoverable Part Salvage Drop
 * ONLY upon irrevocable confirmed pilot death (`INV-DEATH-LOOT-ONCE`, `REQ-3A1-009`):
 *
 * - Triggered from `ServerPlayerDeathMixin` (`ServerPlayer.die` `HEAD`), AFTER `ALLOW_DEATH`
 *   cancellation gates and totem checks, and BEFORE `dropAllDeathLoot` spawns vanilla drops.
 * - Exits Combat Mode first (`INV-COMBAT-HUD-SAFE`) so real hotbar state is cleanly restored.
 * - Marks `CUSTOM_DATA["suit"].destroyed = true` and clears `EquipmentSlot.CHEST` before vanilla
 *   loot drops so the core carrier is NEVER dropped or duplicated.
 * - Spawns the suit's embedded 4-piece real armor plus `RECOVERABLE` functional parts (weighted by
 *   dynamic parameter `suit.death.part_drop_rate`, default `1.0`) at the death site exactly once.
 * - Asynchronously persists `ACTIVE -> DESTROYED` on both `suits` and linked `suit_cores` in PostgreSQL (`INV-THR-001`).
 */
data class DeathSalvagePlan(
    val armorSnbts: Map<EquipmentSlot, String>,
    val recoverableParts: List<SuitPartDefinition>
)

object SuitDeathListener {
    fun register() {
        Suit.logger.info("Confirmed-death Permadeath & Salvage Loot listener active (hooked at ServerPlayer.die HEAD)")
    }

    /**
     * Pure deterministic salvage drop plan (operable without booted ItemStack components).
     * - Always includes all 4-piece real armor pieces from `armorSnapshot`.
     * - Includes each installed functional part with `detachPolicy == RECOVERABLE` according to [partDropRate].
     * - NEVER includes the Core (`suit_core` / `exosuit_carrier`) or `DESTROY_ON_REMOVE` parts.
     */
    fun computeSalvagePlan(
        carrier: SuitCarrierData,
        partDropRate: Double = 1.0,
        random: Random = Random.Default
    ): DeathSalvagePlan {
        val armorMap = buildMap {
            carrier.armorSnapshot?.let { snap ->
                snap.headSnbt?.let { put(EquipmentSlot.HEAD, it) }
                snap.chestSnbt?.let { put(EquipmentSlot.CHEST, it) }
                snap.legsSnbt?.let { put(EquipmentSlot.LEGS, it) }
                snap.feetSnbt?.let { put(EquipmentSlot.FEET, it) }
            }
        }
        val clampedRate = partDropRate.coerceIn(0.0, 1.0)
        val parts = buildList {
            val loadout = carrier.loadout
            if (loadout != null && clampedRate > 0.0) {
                for (part in loadout.installedFunctionalParts()) {
                    if (part.detachPolicy != PartDetachPolicy.RECOVERABLE) continue
                    if (clampedRate >= 1.0 || random.nextDouble() < clampedRate) {
                        add(part)
                    }
                }
            }
        }
        return DeathSalvagePlan(armorSnbts = armorMap, recoverableParts = parts)
    }

    /**
     * Converts [computeSalvagePlan] into live Minecraft [ItemStack] drops on the server thread.
     */
    fun computeSalvageDrops(
        carrier: SuitCarrierData,
        partDropRate: Double = 1.0,
        lookup: HolderLookup.Provider? = null,
        random: Random = Random.Default
    ): List<ItemStack> {
        val plan = computeSalvagePlan(carrier, partDropRate, random)
        val drops = mutableListOf<ItemStack>()
        plan.armorSnbts.values.forEach { snbt ->
            val stack = SuitArmorSnapshot.decodeStack(snbt, lookup)
            if (!stack.isEmpty) drops += stack
        }
        plan.recoverableParts.forEach { part ->
            drops += SuitPartItem.createPartStack(part, 1)
        }
        return drops
    }

    @JvmStatic
    fun onConfirmedPlayerDeath(entity: ServerPlayer, damageSource: DamageSource) {
        // Restore real hotbar immediately if player died while in Combat Mode (INV-COMBAT-HUD-SAFE)
        SuitCombatModeController.exitCombatMode(entity, notify = false)

        val strippedSuitUuids = mutableListOf<UUID>()
        var strippedCount = 0

        val chestStack = entity.getItemBySlot(EquipmentSlot.CHEST)
        var destroyedDisplayName = "외골격 슈트"
        val carrier = if (ExosuitCarrierItem.isActiveSuitStack(chestStack)) {
            SuitCarrierCodec.readActiveFromStack(chestStack)
        } else {
            null
        }

        var droppedSalvageCount = 0
        if (carrier != null) {
            strippedSuitUuids += carrier.identity.suitUuid
            destroyedDisplayName = carrier.identity.displayName

            // 1. Mark destroyed and clear slot BEFORE vanilla dropAllDeathLoot runs (zero double-drop)
            SuitCarrierCodec.markDestroyed(chestStack)
            entity.setItemSlot(EquipmentSlot.CHEST, ItemStack.EMPTY)
            entity.inventory.setChanged()
            strippedCount++

            // 2. Drop embedded 4-piece real armor + RECOVERABLE functional parts exactly once
            val dropRate = DynamicParameterRegistry.snapshot().deathPartDropRate
            val salvageDrops = computeSalvageDrops(
                carrier = carrier,
                partDropRate = dropRate,
                lookup = entity.level().registryAccess()
            )
            for (dropStack in salvageDrops) {
                if (!dropStack.isEmpty) {
                    entity.spawnAtLocation(entity.level(), dropStack)
                    droppedSalvageCount++
                }
            }
        }

        if (strippedCount > 0) {
            val playerUuid = entity.uuid
            val cause = damageSource.msgId
            SuitFlightController.clearPlayerTriggerState(playerUuid)
            SuitWeaponController.clearPlayerState(playerUuid)

            entity.sendSystemMessage(
                Component.literal(
                    "[Suit] 치명적 손상! 장착 중이던 $destroyedDisplayName 코어가 영구 파괴되었으며, 갑옷·회수 부품 ${droppedSalvageCount}개가 사망 지점에 드롭되었습니다."
                ).withStyle(ChatFormatting.RED)
            )

            val handle = DatabaseManager.handleOrNull()
            if (handle != null && strippedSuitUuids.isNotEmpty()) {
                val service = SuitService(handle)
                Suit.ioScope.launch {
                    for (suitUuid in strippedSuitUuids) {
                        try {
                            val destroyed = service.destroySuitOnDeath(suitUuid, playerUuid, cause)
                            Suit.logger.info(
                                "Suit permadeath recorded: suitUuid={}, owner={}, cause={}, transitioned={}, salvageDropped={}",
                                suitUuid, playerUuid, cause, destroyed, droppedSalvageCount
                            )
                        } catch (ex: Exception) {
                            Suit.logger.error(
                                "Failed to record suit permadeath for suitUuid={}, owner={}",
                                suitUuid, playerUuid, ex
                            )
                        }
                    }
                }
            }
        }
    }
}
