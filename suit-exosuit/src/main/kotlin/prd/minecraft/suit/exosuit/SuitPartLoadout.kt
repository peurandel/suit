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
    val activeSlots: Map<Int, String> = buildLegacyActiveSlots(muzzlePartId, tacticalPartIds),
    val activeSlotCapacity: Int = deriveActiveSlotCapacity(tacticalSlotCapacity, activeSlots),
    val maxWeapons: Int = deriveDefaultMaxWeapons(muzzlePartId, activeSlots, activeSlotCapacity),
    val activeSlotBakedParts: Map<Int, SuitPartDefinition> = emptyMap()
) {
    init {
        require(corePartId.isNotBlank()) { "corePartId must not be blank" }
        require(armorPartId.isNotBlank()) { "armorPartId must not be blank" }
        require(propulsionPartId.isNotBlank()) { "propulsionPartId must not be blank" }
        require(framePartId.isNotBlank()) { "framePartId must not be blank" }
        muzzlePartId?.let { require(it.isNotBlank()) { "muzzlePartId must not be blank" } }
        require(tacticalSlotCapacity in 0..SuitSlotLimits.MAX_TACTICAL_SLOTS) {
            "tacticalSlotCapacity out of range: $tacticalSlotCapacity"
        }
        require(activeSlotCapacity in 1..SuitSlotLimits.MAX_ACTIVE_SLOTS) {
            "activeSlotCapacity out of range: $activeSlotCapacity"
        }
        require(maxWeapons in 0..SuitSlotLimits.MAX_WEAPON_HARDPOINTS) {
            "maxWeapons out of range: $maxWeapons"
        }
        require(softwareSlotCapacity in 0..SuitSlotLimits.MAX_SOFTWARE_SLOTS) {
            "softwareSlotCapacity out of range: $softwareSlotCapacity"
        }
        require(tacticalPartIds.distinct().size == tacticalPartIds.size) {
            "Duplicate tactical active modules are not allowed"
        }
        require(tacticalPartIds.all { it.isNotBlank() }) { "tacticalPartIds must not contain blank IDs" }
        require(activeSlots.keys.all { it in 0 until activeSlotCapacity }) {
            "activeSlots keys must be in 0 until $activeSlotCapacity, got ${activeSlots.keys}"
        }
        require(activeSlots.values.all { it.isNotBlank() }) { "activeSlots must not contain blank IDs" }
        require(activeSlotBakedParts.keys.all { it in activeSlots.keys }) {
            "activeSlotBakedParts keys must be a subset of activeSlots keys"
        }
        // Duplicate partId is allowed for MUZZLE (shared cooldown), forbidden for TACTICAL.
        val seenTacticalIds = mutableSetOf<String>()
        var muzzleCount = 0
        for ((slotIdx, partId) in activeSlots.entries.sortedBy { it.key }) {
            val resolved = activeSlotBakedParts[slotIdx] ?: bakedParts[partId] ?: SuitPartRegistry.findPart(partId)
            if (resolved != null) {
                when (resolved.slot) {
                    SuitPartSlot.MUZZLE -> muzzleCount++
                    SuitPartSlot.TACTICAL -> require(seenTacticalIds.add(partId)) {
                        "Duplicate tactical active modules are not allowed: $partId"
                    }
                    else -> throw IllegalArgumentException("Active slot $slotIdx contains non-active part $partId (${resolved.slot})")
                }
            }
        }
        require(muzzleCount <= maxWeapons) {
            "Equipped weapons ($muzzleCount) exceed maxWeapons ($maxWeapons)"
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
    fun resolvePart(partId: String): SuitPartDefinition? =
        bakedParts[partId] ?: SuitPartRegistry.findPart(partId)

    /**
     * Resolves the exact vintage [SuitPartDefinition] mounted at hotbar active slot [slotIndex] (`0..7`),
     * preserving per-slot revisions when identical `MUZZLE` `partId`s are equipped simultaneously.
     */
    fun resolveActiveSlotPart(slotIndex: Int): SuitPartDefinition? =
        activeSlotBakedParts[slotIndex] ?: activeSlots[slotIndex]?.let { resolvePart(it) }

    /**
     * All active hotbar parts (`MUZZLE` and `TACTICAL`) sorted by hotbar index `0..7`.
     */
    fun installedActiveSlotParts(): List<Pair<Int, SuitPartDefinition>> =
        activeSlots.entries.sortedBy { it.key }.mapNotNull { (idx, _) ->
            resolveActiveSlotPart(idx)?.let { idx to it }
        }

    /**
     * Number of equipped `MUZZLE` weapons across `activeSlots`.
     */
    fun equippedWeaponCount(): Int =
        installedActiveSlotParts().count { (_, def) -> def.slot == SuitPartSlot.MUZZLE }

    /**
     * All installed functional parts (excluding the core itself) in deterministic order.
     * Preserves duplicates for dual-mounted `MUZZLE` weapons so detach accounting and death salvage conserve every part.
     */
    fun installedFunctionalParts(): List<SuitPartDefinition> = buildList {
        resolvePart(armorPartId)?.let { add(it) }
        resolvePart(propulsionPartId)?.let { add(it) }
        resolvePart(framePartId)?.let { add(it) }
        for ((_, def) in installedActiveSlotParts()) {
            add(def)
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
            muzzlePartId?.let { addProperty("muzzle_part_id", it) }
            add("tactical_part_ids", JsonArray().apply { tacticalPartIds.forEach { add(it) } })
            add("software_part_ids", JsonArray().apply { softwarePartIds.forEach { add(it) } })
            addProperty("tactical_slot_capacity", tacticalSlotCapacity)
            addProperty("software_slot_capacity", softwareSlotCapacity)
            add("active_slots", JsonObject().apply {
                for ((slotIdx, partId) in activeSlots.entries.sortedBy { it.key }) {
                    addProperty(slotIdx.toString(), partId)
                }
            })
            addProperty("active_slot_capacity", activeSlotCapacity)
            addProperty("max_weapons", maxWeapons)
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
            if (activeSlotBakedParts.isNotEmpty()) {
                val slotBakedObj = JsonObject()
                for ((slotIdx, def) in activeSlotBakedParts.entries.sortedBy { it.key }) {
                    if (bakedParts[def.partId] != def) {
                        slotBakedObj.add(slotIdx.toString(), JsonParser.parseString(def.toFullJson()))
                    }
                }
                if (slotBakedObj.size() > 0) {
                    add("active_slot_baked_parts", slotBakedObj)
                }
            }
        }
        return GSON.toJson(obj)
    }

    companion object {
        const val MAX_TACTICAL_SLOTS: Int = SuitSlotLimits.MAX_TACTICAL_SLOTS
        const val MAX_ACTIVE_SLOTS: Int = SuitSlotLimits.MAX_ACTIVE_SLOTS
        private val GSON = GsonBuilder().disableHtmlEscaping().create()

        fun buildLegacyActiveSlots(muzzlePartId: String?, tacticalPartIds: List<String>): Map<Int, String> =
            buildMap {
                var nextIdx = 0
                if (!muzzlePartId.isNullOrBlank()) {
                    put(0, muzzlePartId)
                    nextIdx = 1
                }
                for (tacId in tacticalPartIds) {
                    if (nextIdx >= SuitSlotLimits.MAX_ACTIVE_SLOTS) break
                    put(nextIdx++, tacId)
                }
            }

        private fun deriveActiveSlotCapacity(tacticalSlotCapacity: Int, activeSlots: Map<Int, String>): Int {
            val minNeeded = (activeSlots.keys.maxOrNull()?.plus(1) ?: 1)
            return maxOf((tacticalSlotCapacity + 1).coerceIn(1, SuitSlotLimits.MAX_ACTIVE_SLOTS), minNeeded)
                .coerceIn(1, SuitSlotLimits.MAX_ACTIVE_SLOTS)
        }

        private fun deriveDefaultMaxWeapons(
            muzzlePartId: String?,
            activeSlots: Map<Int, String>,
            activeSlotCapacity: Int
        ): Int {
            val baseline = if (!muzzlePartId.isNullOrBlank()) {
                maxOf(SuitSlotLimits.DEFAULT_WEAPON_HARDPOINTS, 1)
            } else {
                SuitSlotLimits.DEFAULT_WEAPON_HARDPOINTS
            }
            return maxOf(baseline, activeSlots.size.coerceAtMost(SuitSlotLimits.MAX_WEAPON_HARDPOINTS))
                .coerceIn(0, activeSlotCapacity.coerceIn(1, SuitSlotLimits.MAX_ACTIVE_SLOTS))
        }

        fun fromJson(json: String): SuitPartLoadout? = runCatching {
            val obj = JsonParser.parseString(json).asJsonObject
            val muzzleId = obj.get("muzzle_part_id")?.takeIf { !it.isJsonNull }?.asString?.takeIf { it.isNotBlank() }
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

            val parsedActiveSlots: Map<Int, String> = if (obj.has("active_slots") && obj.get("active_slots").isJsonObject) {
                buildMap {
                    obj.getAsJsonObject("active_slots").entrySet().forEach { (k, v) ->
                        val idx = k.toIntOrNull()
                        val pid = v.takeIf { !it.isJsonNull }?.asString?.takeIf { it.isNotBlank() }
                        if (idx != null && pid != null) {
                            put(idx, pid)
                        }
                    }
                }
            } else {
                // Legacy carrier/DB loadout without active_slots: slot 0 = muzzle, slots 1..N = tacticals (INV-SPEC-IMMUTABLE)
                buildLegacyActiveSlots(muzzleId, tacticals)
            }

            val activeSlotBakedParts = mutableMapOf<Int, SuitPartDefinition>()
            obj.getAsJsonObject("active_slot_baked_parts")?.entrySet()?.forEach { (k, v) ->
                val idx = k.toIntOrNull()
                if (idx != null && v.isJsonObject) {
                    SuitPartDefinition.fromFullJsonObject(v.asJsonObject)?.let { activeSlotBakedParts[idx] = it }
                }
            }

            val activeCap = obj.get("active_slot_capacity")?.takeIf { !it.isJsonNull }?.asInt
                ?: deriveActiveSlotCapacity(tacCap, parsedActiveSlots)
            val maxWeapons = obj.get("max_weapons")?.takeIf { !it.isJsonNull }?.asInt
                ?: deriveDefaultMaxWeapons(muzzleId, parsedActiveSlots, activeCap)

            SuitPartLoadout(
                corePartId = obj.get("core_part_id").asString,
                armorPartId = obj.get("armor_part_id").asString,
                propulsionPartId = obj.get("propulsion_part_id").asString,
                framePartId = obj.get("frame_part_id").asString,
                muzzlePartId = muzzleId,
                tacticalPartIds = tacticals,
                softwarePartIds = softwares,
                tacticalSlotCapacity = tacCap,
                softwareSlotCapacity = swCap,
                scaleModifier = obj.get("scale_modifier")?.takeIf { !it.isJsonNull }?.asDouble ?: 1.0,
                ballisticMitigation = obj.get("ballistic_mitigation")?.takeIf { !it.isJsonNull }?.asDouble ?: 0.0,
                explosionMitigation = obj.get("explosion_mitigation")?.takeIf { !it.isJsonNull }?.asDouble ?: 0.0,
                recoilReduction = obj.get("recoil_reduction")?.takeIf { !it.isJsonNull }?.asDouble ?: 0.0,
                bakedParts = bakedParts.toMap(),
                activeSlots = parsedActiveSlots,
                activeSlotCapacity = activeCap,
                maxWeapons = maxWeapons,
                activeSlotBakedParts = activeSlotBakedParts.toMap()
            )
        }.getOrNull()
    }
}
