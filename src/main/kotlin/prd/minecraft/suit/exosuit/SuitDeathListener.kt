package prd.minecraft.suit.exosuit

import kotlinx.coroutines.launch
import net.minecraft.ChatFormatting
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.damagesource.DamageSource
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.item.ItemStack
import prd.minecraft.suit.Suit
import prd.minecraft.suit.database.DatabaseManager
import java.util.UUID

/**
 * Enforces Exosuit Permadeath ONLY upon irrevocable confirmed pilot death:
 * - Triggered from `ServerPlayerDeathMixin` (`ServerPlayer.die` `HEAD`), AFTER `ALLOW_DEATH`
 *   cancellation gates and totem checks, and BEFORE `dropAllDeathLoot` spawns vanilla drops.
 * - Therefore, cancelled deaths (e.g. Totem of Undying, future emergency ejection, or `ALLOW_DEATH`
 *   cancellations) NEVER strip or destroy the equipped suit.
 * - Marks `CUSTOM_DATA["suit"].destroyed = true` before clearing the chest slot, evicts runtime
 *   ownership/cache, and asynchronously persists `ACTIVE -> DESTROYED` in PostgreSQL (`INV-THR-001`).
 */
object SuitDeathListener {
    fun register() {
        Suit.logger.info("Confirmed-death Permadeath listener active (hooked at ServerPlayer.die HEAD)")
    }

    @JvmStatic
    fun onConfirmedPlayerDeath(entity: ServerPlayer, damageSource: DamageSource) {
        val strippedSuitUuids = mutableListOf<UUID>()
        var strippedCount = 0

        // Check equipped CHEST slot (primary exosuit mount).
        val chestStack = entity.getItemBySlot(EquipmentSlot.CHEST)
        var destroyedDisplayName = "외골격 슈트"
        val carrier = if (ExosuitCarrierItem.isActiveSuitStack(chestStack)) {
            SuitCarrierCodec.readActiveFromStack(chestStack)
        } else {
            null
        }
        if (carrier != null) {
            strippedSuitUuids += carrier.identity.suitUuid
            destroyedDisplayName = carrier.identity.displayName
            // Stamp destroyed=true into the ItemStack itself (zero heap destroyed-UUID set) before clearing slot.
            SuitCarrierCodec.markDestroyed(chestStack)
            entity.setItemSlot(EquipmentSlot.CHEST, ItemStack.EMPTY)
            entity.inventory.setChanged()
            strippedCount++
        }

        if (strippedCount > 0) {
            val playerUuid = entity.uuid
            val cause = damageSource.msgId
            SuitFlightController.clearPlayerTriggerState(playerUuid)

            entity.sendSystemMessage(
                Component.literal(
                    "[Suit] 치명적 손상! 장착 중이던 $destroyedDisplayName (${strippedCount}기)이 영구 파괴되었습니다."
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
                                "Suit permadeath recorded: suitUuid={}, owner={}, cause={}, transitioned={}",
                                suitUuid, playerUuid, cause, destroyed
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
