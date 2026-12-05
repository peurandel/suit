package prd.minecraft.suit.exosuit

import net.minecraft.core.HolderLookup
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.item.ItemStack
import kotlin.math.roundToInt

/**
 * Result of deterministic 4-core-part + optional frame-owned MUZZLEs + variable tactical/software
 * + 4-piece armor assembly composition.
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
 * Pure deterministic physics, armor-constraint, hardpoint, and variable-slot composer for Exosuit armory assembly.
 */
object SuitAssemblyComposer {

    /**
     * Composes a suit directly from vintage baked [SuitPartDefinition]s (extracted from physical items)
     * and optional 4-piece real armor stacks (`REQ-3A1-002`, `REQ-3A1-003`, `REQ-3A1-004`).
     *
     * Hotbar parts may be supplied either via [hotbarParts] (explicit `0..7` slot assignment supporting
     * 0..N MUZZLEs including duplicate dual-mounts and TACTICAL actives) or via the legacy [muzzle] +
     * [tacticals] parameters.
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
        hotbarParts: Map<Int, SuitPartDefinition>? = null
    ): ComposedSuitAssembly {
        require(core.slot == SuitPartSlot.CORE) { "Part ${core.partId} has slot ${core.slot}, expected CORE" }
        require(armor.slot == SuitPartSlot.ARMOR) { "Part ${armor.partId} has slot ${armor.slot}, expected ARMOR" }
        require(propulsion.slot == SuitPartSlot.PROPULSION) { "Part ${propulsion.partId} has slot ${propulsion.slot}, expected PROPULSION" }
        require(frame.slot == SuitPartSlot.FRAME) { "Part ${frame.partId} has slot ${frame.slot}, expected FRAME" }

        val effectiveHotbar: Map<Int, SuitPartDefinition> = if (hotbarParts != null) {
            hotbarParts.toSortedMap()
        } else {
            buildMap {
                var idx = 0
                if (muzzle != null) {
                    require(muzzle.slot == SuitPartSlot.MUZZLE) { "Part ${muzzle.partId} has slot ${muzzle.slot}, expected MUZZLE" }
                    put(idx++, muzzle)
                }
                for (tac in tacticals) {
                    require(tac.slot == SuitPartSlot.TACTICAL) { "All tactical parts must have slot TACTICAL" }
                    require(idx < SuitSlotLimits.MAX_HOTBAR_SLOTS) {
                        "Total muzzle + tactical modules cannot exceed ${SuitSlotLimits.MAX_HOTBAR_SLOTS} hotbar slots"
                    }
                    put(idx++, tac)
                }
            }
        }

        require(effectiveHotbar.keys.all { it in 0 until SuitSlotLimits.MAX_HOTBAR_SLOTS }) {
            "Hotbar slot indices must be in 0..${SuitSlotLimits.MAX_HOTBAR_SLOTS - 1}"
        }
        require(effectiveHotbar.values.all { it.slot == SuitPartSlot.MUZZLE || it.slot == SuitPartSlot.TACTICAL }) {
            "Hotbar slots accept only MUZZLE or TACTICAL parts"
        }

        val orderedHotbar = effectiveHotbar.entries.sortedBy { it.key }
        val mountedMuzzles = orderedHotbar.map { it.value }.filter { it.slot == SuitPartSlot.MUZZLE }
        val mountedTacticals = orderedHotbar.map { it.value }.filter { it.slot == SuitPartSlot.TACTICAL }

        require(mountedMuzzles.size <= frame.muzzleSlotCount) {
            "Frame ${frame.partId} allows at most ${frame.muzzleSlotCount} muzzle hardpoints, got ${mountedMuzzles.size}"
        }
        require(mountedTacticals.size <= core.tacticalSlotCount) {
            "Core ${core.partId} allows at most ${core.tacticalSlotCount} tactical modules, got ${mountedTacticals.size}"
        }
        require(mountedTacticals.map { it.partId }.distinct().size == mountedTacticals.size) {
            "Duplicate tactical modules are not allowed"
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

        val allParts = listOf(core, armor, propulsion, frame) + orderedHotbar.map { it.value } + softwares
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
        val loadout = SuitPartLoadout(
            corePartId = core.partId,
            armorPartId = armor.partId,
            propulsionPartId = propulsion.partId,
            framePartId = frame.partId,
            muzzlePartId = mountedMuzzles.firstOrNull()?.partId,
            muzzlePartIds = mountedMuzzles.map { it.partId },
            tacticalPartIds = mountedTacticals.map { it.partId },
            softwarePartIds = softwares.map { it.partId },
            hotbarSlots = orderedHotbar.associate { it.key to it.value.partId },
            muzzleSlotCapacity = frame.muzzleSlotCount,
            tacticalSlotCapacity = core.tacticalSlotCount,
            softwareSlotCapacity = core.softwareSlotCount,
            scaleModifier = scaleModifier,
            ballisticMitigation = ballisticMitigation,
            explosionMitigation = explosionMitigation,
            recoilReduction = recoilReduction,
            bakedParts = bakedPartsMap,
            bakedHotbarParts = effectiveHotbar.toMap()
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
        hotbarPartIds: Map<Int, String>? = null
    ): ComposedSuitAssembly {
        val resolvedHotbar = hotbarPartIds?.mapValues { (_, id) ->
            val part = requireNotNull(SuitPartRegistry.findPart(id)) { "Unknown active partId: $id" }
            require(part.slot == SuitPartSlot.MUZZLE || part.slot == SuitPartSlot.TACTICAL) {
                "Hotbar part $id has slot ${part.slot}, expected MUZZLE or TACTICAL"
            }
            part
        }
        return composeFromDefinitions(
            core = requireSlot(corePartId, SuitPartSlot.CORE),
            armor = requireSlot(armorPartId, SuitPartSlot.ARMOR),
            propulsion = requireSlot(propulsionPartId, SuitPartSlot.PROPULSION),
            frame = requireSlot(framePartId, SuitPartSlot.FRAME),
            muzzle = muzzlePartId?.takeIf { it.isNotBlank() }?.let { requireSlot(it, SuitPartSlot.MUZZLE) },
            tacticals = tacticalPartIds.map { requireSlot(it, SuitPartSlot.TACTICAL) },
            softwares = softwarePartIds.map { requireSlot(it, SuitPartSlot.SOFTWARE) },
            armorPieces = armorPieces,
            lookup = lookup,
            customDisplayName = customDisplayName,
            projectionItemIdOverride = projectionItemIdOverride,
            tintRgb = tintRgb,
            tuningCount = tuningCount,
            hotbarParts = resolvedHotbar
        )
    }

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
