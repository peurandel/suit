package prd.minecraft.suit.exosuit

import net.minecraft.core.HolderLookup
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.item.ItemStack
import kotlin.math.roundToInt

/**
 * Result of deterministic 5-part + variable tactical/software + 4-piece armor assembly composition.
 * Baked immutably into `CUSTOM_DATA["suit"]` and PostgreSQL `suits` snapshot columns (`INV-SPEC-IMMUTABLE`).
 */
data class ComposedSuitAssembly(
    val displayName: String,
    val modelId: String,
    val projectionItemId: String,
    val tintRgb: Int?,
    val bakedSpec: SuitBakedSpec,
    val loadout: SuitPartLoadout,
    val armorSnapshot: SuitArmorSnapshot? = null,
    val deploymentMode: SuitDeploymentMode = SuitDeploymentMode.DIRECT_CHEST,
    val sealed: Boolean = false,
    val tuningCount: Int = 0
)

/**
 * Pure deterministic physics, armor-constraint, and variable-slot composer for Exosuit armory assembly.
 */
object SuitAssemblyComposer {

    /**
     * Composes a suit directly from vintage baked [SuitPartDefinition]s (extracted from physical items)
     * and optional 4-piece real armor stacks (`REQ-3A1-002`, `REQ-3A1-003`, `REQ-3A1-004`).
     */
    fun composeFromDefinitions(
        core: SuitPartDefinition,
        armor: SuitPartDefinition,
        propulsion: SuitPartDefinition,
        frame: SuitPartDefinition,
        muzzle: SuitPartDefinition? = null,
        tacticals: List<SuitPartDefinition> = emptyList(),
        softwares: List<SuitPartDefinition> = emptyList(),
        armorPieces: Map<EquipmentSlot, ItemStack> = emptyMap(),
        armorSnapshotOverride: SuitArmorSnapshot? = null,
        lookup: HolderLookup.Provider? = null,
        customDisplayName: String? = null,
        projectionItemIdOverride: String? = null,
        tintRgb: Int? = null,
        tuningCount: Int = 0,
        activeSlots: Map<Int, SuitPartDefinition>? = null
    ): ComposedSuitAssembly {
        require(core.slot == SuitPartSlot.CORE) { "Part ${core.partId} has slot ${core.slot}, expected CORE" }
        require(armor.slot == SuitPartSlot.ARMOR) { "Part ${armor.partId} has slot ${armor.slot}, expected ARMOR" }
        require(propulsion.slot == SuitPartSlot.PROPULSION) { "Part ${propulsion.partId} has slot ${propulsion.slot}, expected PROPULSION" }
        require(frame.slot == SuitPartSlot.FRAME) { "Part ${frame.partId} has slot ${frame.slot}, expected FRAME" }
        muzzle?.let { require(it.slot == SuitPartSlot.MUZZLE) { "Part ${it.partId} has slot ${it.slot}, expected MUZZLE" } }

        val activeCap = core.effectiveActiveSlotCount()
        val maxWeapons = SuitSlotLimits.computeMaxWeapons(
            frameHardpoints = frame.effectiveWeaponHardpointCount(),
            armorModifier = armor.weaponHardpointModifier,
            activeSlotCapacity = activeCap
        )

        val resolvedActiveSlots: Map<Int, SuitPartDefinition> = if (activeSlots != null) {
            activeSlots
        } else {
            require(tacticals.all { it.slot == SuitPartSlot.TACTICAL }) { "All tactical parts must have slot TACTICAL" }
            require(tacticals.size <= core.tacticalSlotCount) {
                "Core ${core.partId} allows at most ${core.tacticalSlotCount} tactical modules, got ${tacticals.size}"
            }
            require(tacticals.map { it.partId }.distinct().size == tacticals.size) {
                "Duplicate tactical modules are not allowed"
            }
            buildMap {
                var idx = 0
                if (muzzle != null) {
                    put(0, muzzle)
                    idx = 1
                }
                for (tac in tacticals) {
                    put(idx++, tac)
                }
            }
        }

        require(resolvedActiveSlots.keys.all { it in 0 until activeCap }) {
            "Core ${core.partId} supports active hotbar slots 1..$activeCap, got slots ${resolvedActiveSlots.keys.map { it + 1 }}"
        }
        val seenTacticalIds = mutableSetOf<String>()
        var weaponCount = 0
        for ((slotIdx, def) in resolvedActiveSlots.entries.sortedBy { it.key }) {
            when (def.slot) {
                SuitPartSlot.MUZZLE -> weaponCount++
                SuitPartSlot.TACTICAL -> require(seenTacticalIds.add(def.partId)) {
                    "Duplicate tactical modules are not allowed: ${def.partId}"
                }
                else -> throw IllegalArgumentException("Active slot ${slotIdx + 1} rejects ${def.slot} (${def.partId})")
            }
        }
        require(weaponCount <= maxWeapons) {
            "Weapon count ($weaponCount) exceeds frame/armor hardpoint capacity ($maxWeapons)"
        }

        require(softwares.size <= core.softwareSlotCount) {
            "Core ${core.partId} allows at most ${core.softwareSlotCount} software chips, got ${softwares.size}"
        }
        require(softwares.all { it.slot == SuitPartSlot.SOFTWARE }) { "All software parts must have slot SOFTWARE" }
        require(softwares.map { it.partId }.distinct().size == softwares.size) {
            "Duplicate software chips are not allowed"
        }

        // Enforce core-specific physical armor constraints (REQ-3A1-003)
        if (armorPieces.isNotEmpty() || core.armorConstraint.requiredSlots.isNotEmpty()) {
            val validation = ArmorConstraintValidator.validateAll(core.armorConstraint, armorPieces)
            require(validation.valid) { validation.reason ?: "Armor constraint violation" }
        }

        val orderedActiveDefs = resolvedActiveSlots.entries.sortedBy { it.key }.map { it.value }
        val allParts = listOf(core, armor, propulsion, frame) + orderedActiveDefs + softwares
        val base = SuitAssemblyPolicy.BASE_SPEC

        val maxFuel = (base.maxFuel + allParts.sumOf { it.fuelDelta }).coerceAtLeast(SuitAssemblyPolicy.MIN_MAX_FUEL)
        val maxHeat = (base.maxHeat + allParts.sumOf { it.heatCapacityDelta }).coerceAtLeast(SuitAssemblyPolicy.MIN_MAX_HEAT)

        var coolingMult = 1.0
        var heatGainMult = 1.0
        var fuelCostMult = 1.0
        var thrustMult = 1.0
        var liftMult = 1.0
        for (part in allParts) {
            coolingMult *= part.coolingPerSecMultiplier
            heatGainMult *= part.heatGainMultiplier
            fuelCostMult *= part.fuelCostMultiplier
            thrustMult *= part.thrustMultiplier
            liftMult *= part.verticalLiftMultiplier
        }

        val impulseFuelCost = (base.impulseFuelCost * fuelCostMult).roundToInt().coerceAtLeast(SuitAssemblyPolicy.MIN_IMPULSE_FUEL_COST)
        val impulseHeatGain = (base.impulseHeatGain * heatGainMult).coerceAtLeast(SuitAssemblyPolicy.MIN_IMPULSE_HEAT_GAIN)
        val passiveCooling = (base.passiveCoolingPerSecond * coolingMult).coerceAtLeast(SuitAssemblyPolicy.MIN_PASSIVE_COOLING_PER_SEC)
        val baseThrust = (base.baseThrustSpeed * thrustMult).coerceIn(SuitAssemblyPolicy.MIN_BASE_THRUST, SuitAssemblyPolicy.MAX_BASE_THRUST)
        val verticalLift = (base.verticalLift * liftMult).coerceIn(SuitAssemblyPolicy.MIN_VERTICAL_LIFT, SuitAssemblyPolicy.MAX_VERTICAL_LIFT)

        val alpha = propulsion.alphaOverride ?: base.alpha
        val beta = propulsion.betaOverride ?: base.beta
        val maxCharges = propulsion.maxChargesOverride ?: base.maxImpulseCharges

        val bakedSpec = SuitBakedSpec(
            maxFuel = maxFuel,
            impulseFuelCost = impulseFuelCost,
            impulseHeatGain = impulseHeatGain,
            maxHeat = maxHeat,
            passiveCoolingPerSecond = passiveCooling,
            maxImpulseCharges = maxCharges,
            chargeRegenMs = base.chargeRegenMs,
            alpha = alpha,
            beta = beta,
            baseThrustSpeed = baseThrust,
            verticalLift = verticalLift
        )

        val scaleModifier = armor.scaleModifier.coerceIn(SuitAssemblyPolicy.MIN_SCALE_MODIFIER, SuitAssemblyPolicy.MAX_SCALE_MODIFIER)
        val ballisticMitigation = allParts.sumOf { it.ballisticMitigation }.coerceIn(0.0, SuitAssemblyPolicy.MAX_BALLISTIC_MITIGATION)
        val explosionMitigation = allParts.sumOf { it.explosionMitigation }.coerceIn(0.0, SuitAssemblyPolicy.MAX_EXPLOSION_MITIGATION)
        val recoilReduction = allParts.sumOf { it.recoilReduction }.coerceIn(0.0, SuitAssemblyPolicy.MAX_RECOIL_REDUCTION)

        val bakedPartsMap = allParts.associateBy { it.partId }
        val activeSlotIdMap = resolvedActiveSlots.mapValues { it.value.partId }
        val activeSlotBakedMap = resolvedActiveSlots.filter { (_, def) -> bakedPartsMap[def.partId] != def }
        val primaryMuzzleId = resolvedActiveSlots.entries
            .sortedBy { it.key }
            .firstOrNull { it.value.slot == SuitPartSlot.MUZZLE }
            ?.value?.partId
        val derivedTacticalIds = resolvedActiveSlots.entries
            .sortedBy { it.key }
            .filter { it.value.slot == SuitPartSlot.TACTICAL }
            .map { it.value.partId }

        val loadout = SuitPartLoadout(
            corePartId = core.partId,
            armorPartId = armor.partId,
            propulsionPartId = propulsion.partId,
            framePartId = frame.partId,
            muzzlePartId = primaryMuzzleId,
            tacticalPartIds = derivedTacticalIds,
            softwarePartIds = softwares.map { it.partId },
            tacticalSlotCapacity = core.tacticalSlotCount,
            softwareSlotCapacity = core.softwareSlotCount,
            scaleModifier = scaleModifier,
            ballisticMitigation = ballisticMitigation,
            explosionMitigation = explosionMitigation,
            recoilReduction = recoilReduction,
            bakedParts = bakedPartsMap,
            activeSlots = activeSlotIdMap,
            activeSlotCapacity = activeCap,
            maxWeapons = maxWeapons,
            activeSlotBakedParts = activeSlotBakedMap
        )

        val resolvedArmorSnapshot = armorSnapshotOverride
            ?: if (armorPieces.isNotEmpty()) SuitArmorSnapshot.fromStacks(armorPieces, lookup) else null

        val displayName = customDisplayName?.takeIf { it.isNotBlank() }
            ?: "커스텀 슈트 [${core.displayName.substringBefore(' ')}·${armor.displayName.substringBefore(' ')}]"
        val projectionItemId = projectionItemIdOverride?.takeIf { it.isNotBlank() }
            ?: armor.projectionItemId

        return ComposedSuitAssembly(
            displayName = displayName,
            modelId = "assembled_custom",
            projectionItemId = projectionItemId,
            tintRgb = tintRgb,
            bakedSpec = bakedSpec,
            loadout = loadout,
            armorSnapshot = resolvedArmorSnapshot,
            deploymentMode = core.deploymentMode,
            sealed = core.mutabilityPolicy == SuitMutabilityPolicy.SEALED_ON_SHIP,
            tuningCount = tuningCount
        )
    }

    /**
     * Convenience overload resolving part IDs from the live [SuitPartRegistry] snapshot.
     */
    fun compose(
        corePartId: String,
        armorPartId: String,
        propulsionPartId: String,
        framePartId: String,
        muzzlePartId: String? = null,
        tacticalPartIds: List<String> = emptyList(),
        softwarePartIds: List<String> = emptyList(),
        armorPieces: Map<EquipmentSlot, ItemStack> = emptyMap(),
        lookup: HolderLookup.Provider? = null,
        customDisplayName: String? = null,
        projectionItemIdOverride: String? = null,
        tintRgb: Int? = null,
        tuningCount: Int = 0,
        activeSlots: Map<Int, String>? = null
    ): ComposedSuitAssembly = composeFromDefinitions(
        core = requireSlot(corePartId, SuitPartSlot.CORE),
        armor = requireSlot(armorPartId, SuitPartSlot.ARMOR),
        propulsion = requireSlot(propulsionPartId, SuitPartSlot.PROPULSION),
        frame = requireSlot(framePartId, SuitPartSlot.FRAME),
        muzzle = muzzlePartId?.let { requireSlot(it, SuitPartSlot.MUZZLE) },
        tacticals = tacticalPartIds.map { requireSlot(it, SuitPartSlot.TACTICAL) },
        softwares = softwarePartIds.map { requireSlot(it, SuitPartSlot.SOFTWARE) },
        armorPieces = armorPieces,
        lookup = lookup,
        customDisplayName = customDisplayName,
        projectionItemIdOverride = projectionItemIdOverride,
        tintRgb = tintRgb,
        tuningCount = tuningCount,
        activeSlots = activeSlots?.mapValues { (_, pid) ->
            val part = requireNotNull(SuitPartRegistry.findPart(pid)) { "Unknown active partId: $pid" }
            require(part.slot == SuitPartSlot.MUZZLE || part.slot == SuitPartSlot.TACTICAL) {
                "Part $pid has slot ${part.slot}, expected MUZZLE or TACTICAL"
            }
            part
        }
    )

    fun composePreset(preset: SuitArmoryPreset): ComposedSuitAssembly = compose(
        corePartId = preset.corePartId,
        armorPartId = preset.armorPartId,
        propulsionPartId = preset.propulsionPartId,
        framePartId = preset.framePartId,
        muzzlePartId = preset.muzzlePartId,
        tacticalPartIds = preset.tacticalPartIds,
        softwarePartIds = preset.softwarePartIds,
        customDisplayName = preset.displayName,
        projectionItemIdOverride = preset.projectionItemId,
        tintRgb = preset.tintRgb
    ).copy(modelId = "preset_${preset.presetId}")

    private fun requireSlot(partId: String, expectedSlot: SuitPartSlot): SuitPartDefinition {
        val part = requireNotNull(SuitPartRegistry.findPart(partId)) { "Unknown active partId: $partId" }
        require(part.slot == expectedSlot) {
            "Part $partId has slot ${part.slot}, expected $expectedSlot"
        }
        return part
    }
}
