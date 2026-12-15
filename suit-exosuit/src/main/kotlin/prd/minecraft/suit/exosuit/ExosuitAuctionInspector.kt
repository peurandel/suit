package prd.minecraft.suit.exosuit

import com.google.gson.JsonObject
import net.minecraft.world.item.ItemStack
import prd.minecraft.suit.core.persistence.AuctionItemInspection
import prd.minecraft.suit.core.persistence.AuctionItemInspectorPort

/**
 * Inspects `:suit-exosuit` non-fungible assets (`suit:exosuit_carrier`, `suit:suit_core`, `suit:suit_part`, `SLB1:` paper)
 * for `:suit-economy` Auction House (`INV-AUC-003`, `INV-MOD-001`).
 */
class ExosuitAuctionInspector : AuctionItemInspectorPort {
    override val inspectorId: String = "suit-exosuit"

    override fun supportsItemId(normalizedItemId: String, stack: ItemStack): Boolean =
        normalizedItemId in setOf("suit:exosuit_carrier", "suit:suit_core", "suit:suit_part") ||
            SuitItems.isCarrierItemType(stack) ||
            SuitItems.isCoreItemType(stack) ||
            SuitItems.isPartItemType(stack) ||
            (normalizedItemId == "minecraft:paper" && SuitLoadoutBlueprintCodec.readPaperStack(stack) != null)

    override fun inspect(normalizedItemId: String, stack: ItemStack): AuctionItemInspection {
        // 1. Exosuit Carrier
        if (normalizedItemId == "suit:exosuit_carrier" || SuitItems.isCarrierItemType(stack)) {
            val carrier = SuitCarrierCodec.readFromStack(stack)
                ?: return AuctionItemInspection(false, "유효하지 않은 슈트 캐리어 데이터입니다.")
            if (carrier.destroyed) {
                return AuctionItemInspection(false, "파괴된 슈트는 경매에 등록할 수 없습니다.")
            }
            if (carrier.cipher.isEncrypted) {
                return AuctionItemInspection(false, "암호화된 슈트는 암호 해제 후 경매에 등록할 수 있습니다.")
            }
            val specObj = JsonObject().apply {
                addProperty("kind", "SUIT_CARRIER")
                addProperty("suitUuid", carrier.identity.suitUuid.toString())
                addProperty("blueprintId", carrier.identity.blueprintId)
                addProperty("revision", carrier.identity.blueprintRevision)
                addProperty("maxFuel", carrier.bakedSpec.maxFuel)
                addProperty("maxHeat", carrier.bakedSpec.maxHeat)
                addProperty("maxImpulseCharges", carrier.bakedSpec.maxImpulseCharges)
                addProperty("baseThrustSpeed", carrier.bakedSpec.baseThrustSpeed)
                addProperty("deploymentMode", carrier.deploymentMode.name)
                addProperty("sealed", carrier.sealed)
                addProperty("tuningCount", carrier.tuningCount)
            }
            val cosmeticObj = JsonObject().apply {
                addProperty("projectionItemId", carrier.identity.projectionItemId)
                carrier.identity.tintRgb?.let { addProperty("tintRgb", it) }
                carrier.identity.trimPattern?.let { addProperty("trimPattern", it) }
                carrier.identity.trimMaterial?.let { addProperty("trimMaterial", it) }
            }
            val loadoutCode = carrier.loadout?.let { lo ->
                runCatching {
                    val payload = SuitLoadoutBlueprintPayload(
                        name = SuitLoadoutBlueprintPayload.sanitizeName(carrier.identity.displayName, "경매 슈트"),
                        corePartId = lo.corePartId,
                        armorPartId = lo.armorPartId,
                        propulsionPartId = lo.propulsionPartId,
                        framePartId = lo.framePartId,
                        activeSlots = lo.activeSlots,
                        softwarePartIds = lo.softwarePartIds
                    )
                    SuitLoadoutBlueprintCodec.encode(payload)
                }.getOrNull()
            }
            return AuctionItemInspection(
                accepted = true,
                category = "SUIT",
                displayName = carrier.identity.displayName,
                specSummaryJson = specObj.toString(),
                suitLoadoutCode = loadoutCode,
                cosmeticHintJson = cosmeticObj.toString()
            )
        }

        // 2. Physical Suit Core
        if (normalizedItemId == "suit:suit_core" || SuitItems.isCoreItemType(stack)) {
            val core = SuitCoreItem.readCoreData(stack)
                ?: return AuctionItemInspection(false, "손상되거나 유효하지 않은 슈트 코어입니다.")
            val specObj = JsonObject().apply {
                addProperty("kind", "SUIT_CORE")
                addProperty("partId", core.bakedDefinition.partId)
                addProperty("revision", core.bakedDefinition.revision)
                addProperty("coreUuid", core.coreUuid.toString())
            }
            return AuctionItemInspection(
                accepted = true,
                category = "SUIT",
                displayName = core.bakedDefinition.displayName,
                specSummaryJson = specObj.toString()
            )
        }

        // 3. Functional Suit Part
        if (normalizedItemId == "suit:suit_part" || SuitItems.isPartItemType(stack)) {
            val part = SuitPartItem.readPartDefinition(stack)
                ?: return AuctionItemInspection(false, "유효하지 않은 슈트 부품 데이터입니다.")
            val specObj = JsonObject().apply {
                addProperty("kind", "SUIT_PART")
                addProperty("partId", part.partId)
                addProperty("slot", part.slot.name)
                addProperty("revision", part.revision)
            }
            return AuctionItemInspection(
                accepted = true,
                category = "SUIT",
                displayName = part.displayName,
                specSummaryJson = specObj.toString()
            )
        }

        // 4. Tradable SLB1: Loadout Blueprint Paper
        val bp = SuitLoadoutBlueprintCodec.readPaperStack(stack)
            ?: return AuctionItemInspection(false, "지원되지 않는 Exosuit 아이템입니다: $normalizedItemId")
        val specObj = JsonObject().apply {
            addProperty("kind", "LOADOUT_BLUEPRINT")
            bp.corePartId?.let { addProperty("corePartId", it) }
            addProperty("activeSlotCount", bp.activeSlots.size)
            addProperty("softwareCount", bp.softwarePartIds.size)
        }
        return AuctionItemInspection(
            accepted = true,
            category = "BLUEPRINT_SLB",
            displayName = "[청사진] ${bp.name}",
            specSummaryJson = specObj.toString(),
            suitLoadoutCode = SuitLoadoutBlueprintCodec.encode(bp)
        )
    }
}
