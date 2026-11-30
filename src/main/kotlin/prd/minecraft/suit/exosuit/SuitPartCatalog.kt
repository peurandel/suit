package prd.minecraft.suit.exosuit

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * 7 data-driven exosuit component slot types:
 * 5 core slots + variable Tactical Active slots + variable Software/Passive Chip slots.
 */
enum class SuitPartSlot(val displayName: String, val defaultProjectionItemId: String) {
    CORE("동력 코어", "minecraft:heart_of_the_sea"),
    ARMOR("장갑 모듈", "minecraft:iron_chestplate"),
    PROPULSION("추진계", "minecraft:firework_rocket"),
    FRAME("골격/안정화", "minecraft:piston"),
    MUZZLE("주무장 포구", "minecraft:crossbow"),
    TACTICAL("전술 액티브", "minecraft:amethyst_shard"),
    SOFTWARE("소프트웨어 칩", "minecraft:comparator")
}

/**
 * Fully data-driven definition for a single exosuit component part or core,
 * persisted in PostgreSQL `suit_part_definitions` and baked immutably into physical items
 * and assembled suit loadouts (`INV-SPEC-IMMUTABLE`, `REQ-3A1-001`, `REQ-3A1-002`).
 */
data class SuitPartDefinition(
    val partId: String,
    val revision: Int = 1,
    val slot: SuitPartSlot,
    val displayName: String,
    val summary: String = "",
    val behaviorKey: String? = null,
    val detachPolicy: PartDetachPolicy = PartDetachPolicy.RECOVERABLE,
    val active: Boolean = true,
    val costCoins: Long = 1_000L,
    val projectionItemId: String = slot.defaultProjectionItemId,
    val tintRgb: Int? = null,
    val fuelDelta: Int = 0,
    val heatCapacityDelta: Double = 0.0,
    val coolingPerSecMultiplier: Double = 1.0,
    val heatGainMultiplier: Double = 1.0,
    val fuelCostMultiplier: Double = 1.0,
    val thrustMultiplier: Double = 1.0,
    val verticalLiftMultiplier: Double = 1.0,
    val alphaOverride: Double? = null,
    val betaOverride: Double? = null,
    val maxChargesOverride: Int? = null,
    val scaleModifier: Double = 1.0,
    val ballisticMitigation: Double = 0.0,
    val explosionMitigation: Double = 0.0,
    val recoilReduction: Double = 0.0,
    // Weapon / Tactical data-driven fields (behavior_key executes logic, DB provides numbers)
    val weaponRange: Double = 0.0,
    val weaponDamage: Float = 0.0f,
    val weaponFuelCost: Int = 0,
    val weaponHeatGain: Double = 0.0,
    val weaponCooldownMs: Long = 0L,
    val weaponOffensive: Boolean = false,
    val effectRadius: Double = 0.0,
    val effectDurationTicks: Int = 0,
    val effectAmplifier: Int = 0,
    // Core-only data-driven policy & variable slot fields
    val deploymentMode: SuitDeploymentMode = SuitDeploymentMode.DIRECT_CHEST,
    val mutabilityPolicy: SuitMutabilityPolicy = SuitMutabilityPolicy.MUTABLE_AT_ARMORY,
    val armorConstraint: ArmorConstraint = ArmorConstraint.ANY,
    val tacticalSlotCount: Int = 2,
    val softwareSlotCount: Int = 1,
    val usesNanoparticles: Boolean = false,
    val tuningFeeCoins: Long? = null
) {
    init {
        require(partId.isNotBlank()) { "partId must not be blank" }
        require(revision >= 1) { "revision must be >= 1" }
        require(displayName.isNotBlank()) { "displayName must not be blank" }
        require(costCoins >= 0L) { "costCoins must be non-negative" }
        require(coolingPerSecMultiplier > 0.0 && coolingPerSecMultiplier.isFinite())
        require(heatGainMultiplier > 0.0 && heatGainMultiplier.isFinite())
        require(fuelCostMultiplier > 0.0 && fuelCostMultiplier.isFinite())
        require(thrustMultiplier > 0.0 && thrustMultiplier.isFinite())
        require(verticalLiftMultiplier > 0.0 && verticalLiftMultiplier.isFinite())
        require(scaleModifier in 0.5..2.0 && scaleModifier.isFinite())
        require(ballisticMitigation in 0.0..0.9 && ballisticMitigation.isFinite())
        require(explosionMitigation in 0.0..0.9 && explosionMitigation.isFinite())
        require(recoilReduction in 0.0..1.0 && recoilReduction.isFinite())
        alphaOverride?.let { require(it in 0.0..1.0 && it.isFinite()) }
        betaOverride?.let { require(it >= 0.0 && it.isFinite()) }
        maxChargesOverride?.let { require(it in 1..6) }
        require(weaponRange >= 0.0 && weaponRange.isFinite())
        require(weaponDamage >= 0.0f && weaponDamage.isFinite())
        require(weaponFuelCost >= 0)
        require(weaponHeatGain >= 0.0 && weaponHeatGain.isFinite())
        require(weaponCooldownMs >= 0L)
        require(effectRadius >= 0.0 && effectRadius.isFinite())
        require(effectDurationTicks >= 0)
        require(effectAmplifier >= 0)
        require(tacticalSlotCount in 0..MAX_VARIABLE_TACTICAL_SLOTS) {
            "tacticalSlotCount must be in 0..$MAX_VARIABLE_TACTICAL_SLOTS"
        }
        require(softwareSlotCount in 0..MAX_VARIABLE_SOFTWARE_SLOTS) {
            "softwareSlotCount must be in 0..$MAX_VARIABLE_SOFTWARE_SLOTS"
        }
        tuningFeeCoins?.let { require(it >= 0L) { "tuningFeeCoins must be non-negative" } }
    }

    fun toSpecJson(): String = GSON.toJson(toSpecJsonObject())

    fun toSpecJsonObject(): JsonObject = JsonObject().apply {
        addProperty("cost_coins", costCoins)
        addProperty("projection_item_id", projectionItemId)
        tintRgb?.let { addProperty("tint_rgb", it) }
        if (fuelDelta != 0) addProperty("fuel_delta", fuelDelta)
        if (heatCapacityDelta != 0.0) addProperty("heat_capacity_delta", heatCapacityDelta)
        if (coolingPerSecMultiplier != 1.0) addProperty("cooling_per_sec_multiplier", coolingPerSecMultiplier)
        if (heatGainMultiplier != 1.0) addProperty("heat_gain_multiplier", heatGainMultiplier)
        if (fuelCostMultiplier != 1.0) addProperty("fuel_cost_multiplier", fuelCostMultiplier)
        if (thrustMultiplier != 1.0) addProperty("thrust_multiplier", thrustMultiplier)
        if (verticalLiftMultiplier != 1.0) addProperty("vertical_lift_multiplier", verticalLiftMultiplier)
        alphaOverride?.let { addProperty("alpha_override", it) }
        betaOverride?.let { addProperty("beta_override", it) }
        maxChargesOverride?.let { addProperty("max_charges_override", it) }
        if (scaleModifier != 1.0) addProperty("scale_modifier", scaleModifier)
        if (ballisticMitigation != 0.0) addProperty("ballistic_mitigation", ballisticMitigation)
        if (explosionMitigation != 0.0) addProperty("explosion_mitigation", explosionMitigation)
        if (recoilReduction != 0.0) addProperty("recoil_reduction", recoilReduction)
        if (weaponRange > 0.0) addProperty("weapon_range", weaponRange)
        if (weaponDamage > 0.0f) addProperty("weapon_damage", weaponDamage)
        if (weaponFuelCost > 0) addProperty("weapon_fuel_cost", weaponFuelCost)
        if (weaponHeatGain > 0.0) addProperty("weapon_heat_gain", weaponHeatGain)
        if (weaponCooldownMs > 0L) addProperty("weapon_cooldown_ms", weaponCooldownMs)
        if (weaponOffensive) addProperty("weapon_offensive", true)
        if (effectRadius > 0.0) addProperty("effect_radius", effectRadius)
        if (effectDurationTicks > 0) addProperty("effect_duration_ticks", effectDurationTicks)
        if (effectAmplifier > 0) addProperty("effect_amplifier", effectAmplifier)
        if (slot == SuitPartSlot.CORE) {
            addProperty("deployment_mode", deploymentMode.name)
            addProperty("mutability_policy", mutabilityPolicy.name)
            add("armor_constraint", armorConstraint.toJsonObject())
            addProperty("tactical_slot_count", tacticalSlotCount)
            addProperty("software_slot_count", softwareSlotCount)
            addProperty("uses_nanoparticles", usesNanoparticles)
            tuningFeeCoins?.let { addProperty("tuning_fee_coins", it) }
        }
    }

    fun toFullJson(): String {
        val obj = JsonObject().apply {
            addProperty("part_id", partId)
            addProperty("revision", revision)
            addProperty("slot_type", slot.name)
            addProperty("display_name", displayName)
            addProperty("summary", summary)
            behaviorKey?.let { addProperty("behavior_key", it) }
            addProperty("detach_policy", detachPolicy.name)
            addProperty("active", active)
            add("spec", toSpecJsonObject())
        }
        return GSON.toJson(obj)
    }

    companion object {
        const val MAX_VARIABLE_TACTICAL_SLOTS: Int = 6
        const val MAX_VARIABLE_SOFTWARE_SLOTS: Int = 4
        private val GSON = GsonBuilder().disableHtmlEscaping().create()

        fun fromDatabaseColumns(
            partId: String,
            revision: Int,
            slotType: String,
            displayName: String,
            summary: String,
            behaviorKey: String?,
            detachPolicy: String,
            specJson: String,
            active: Boolean
        ): SuitPartDefinition {
            val slot = SuitPartSlot.valueOf(slotType.uppercase())
            val detach = PartDetachPolicy.valueOf(detachPolicy.uppercase())
            val spec = JsonParser.parseString(specJson).asJsonObject
            return fromSpecJsonObject(
                partId = partId,
                revision = revision,
                slot = slot,
                displayName = displayName,
                summary = summary,
                behaviorKey = behaviorKey?.takeIf { it.isNotBlank() },
                detachPolicy = detach,
                spec = spec,
                active = active
            )
        }

        fun fromFullJson(json: String): SuitPartDefinition? = runCatching {
            val obj = JsonParser.parseString(json).asJsonObject
            val partId = obj.get("part_id").asString
            val revision = obj.get("revision")?.takeIf { !it.isJsonNull }?.asInt ?: 1
            val slot = SuitPartSlot.valueOf(obj.get("slot_type").asString.uppercase())
            val displayName = obj.get("display_name").asString
            val summary = obj.get("summary")?.takeIf { !it.isJsonNull }?.asString ?: ""
            val behaviorKey = obj.get("behavior_key")?.takeIf { !it.isJsonNull }?.asString?.takeIf { it.isNotBlank() }
            val detach = obj.get("detach_policy")?.takeIf { !it.isJsonNull }?.asString
                ?.let { PartDetachPolicy.valueOf(it.uppercase()) }
                ?: PartDetachPolicy.RECOVERABLE
            val active = obj.get("active")?.takeIf { !it.isJsonNull }?.asBoolean ?: true
            val spec = obj.getAsJsonObject("spec") ?: JsonObject()
            fromSpecJsonObject(partId, revision, slot, displayName, summary, behaviorKey, detach, spec, active)
        }.getOrNull()

        private fun fromSpecJsonObject(
            partId: String,
            revision: Int,
            slot: SuitPartSlot,
            displayName: String,
            summary: String,
            behaviorKey: String?,
            detachPolicy: PartDetachPolicy,
            spec: JsonObject,
            active: Boolean
        ): SuitPartDefinition {
            fun doubleOr(key: String, default: Double): Double =
                spec.get(key)?.takeIf { !it.isJsonNull }?.asDouble ?: default
            fun intOr(key: String, default: Int): Int =
                spec.get(key)?.takeIf { !it.isJsonNull }?.asInt ?: default
            fun longOr(key: String, default: Long): Long =
                spec.get(key)?.takeIf { !it.isJsonNull }?.asLong ?: default
            fun boolOr(key: String, default: Boolean): Boolean =
                spec.get(key)?.takeIf { !it.isJsonNull }?.asBoolean ?: default

            val deploymentMode = spec.get("deployment_mode")?.takeIf { !it.isJsonNull }?.asString
                ?.let { runCatching { SuitDeploymentMode.valueOf(it.uppercase()) }.getOrNull() }
                ?: SuitDeploymentMode.DIRECT_CHEST
            val mutability = spec.get("mutability_policy")?.takeIf { !it.isJsonNull }?.asString
                ?.let { runCatching { SuitMutabilityPolicy.valueOf(it.uppercase()) }.getOrNull() }
                ?: SuitMutabilityPolicy.MUTABLE_AT_ARMORY
            val constraint = ArmorConstraint.fromJsonObject(spec.getAsJsonObject("armor_constraint"))

            return SuitPartDefinition(
                partId = partId,
                revision = revision,
                slot = slot,
                displayName = displayName,
                summary = summary,
                behaviorKey = behaviorKey,
                detachPolicy = detachPolicy,
                active = active,
                costCoins = longOr("cost_coins", 1_000L),
                projectionItemId = spec.get("projection_item_id")?.takeIf { !it.isJsonNull }?.asString
                    ?: slot.defaultProjectionItemId,
                tintRgb = spec.get("tint_rgb")?.takeIf { !it.isJsonNull }?.asInt,
                fuelDelta = intOr("fuel_delta", 0),
                heatCapacityDelta = doubleOr("heat_capacity_delta", 0.0),
                coolingPerSecMultiplier = doubleOr("cooling_per_sec_multiplier", 1.0),
                heatGainMultiplier = doubleOr("heat_gain_multiplier", 1.0),
                fuelCostMultiplier = doubleOr("fuel_cost_multiplier", 1.0),
                thrustMultiplier = doubleOr("thrust_multiplier", 1.0),
                verticalLiftMultiplier = doubleOr("vertical_lift_multiplier", 1.0),
                alphaOverride = spec.get("alpha_override")?.takeIf { !it.isJsonNull }?.asDouble,
                betaOverride = spec.get("beta_override")?.takeIf { !it.isJsonNull }?.asDouble,
                maxChargesOverride = spec.get("max_charges_override")?.takeIf { !it.isJsonNull }?.asInt,
                scaleModifier = doubleOr("scale_modifier", 1.0),
                ballisticMitigation = doubleOr("ballistic_mitigation", 0.0),
                explosionMitigation = doubleOr("explosion_mitigation", 0.0),
                recoilReduction = doubleOr("recoil_reduction", 0.0),
                weaponRange = doubleOr("weapon_range", 0.0),
                weaponDamage = spec.get("weapon_damage")?.takeIf { !it.isJsonNull }?.asFloat ?: 0.0f,
                weaponFuelCost = intOr("weapon_fuel_cost", 0),
                weaponHeatGain = doubleOr("weapon_heat_gain", 0.0),
                weaponCooldownMs = longOr("weapon_cooldown_ms", 0L),
                weaponOffensive = boolOr("weapon_offensive", false),
                effectRadius = doubleOr("effect_radius", 0.0),
                effectDurationTicks = intOr("effect_duration_ticks", 0),
                effectAmplifier = intOr("effect_amplifier", 0),
                deploymentMode = deploymentMode,
                mutabilityPolicy = mutability,
                armorConstraint = constraint,
                tacticalSlotCount = intOr("tactical_slot_count", 2),
                softwareSlotCount = intOr("software_slot_count", 1),
                usesNanoparticles = boolOr("uses_nanoparticles", false),
                tuningFeeCoins = spec.get("tuning_fee_coins")?.takeIf { !it.isJsonNull }?.asLong
            )
        }
    }
}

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
    val tacticalSlotCapacity: Int = 2,
    val softwareSlotCapacity: Int = 1,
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
        require(tacticalSlotCapacity in 0..SuitPartDefinition.MAX_VARIABLE_TACTICAL_SLOTS) {
            "tacticalSlotCapacity out of range: $tacticalSlotCapacity"
        }
        require(softwareSlotCapacity in 0..SuitPartDefinition.MAX_VARIABLE_SOFTWARE_SLOTS) {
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
        require(scaleModifier in 0.5..2.0 && scaleModifier.isFinite()) { "scaleModifier out of range" }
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
        const val MAX_TACTICAL_SLOTS: Int = SuitPartDefinition.MAX_VARIABLE_TACTICAL_SLOTS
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
                ?: maxOf(2, tacticals.size)
            val swCap = obj.get("software_slot_capacity")?.takeIf { !it.isJsonNull }?.asInt
                ?: maxOf(1, softwares.size)

            val bakedParts = mutableMapOf<String, SuitPartDefinition>()
            obj.getAsJsonObject("baked_parts")?.entrySet()?.forEach { (key, value) ->
                SuitPartDefinition.fromFullJson(value.toString())?.let { bakedParts[key] = it }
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

/**
 * Beginner checklist guide preset: NEVER spawns free parts, only guides the player
 * and auto-places matching physical parts already owned in their inventory (`REQ-3A1-006`).
 */
data class SuitArmoryPreset(
    val presetId: String,
    val displayName: String,
    val description: String,
    val corePartId: String,
    val armorPartId: String,
    val propulsionPartId: String,
    val framePartId: String,
    val muzzlePartId: String,
    val tacticalPartIds: List<String>,
    val softwarePartIds: List<String> = emptyList(),
    val projectionItemId: String = "minecraft:netherite_chestplate",
    val tintRgb: Int? = null
) {
    fun requiredFunctionalPartIds(): List<String> = buildList {
        add(armorPartId)
        add(propulsionPartId)
        add(framePartId)
        add(muzzlePartId)
        addAll(tacticalPartIds)
        addAll(softwarePartIds)
    }
}

/**
 * Facade over [SuitPartRegistry] providing well-known default part IDs and beginner checklist presets.
 * All part stats are sourced dynamically from PostgreSQL `suit_part_definitions` via [SuitPartRegistry].
 */
object SuitPartCatalog {
    const val CORE_STANDARD_MK1_ID = "core_standard_mk1"
    const val CORE_MHD_PLASMA_ID = "core_mhd_plasma"
    const val CORE_CRYO_ENDOTHERMIC_ID = "core_cryo_endothermic"
    const val CORE_NANO_MK61_ID = "core_nano_mk61"
    const val CORE_SEALED_PROTOTYPE_ID = "core_sealed_prototype"

    const val ARMOR_SPACED_HULL_ID = "armor_spaced_hull"
    const val ARMOR_ERA_CASSETTE_ID = "armor_era_cassette"
    const val ARMOR_STF_NANOMESH_ID = "armor_stf_nanomesh"

    const val PROP_REAPER_IMPULSE_ID = "prop_reaper_impulse"
    const val PROP_TVC_VECTOR_ID = "prop_tvc_vector"
    const val PROP_PD_RAMJET_ID = "prop_pd_ramjet"

    const val FRAME_STANDARD_ID = "frame_standard"
    const val FRAME_GYRO_DAMPER_ID = "frame_gyro_damper"
    const val FRAME_SERVO_STABILIZER_ID = "frame_servo_stabilizer"

    const val MUZZLE_ETC_RAIL_ID = "muzzle_etc_rail"
    const val MUZZLE_ROTARY_VENTURI_ID = "muzzle_rotary_venturi"
    const val MUZZLE_ACOUSTIC_CAVITATION_ID = "muzzle_acoustic_cavitation"
    const val MUZZLE_NANO_CORROSIVE_ID = "muzzle_nano_corrosive"

    const val TACTICAL_CORROSIVE_SHELL_ID = "tactical_corrosive_shell"
    const val TACTICAL_PHASE_BLINK_ID = "tactical_phase_blink"
    const val TACTICAL_NANO_COATING_ID = "tactical_nano_coating"
    const val TACTICAL_THERMAL_FEEDBACK_ID = "tactical_thermal_feedback"

    const val SOFTWARE_THERMAL_GOVERNOR_ID = "software_thermal_governor"
    const val SOFTWARE_BALLISTIC_COPILOT_ID = "software_ballistic_copilot"

    val PRESET_MOBILITY = SuitArmoryPreset(
        presetId = "mobility",
        displayName = "기동형 인터셉터 슈트",
        description = "STF 나노메쉬 + TVC 가변 노즐 + ETC 레일 포구 + 위상 점멸",
        corePartId = CORE_STANDARD_MK1_ID,
        armorPartId = ARMOR_STF_NANOMESH_ID,
        propulsionPartId = PROP_TVC_VECTOR_ID,
        framePartId = FRAME_SERVO_STABILIZER_ID,
        muzzlePartId = MUZZLE_ETC_RAIL_ID,
        tacticalPartIds = listOf(TACTICAL_PHASE_BLINK_ID, TACTICAL_THERMAL_FEEDBACK_ID),
        softwarePartIds = listOf(SOFTWARE_BALLISTIC_COPILOT_ID),
        projectionItemId = "minecraft:iron_chestplate"
    )

    val PRESET_HEAVY = SuitArmoryPreset(
        presetId = "heavy",
        displayName = "중장갑 돌격 슈트",
        description = "공간 장갑(Scale 1.35) + MHD 플라즈마 코어 + 자이로 댐퍼 + 로터리 포구",
        corePartId = CORE_MHD_PLASMA_ID,
        armorPartId = ARMOR_SPACED_HULL_ID,
        propulsionPartId = PROP_REAPER_IMPULSE_ID,
        framePartId = FRAME_GYRO_DAMPER_ID,
        muzzlePartId = MUZZLE_ROTARY_VENTURI_ID,
        tacticalPartIds = listOf(TACTICAL_NANO_COATING_ID, TACTICAL_CORROSIVE_SHELL_ID),
        softwarePartIds = listOf(SOFTWARE_THERMAL_GOVERNOR_ID),
        projectionItemId = "minecraft:netherite_chestplate"
    )

    val PRESET_SUPPORT = SuitArmoryPreset(
        presetId = "support",
        displayName = "공병·지원형 슈트",
        description = "크라이오 저발열 코어 + ERA 반응장갑 + 나노 용해 스트림 + 응급 코팅",
        corePartId = CORE_CRYO_ENDOTHERMIC_ID,
        armorPartId = ARMOR_ERA_CASSETTE_ID,
        propulsionPartId = PROP_REAPER_IMPULSE_ID,
        framePartId = FRAME_STANDARD_ID,
        muzzlePartId = MUZZLE_NANO_CORROSIVE_ID,
        tacticalPartIds = listOf(TACTICAL_NANO_COATING_ID, TACTICAL_CORROSIVE_SHELL_ID),
        softwarePartIds = listOf(SOFTWARE_THERMAL_GOVERNOR_ID),
        projectionItemId = "minecraft:diamond_chestplate"
    )

    val PRESETS: List<SuitArmoryPreset> = listOf(PRESET_MOBILITY, PRESET_HEAVY, PRESET_SUPPORT)
    private val presetsById: Map<String, SuitArmoryPreset> = PRESETS.associateBy { it.presetId }

    fun allParts(): List<SuitPartDefinition> = SuitPartRegistry.allActiveParts()

    fun partsBySlot(slot: SuitPartSlot): List<SuitPartDefinition> = SuitPartRegistry.activePartsBySlot(slot)

    fun findPart(partId: String): SuitPartDefinition? = SuitPartRegistry.findPart(partId)

    fun findCore(corePartId: String): SuitPartDefinition? = SuitPartRegistry.findCore(corePartId)

    fun findPreset(presetId: String): SuitArmoryPreset? = presetsById[presetId.lowercase()]
}
