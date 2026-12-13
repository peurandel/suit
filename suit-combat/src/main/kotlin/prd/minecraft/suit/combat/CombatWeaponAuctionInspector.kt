package prd.minecraft.suit.combat

import com.google.gson.JsonObject
import net.minecraft.world.item.ItemStack
import prd.minecraft.suit.core.persistence.AuctionItemInspection
import prd.minecraft.suit.core.persistence.AuctionItemInspectorPort

/**
 * Inspects `:suit-combat` non-fungible Polymer firearms (`suit:sf_weapon`, `suit:sf_ammo`) for Auction House (`INV-MOD-001`).
 */
class CombatWeaponAuctionInspector : AuctionItemInspectorPort {
    override val inspectorId: String = "suit-combat"

    override fun supportsItemId(normalizedItemId: String, stack: ItemStack): Boolean =
        normalizedItemId in setOf("suit:sf_weapon", "suit:sf_ammo") ||
            SfWeaponItem.isWeaponStack(stack) ||
            SfAmmoItem.readAmmoKey(stack) != null

    override fun inspect(normalizedItemId: String, stack: ItemStack): AuctionItemInspection {
        if (normalizedItemId == "suit:sf_weapon" || SfWeaponItem.isWeaponStack(stack)) {
            val state = SfWeaponItem.readState(stack)
                ?: return AuctionItemInspection(false, "손상되거나 유효하지 않은 SF 무기 데이터입니다.")
            val def = CombatRuntime.definitionRegistry.weapon(state.weaponKey)
            val specObj = JsonObject().apply {
                addProperty("kind", "SF_WEAPON")
                addProperty("weaponKey", state.weaponKey)
                addProperty("ammoKey", state.ammoKey)
                addProperty("rounds", state.rounds)
                addProperty("fireMode", state.fireMode.name)
                addProperty("attachments", state.attachmentKeys.values.joinToString(","))
            }
            return AuctionItemInspection(
                accepted = true,
                category = "WEAPON",
                displayName = def?.displayName ?: state.weaponKey,
                specSummaryJson = specObj.toString()
            )
        }

        val ammoKey = SfAmmoItem.readAmmoKey(stack)
            ?: return AuctionItemInspection(false, "유효하지 않은 SF 탄약 데이터입니다.")
        val def = CombatRuntime.definitionRegistry.ammo(ammoKey)
        val specObj = JsonObject().apply {
            addProperty("kind", "SF_AMMO")
            addProperty("ammoKey", ammoKey)
            addProperty("count", stack.count)
        }
        return AuctionItemInspection(
            accepted = true,
            category = "WEAPON",
            displayName = def?.displayName ?: ammoKey,
            specSummaryJson = specObj.toString()
        )
    }
}
