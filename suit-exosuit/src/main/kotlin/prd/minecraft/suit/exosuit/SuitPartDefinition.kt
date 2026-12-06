package prd.minecraft.suit.exosuit

import com.google.gson.GsonBuilder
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
    // Weapon / Tactical / Utility data-driven fields (behavior_key executes logic, DB provides numbers)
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
    val tacticalSlotCount: Int = SuitSlotLimits.DEFAULT_TACTICAL_SLOTS,
    val softwareSlotCount: Int = SuitSlotLimits.DEFAULT_SOFTWARE_SLOTS,
    val usesNanoparticles: Boolean = false,
    val tuningFeeCoins: Long? = null,
    // Role-based capacity attribution (ADR-022): CORE active slots, FRAME weapon hardpoints, ARMOR hardpoint modifier
    val activeSlotCount: Int? = null,
    val weaponHardpointCount: Int? = null,
    val weaponHardpointModifier: Int = 0
) {
    init {
        require(partId.isNotBlank()) { "partId must not be blank" }
        require(revision >= 1) { "revision must be >= 1" }
        require(displayName.isNotBlank()) { "displayName must not be blank" }
        require(costCoins >= 0L) { "costCoins must be non-negative" }
        require(heatCapacityDelta.isFinite()) { "heatCapacityDelta must be finite" }
        require(coolingPerSecMultiplier > 0.0 && coolingPerSecMultiplier.isFinite())
        require(heatGainMultiplier > 0.0 && heatGainMultiplier.isFinite())
        require(fuelCostMultiplier > 0.0 && fuelCostMultiplier.isFinite())
        require(thrustMultiplier > 0.0 && thrustMultiplier.isFinite())
        require(verticalLiftMultiplier > 0.0 && verticalLiftMultiplier.isFinite())
        require(scaleModifier in SuitAssemblyPolicy.MIN_SCALE_MODIFIER..SuitAssemblyPolicy.MAX_SCALE_MODIFIER && scaleModifier.isFinite())
        require(ballisticMitigation in 0.0..0.9 && ballisticMitigation.isFinite())
        require(explosionMitigation in 0.0..0.9 && explosionMitigation.isFinite())
        require(recoilReduction in 0.0..1.0 && recoilReduction.isFinite())
        alphaOverride?.let { require(it in 0.0..1.0 && it.isFinite()) }
        betaOverride?.let { require(it >= 0.0 && it.isFinite()) }
        maxChargesOverride?.let { require(it in 1..6) }
        require(weaponRange in 0.0..128.0 && weaponRange.isFinite()) { "weaponRange must be in 0.0..128.0" }
        require(weaponDamage >= 0.0f && weaponDamage.isFinite())
        require(weaponFuelCost >= 0)
        require(weaponHeatGain >= 0.0 && weaponHeatGain.isFinite())
        require(weaponCooldownMs >= 0L)
        require(effectRadius in 0.0..32.0 && effectRadius.isFinite()) { "effectRadius must be in 0.0..32.0" }
        require(effectDurationTicks >= 0)
        require(effectAmplifier >= 0)
        require(tacticalSlotCount in 0..MAX_VARIABLE_TACTICAL_SLOTS) {
            "tacticalSlotCount must be in 0..$MAX_VARIABLE_TACTICAL_SLOTS"
        }
        require(softwareSlotCount in 0..MAX_VARIABLE_SOFTWARE_SLOTS) {
            "softwareSlotCount must be in 0..$MAX_VARIABLE_SOFTWARE_SLOTS"
        }
        activeSlotCount?.let {
            require(it in 1..SuitSlotLimits.MAX_ACTIVE_SLOTS) {
                "activeSlotCount must be in 1..${SuitSlotLimits.MAX_ACTIVE_SLOTS}"
            }
        }
        weaponHardpointCount?.let {
            require(it in 0..SuitSlotLimits.MAX_WEAPON_HARDPOINTS) {
                "weaponHardpointCount must be in 0..${SuitSlotLimits.MAX_WEAPON_HARDPOINTS}"
            }
        }
        require(weaponHardpointModifier in -SuitSlotLimits.MAX_WEAPON_HARDPOINTS..SuitSlotLimits.MAX_WEAPON_HARDPOINTS) {
            "weaponHardpointModifier must be in -${SuitSlotLimits.MAX_WEAPON_HARDPOINTS}..${SuitSlotLimits.MAX_WEAPON_HARDPOINTS}"
        }
        tuningFeeCoins?.let { require(it >= 0L) { "tuningFeeCoins must be non-negative" } }
    }

    /**
     * Effective unified active hotbar slot count (`1..8`).
     * Legacy cores without explicit `active_slot_count` transparently derive `tacticalSlotCount + 1`
     * (preserving 1 muzzle + N tactical slots for vintage items, `INV-SPEC-IMMUTABLE`).
     */
    fun effectiveActiveSlotCount(): Int =
        (activeSlotCount ?: (tacticalSlotCount + 1)).coerceIn(1, SuitSlotLimits.MAX_ACTIVE_SLOTS)

    /**
     * Effective base weapon hardpoints for a FRAME part (defaults to 1 for vintage frames).
     */
    fun effectiveWeaponHardpointCount(): Int =
        (weaponHardpointCount ?: SuitSlotLimits.DEFAULT_WEAPON_HARDPOINTS).coerceIn(0, SuitSlotLimits.MAX_WEAPON_HARDPOINTS)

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
            activeSlotCount?.let { addProperty("active_slot_count", it) }
            addProperty("software_slot_count", softwareSlotCount)
            addProperty("uses_nanoparticles", usesNanoparticles)
            tuningFeeCoins?.let { addProperty("tuning_fee_coins", it) }
        }
        if (slot == SuitPartSlot.FRAME && weaponHardpointCount != null) {
            addProperty("weapon_hardpoint_count", weaponHardpointCount)
        }
        if (slot == SuitPartSlot.ARMOR && weaponHardpointModifier != 0) {
            addProperty("weapon_hardpoint_modifier", weaponHardpointModifier)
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
        const val MAX_VARIABLE_TACTICAL_SLOTS: Int = SuitSlotLimits.MAX_TACTICAL_SLOTS
        const val MAX_VARIABLE_SOFTWARE_SLOTS: Int = SuitSlotLimits.MAX_SOFTWARE_SLOTS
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
            fromFullJsonObject(JsonParser.parseString(json).asJsonObject)
        }.getOrNull()

        /**
         * Parses a [SuitPartDefinition] directly from an already-parsed [JsonObject] (`O-06`),
         * avoiding intermediate string re-serialization and double Gson parsing inside `SuitPartLoadout.fromJson`.
         */
        fun fromFullJsonObject(obj: JsonObject): SuitPartDefinition? = runCatching {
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
                tacticalSlotCount = intOr("tactical_slot_count", SuitSlotLimits.DEFAULT_TACTICAL_SLOTS),
                softwareSlotCount = intOr("software_slot_count", SuitSlotLimits.DEFAULT_SOFTWARE_SLOTS),
                usesNanoparticles = boolOr("uses_nanoparticles", false),
                tuningFeeCoins = spec.get("tuning_fee_coins")?.takeIf { !it.isJsonNull }?.asLong,
                activeSlotCount = spec.get("active_slot_count")?.takeIf { !it.isJsonNull }?.asInt,
                weaponHardpointCount = spec.get("weapon_hardpoint_count")?.takeIf { !it.isJsonNull }?.asInt,
                weaponHardpointModifier = intOr("weapon_hardpoint_modifier", 0)
            )
        }
    }
}
