package prd.minecraft.suit.exosuit

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * Immutable loadout baked into an assembled suit carrier and mirrored into PostgreSQL `suits.loadout_json`.
 * Preserves per-part vintage snapshots (`bakedParts`) so detaching, firing weapons, or claiming later
 * NEVER mutates stats when `suit_part_definitions` is revised or retired (`INV-SPEC-IMMUTABLE`).
 */
data class SuitPartLoadout(
    val corePartId: String,
    val armorPartId: String,
    val propulsionPartId: String,
    val framePartId: String,
    val muzzlePartId: String,
    val tacticalPartIds: List<String> = emptyList(),
    val softwarePartIds: List<String> = emptyList(),
    val tacticalSlotCapacity: Int = SuitSlotLimits.DEFAULT_TACTICAL_SLOTS,
    val softwareSlotCapacity: Int = SuitSlotLimits.DEFAULT_SOFTWARE_SLOTS,
    val scaleModifier: Double = 1.0,
    val ballisticMitigation: Double = 0.0,
    val explosionMitigation: Double = 0.0,
    val recoilReduction: Double = 0.0,
    val bakedParts: Map<String, SuitPartDefinition> = emptyMap()
) {
    init {
        require(corePartId.isNotBlank()) { "corePartId must not be blank" }
        require(armorPartId.isNotBlank()) { "armorPartId must not be blank" }
        require(propulsionPartId.isNotBlank()) { "propulsionPartId must not be blank" }
        require(framePartId.isNotBlank()) { "framePartId must not be blank" }
        require(muzzlePartId.isNotBlank()) { "muzzlePartId must not be blank" }
        require(tacticalSlotCapacity in 0..SuitSlotLimits.MAX_TACTICAL_SLOTS) {
            "tacticalSlotCapacity out of range: $tacticalSlotCapacity"
        }
        require(softwareSlotCapacity in 0..SuitSlotLimits.MAX_SOFTWARE_SLOTS) {
            "softwareSlotCapacity out of range: $softwareSlotCapacity"
        }
        require(tacticalPartIds.size <= tacticalSlotCapacity) {
            "At most $tacticalSlotCapacity tactical active slots are allowed for this core"
        }
        require(tacticalPartIds.distinct().size == tacticalPartIds.size) {
            "Duplicate tactical active modules are not allowed"
        }
        require(tacticalPartIds.all { it.isNotBlank() }) { "tacticalPartIds must not contain blank IDs" }
        require(softwarePartIds.size <= softwareSlotCapacity) {
            "At most $softwareSlotCapacity software chips are allowed for this core"
        }
        require(softwarePartIds.distinct().size == softwarePartIds.size) {
            "Duplicate software chips are not allowed"
        }
        require(softwarePartIds.all { it.isNotBlank() }) { "softwarePartIds must not contain blank IDs" }
        require(scaleModifier in SuitAssemblyPolicy.MIN_SCALE_MODIFIER..SuitAssemblyPolicy.MAX_SCALE_MODIFIER && scaleModifier.isFinite()) {
            "scaleModifier out of range"
        }
        require(ballisticMitigation in 0.0..0.9 && ballisticMitigation.isFinite()) { "ballisticMitigation out of range" }
        require(explosionMitigation in 0.0..0.9 && explosionMitigation.isFinite()) { "explosionMitigation out of range" }
        require(recoilReduction in 0.0..1.0 && recoilReduction.isFinite()) { "recoilReduction out of range" }
    }

    /**
     * Resolves a part definition from this loadout's vintage baked snapshot first (`INV-SPEC-IMMUTABLE`),
     * falling back to the live registry only for legacy loadouts without embedded snapshots.
     */
    fun resolvePart(partId: String): SuitPartDefinition? =
        bakedParts[partId] ?: SuitPartRegistry.findPart(partId)

    /**
     * All installed functional parts (excluding the core itself) in deterministic order.
     */
    fun installedFunctionalParts(): List<SuitPartDefinition> {
        val ids = buildList {
            add(armorPartId)
            add(propulsionPartId)
            add(framePartId)
            add(muzzlePartId)
            addAll(tacticalPartIds)
            addAll(softwarePartIds)
        }
        return ids.mapNotNull { resolvePart(it) }
    }

    fun toJson(): String {
        val obj = JsonObject().apply {
            addProperty("core_part_id", corePartId)
            addProperty("armor_part_id", armorPartId)
            addProperty("propulsion_part_id", propulsionPartId)
            addProperty("frame_part_id", framePartId)
            addProperty("muzzle_part_id", muzzlePartId)
            add("tactical_part_ids", JsonArray().apply { tacticalPartIds.forEach { add(it) } })
            add("software_part_ids", JsonArray().apply { softwarePartIds.forEach { add(it) } })
            addProperty("tactical_slot_capacity", tacticalSlotCapacity)
            addProperty("software_slot_capacity", softwareSlotCapacity)
            addProperty("scale_modifier", scaleModifier)
            addProperty("ballistic_mitigation", ballisticMitigation)
            addProperty("explosion_mitigation", explosionMitigation)
            addProperty("recoil_reduction", recoilReduction)
            if (bakedParts.isNotEmpty()) {
                val bakedObj = JsonObject()
                for ((id, def) in bakedParts) {
                    bakedObj.add(id, JsonParser.parseString(def.toFullJson()))
                }
                add("baked_parts", bakedObj)
            }
        }
        return GSON.toJson(obj)
    }

    companion object {
        const val MAX_TACTICAL_SLOTS: Int = SuitSlotLimits.MAX_TACTICAL_SLOTS
        private val GSON = GsonBuilder().disableHtmlEscaping().create()

        fun fromJson(json: String): SuitPartLoadout? = runCatching {
            val obj = JsonParser.parseString(json).asJsonObject
            val tacticals = obj.getAsJsonArray("tactical_part_ids")
                ?.mapNotNull { el -> el.takeIf { !it.isJsonNull }?.asString?.takeIf { it.isNotBlank() } }
                ?: emptyList()
            val softwares = obj.getAsJsonArray("software_part_ids")
                ?.mapNotNull { el -> el.takeIf { !it.isJsonNull }?.asString?.takeIf { it.isNotBlank() } }
                ?: emptyList()
            val tacCap = obj.get("tactical_slot_capacity")?.takeIf { !it.isJsonNull }?.asInt
                ?: maxOf(SuitSlotLimits.DEFAULT_TACTICAL_SLOTS, tacticals.size)
            val swCap = obj.get("software_slot_capacity")?.takeIf { !it.isJsonNull }?.asInt
                ?: maxOf(SuitSlotLimits.DEFAULT_SOFTWARE_SLOTS, softwares.size)

            val bakedParts = mutableMapOf<String, SuitPartDefinition>()
            obj.getAsJsonObject("baked_parts")?.entrySet()?.forEach { (key, value) ->
                if (value.isJsonObject) {
                    SuitPartDefinition.fromFullJsonObject(value.asJsonObject)?.let { bakedParts[key] = it }
                }
            }

            SuitPartLoadout(
                corePartId = obj.get("core_part_id").asString,
                armorPartId = obj.get("armor_part_id").asString,
                propulsionPartId = obj.get("propulsion_part_id").asString,
                framePartId = obj.get("frame_part_id").asString,
                muzzlePartId = obj.get("muzzle_part_id").asString,
                tacticalPartIds = tacticals,
                softwarePartIds = softwares,
                tacticalSlotCapacity = tacCap,
                softwareSlotCapacity = swCap,
                scaleModifier = obj.get("scale_modifier")?.takeIf { !it.isJsonNull }?.asDouble ?: 1.0,
                ballisticMitigation = obj.get("ballistic_mitigation")?.takeIf { !it.isJsonNull }?.asDouble ?: 0.0,
                explosionMitigation = obj.get("explosion_mitigation")?.takeIf { !it.isJsonNull }?.asDouble ?: 0.0,
                recoilReduction = obj.get("recoil_reduction")?.takeIf { !it.isJsonNull }?.asDouble ?: 0.0,
                bakedParts = bakedParts.toMap()
            )
        }.getOrNull()
    }
}
