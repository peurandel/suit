package prd.minecraft.suit.exosuit

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * Immutable loadout baked into an assembled suit carrier and mirrored into PostgreSQL `suits.loadout_json`.
 *
 * - Supports optional frame-governed MUZZLE hardpoints (0..N, duplicate MUZZLE parts allowed for dual-mounts),
 *   direct virtual combat hotbar assignment (`hotbarSlots` 0..7, sparse/arbitrary ordering), and expanded
 *   per-core SOFTWARE chips (`softwareSlotCapacity` up to 36).
 * - Preserves per-part and per-hotbar-slot vintage snapshots (`bakedParts`, `bakedHotbarParts`) so detaching,
 *   firing duplicate muzzles of different revisions, or claiming later NEVER mutates stats (`INV-SPEC-IMMUTABLE`).
 * - Backwards-compatible with legacy JSON payloads containing only single `muzzle_part_id` + `tactical_part_ids`.
 */
data class SuitPartLoadout(
    val corePartId: String,
    val armorPartId: String,
    val propulsionPartId: String,
    val framePartId: String,
    val muzzlePartId: String? = null,
    val tacticalPartIds: List<String> = emptyList(),
    val softwarePartIds: List<String> = emptyList(),
    val tacticalSlotCapacity: Int = SuitSlotLimits.DEFAULT_TACTICAL_SLOTS,
    val softwareSlotCapacity: Int = SuitSlotLimits.DEFAULT_SOFTWARE_SLOTS,
    val scaleModifier: Double = 1.0,
    val ballisticMitigation: Double = 0.0,
    val explosionMitigation: Double = 0.0,
    val recoilReduction: Double = 0.0,
    val bakedParts: Map<String, SuitPartDefinition> = emptyMap(),
    val muzzlePartIds: List<String> = listOfNotNull(muzzlePartId?.takeIf { it.isNotBlank() }),
    val muzzleSlotCapacity: Int = maxOf(SuitSlotLimits.DEFAULT_MUZZLE_SLOTS, muzzlePartIds.size),
    val hotbarSlots: Map<Int, String> = defaultHotbarSlots(muzzlePartIds, tacticalPartIds),
    val bakedHotbarParts: Map<Int, SuitPartDefinition> = emptyMap()
) {
    init {
        require(corePartId.isNotBlank()) { "corePartId must not be blank" }
        require(armorPartId.isNotBlank()) { "armorPartId must not be blank" }
        require(propulsionPartId.isNotBlank()) { "propulsionPartId must not be blank" }
        require(framePartId.isNotBlank()) { "framePartId must not be blank" }
        require(muzzlePartId == null || muzzlePartId.isNotBlank()) { "muzzlePartId must be null or non-blank" }
        require(muzzleSlotCapacity in 0..SuitSlotLimits.MAX_MUZZLE_SLOTS) {
            "muzzleSlotCapacity out of range: $muzzleSlotCapacity"
        }
        require(tacticalSlotCapacity in 0..SuitSlotLimits.MAX_TACTICAL_SLOTS) {
            "tacticalSlotCapacity out of range: $tacticalSlotCapacity"
        }
        require(softwareSlotCapacity in 0..SuitSlotLimits.MAX_SOFTWARE_SLOTS) {
            "softwareSlotCapacity out of range: $softwareSlotCapacity"
        }
        require(muzzlePartIds.size <= muzzleSlotCapacity) {
            "At most $muzzleSlotCapacity muzzle hardpoints are allowed for this frame"
        }
        require(muzzlePartIds.all { it.isNotBlank() }) { "muzzlePartIds must not contain blank IDs" }
        require(tacticalPartIds.size <= tacticalSlotCapacity) {
            "At most $tacticalSlotCapacity tactical active slots are allowed for this core"
        }
        require(tacticalPartIds.distinct().size == tacticalPartIds.size) {
            "Duplicate tactical active modules are not allowed"
        }
        require(tacticalPartIds.all { it.isNotBlank() }) { "tacticalPartIds must not contain blank IDs" }
        require(muzzlePartIds.size + tacticalPartIds.size <= SuitSlotLimits.MAX_HOTBAR_SLOTS) {
            "Total muzzle + tactical modules cannot exceed ${SuitSlotLimits.MAX_HOTBAR_SLOTS} hotbar slots"
        }
        require(hotbarSlots.keys.all { it in 0 until SuitSlotLimits.MAX_HOTBAR_SLOTS }) {
            "hotbarSlots indices must be in 0..${SuitSlotLimits.MAX_HOTBAR_SLOTS - 1}"
        }
        require(hotbarSlots.values.all { it.isNotBlank() }) { "hotbarSlots must not contain blank part IDs" }
        require(bakedHotbarParts.keys.all { it in 0 until SuitSlotLimits.MAX_HOTBAR_SLOTS }) {
            "bakedHotbarParts indices must be in 0..${SuitSlotLimits.MAX_HOTBAR_SLOTS - 1}"
        }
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
    fun resolvePart(partId: String?): SuitPartDefinition? {
        if (partId.isNullOrBlank()) return null
        return bakedParts[partId] ?: SuitPartRegistry.findPart(partId)
    }

    /**
     * Resolves the vintage part definition assigned to virtual combat hotbar slot [hotbarIndex] (`0..7`),
     * preserving distinct revisions when duplicate MUZZLE parts are mounted.
     */
    fun resolveHotbarPart(hotbarIndex: Int): SuitPartDefinition? {
        if (hotbarIndex !in 0 until SuitSlotLimits.MAX_HOTBAR_SLOTS) return null
        bakedHotbarParts[hotbarIndex]?.let { return it }
        return hotbarSlots[hotbarIndex]?.let { resolvePart(it) }
    }

    /**
     * Returns `(hotbarIndex, SuitPartDefinition)` pairs for all occupied virtual hotbar slots (`0..7`)
     * in ascending slot order.
     */
    fun resolvedHotbarEntries(): List<Pair<Int, SuitPartDefinition>> =
        hotbarSlots.keys.sorted().mapNotNull { idx ->
            resolveHotbarPart(idx)?.let { idx to it }
        }

    /**
     * All installed functional parts (excluding the core itself) in deterministic order,
     * preserving duplicate MUZZLE instances and their per-slot vintage snapshots.
     */
    fun installedFunctionalParts(): List<SuitPartDefinition> = buildList {
        resolvePart(armorPartId)?.let { add(it) }
        resolvePart(propulsionPartId)?.let { add(it) }
        resolvePart(framePartId)?.let { add(it) }
        for (idx in hotbarSlots.keys.sorted()) {
            resolveHotbarPart(idx)?.let { add(it) }
        }
        for (swId in softwarePartIds) {
            resolvePart(swId)?.let { add(it) }
        }
    }

    fun toJson(): String {
        val obj = JsonObject().apply {
            addProperty("core_part_id", corePartId)
            addProperty("armor_part_id", armorPartId)
            addProperty("propulsion_part_id", propulsionPartId)
            addProperty("frame_part_id", framePartId)
            val compatMuzzle = muzzlePartId ?: muzzlePartIds.firstOrNull()
            if (compatMuzzle != null) {
                addProperty("muzzle_part_id", compatMuzzle)
            }
            add("muzzle_part_ids", JsonArray().apply { muzzlePartIds.forEach { add(it) } })
            add("tactical_part_ids", JsonArray().apply { tacticalPartIds.forEach { add(it) } })
            add("software_part_ids", JsonArray().apply { softwarePartIds.forEach { add(it) } })
            val hotbarObj = JsonObject()
            for (idx in hotbarSlots.keys.sorted()) {
                hotbarSlots[idx]?.let { hotbarObj.addProperty(idx.toString(), it) }
            }
            add("hotbar_slots", hotbarObj)
            addProperty("muzzle_slot_capacity", muzzleSlotCapacity)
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
            if (bakedHotbarParts.isNotEmpty()) {
                val bakedHbObj = JsonObject()
                for (idx in bakedHotbarParts.keys.sorted()) {
                    bakedHotbarParts[idx]?.let { def ->
                        bakedHbObj.add(idx.toString(), JsonParser.parseString(def.toFullJson()))
                    }
                }
                add("baked_hotbar_parts", bakedHbObj)
            }
        }
        return GSON.toJson(obj)
    }

    companion object {
        const val MAX_TACTICAL_SLOTS: Int = SuitSlotLimits.MAX_TACTICAL_SLOTS
        private val GSON = GsonBuilder().disableHtmlEscaping().create()

        fun defaultHotbarSlots(muzzlePartIds: List<String>, tacticalPartIds: List<String>): Map<Int, String> {
            val map = linkedMapOf<Int, String>()
            var idx = 0
            for (id in muzzlePartIds) {
                if (idx >= SuitSlotLimits.MAX_HOTBAR_SLOTS) break
                if (id.isNotBlank()) map[idx++] = id
            }
            for (id in tacticalPartIds) {
                if (idx >= SuitSlotLimits.MAX_HOTBAR_SLOTS) break
                if (id.isNotBlank()) map[idx++] = id
            }
            return map
        }

        fun fromJson(json: String): SuitPartLoadout? = runCatching {
            val obj = JsonParser.parseString(json).asJsonObject
            val legacyMuzzle = obj.get("muzzle_part_id")
                ?.takeIf { !it.isJsonNull }?.asString?.takeIf { it.isNotBlank() }

            val muzzles = if (obj.has("muzzle_part_ids") && obj.get("muzzle_part_ids").isJsonArray) {
                obj.getAsJsonArray("muzzle_part_ids")
                    .mapNotNull { el -> el.takeIf { !it.isJsonNull }?.asString?.takeIf { it.isNotBlank() } }
            } else {
                listOfNotNull(legacyMuzzle)
            }
            val tacticals = obj.getAsJsonArray("tactical_part_ids")
                ?.mapNotNull { el -> el.takeIf { !it.isJsonNull }?.asString?.takeIf { it.isNotBlank() } }
                ?: emptyList()
            val softwares = obj.getAsJsonArray("software_part_ids")
                ?.mapNotNull { el -> el.takeIf { !it.isJsonNull }?.asString?.takeIf { it.isNotBlank() } }
                ?: emptyList()

            val parsedHotbar = mutableMapOf<Int, String>()
            obj.getAsJsonObject("hotbar_slots")?.entrySet()?.forEach { (k, v) ->
                val idx = k.toIntOrNull()
                val id = v.takeIf { !it.isJsonNull }?.asString?.takeIf { it.isNotBlank() }
                if (idx != null && idx in 0 until SuitSlotLimits.MAX_HOTBAR_SLOTS && id != null) {
                    parsedHotbar[idx] = id
                }
            }
            val effectiveHotbar = if (obj.has("hotbar_slots")) {
                parsedHotbar.toSortedMap()
            } else {
                defaultHotbarSlots(muzzles, tacticals)
            }

            val muzzleCap = obj.get("muzzle_slot_capacity")?.takeIf { !it.isJsonNull }?.asInt
                ?: maxOf(SuitSlotLimits.DEFAULT_MUZZLE_SLOTS, muzzles.size)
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
            val bakedHotbarParts = mutableMapOf<Int, SuitPartDefinition>()
            obj.getAsJsonObject("baked_hotbar_parts")?.entrySet()?.forEach { (key, value) ->
                val idx = key.toIntOrNull()
                if (idx != null && idx in 0 until SuitSlotLimits.MAX_HOTBAR_SLOTS && value.isJsonObject) {
                    SuitPartDefinition.fromFullJsonObject(value.asJsonObject)?.let { bakedHotbarParts[idx] = it }
                }
            }

            SuitPartLoadout(
                corePartId = obj.get("core_part_id").asString,
                armorPartId = obj.get("armor_part_id").asString,
                propulsionPartId = obj.get("propulsion_part_id").asString,
                framePartId = obj.get("frame_part_id").asString,
                muzzlePartId = muzzles.firstOrNull(),
                muzzlePartIds = muzzles,
                tacticalPartIds = tacticals,
                softwarePartIds = softwares,
                hotbarSlots = effectiveHotbar,
                muzzleSlotCapacity = muzzleCap,
                tacticalSlotCapacity = tacCap,
                softwareSlotCapacity = swCap,
                scaleModifier = obj.get("scale_modifier")?.takeIf { !it.isJsonNull }?.asDouble ?: 1.0,
                ballisticMitigation = obj.get("ballistic_mitigation")?.takeIf { !it.isJsonNull }?.asDouble ?: 0.0,
                explosionMitigation = obj.get("explosion_mitigation")?.takeIf { !it.isJsonNull }?.asDouble ?: 0.0,
                recoilReduction = obj.get("recoil_reduction")?.takeIf { !it.isJsonNull }?.asDouble ?: 0.0,
                bakedParts = bakedParts.toMap(),
                bakedHotbarParts = bakedHotbarParts.toMap()
            )
        }.getOrNull()
    }
}
