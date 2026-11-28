package prd.minecraft.suit.exosuit

import net.minecraft.core.component.DataComponents
import net.minecraft.nbt.CompoundTag
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.component.CustomData
import java.util.UUID

/**
 * Self-contained NBT codec for `CUSTOM_DATA["suit"]` on suit carriers (Phase 2.5).
 *
 * Structure under root `CUSTOM_DATA`:
 * ```
 * suit: {
 *   identity: { suit_uuid, blueprint_id, blueprint_revision, display_name, projection_item_id, [tint_rgb], [trim_pattern], [trim_material] },
 *   baked_spec: { max_fuel, impulse_fuel_cost, impulse_heat_gain, max_heat, passive_cooling_per_sec, max_impulse_charges, charge_regen_ms, alpha, beta, base_thrust_speed, vertical_lift },
 *   runtime_state: { fuel, heat, charges, last_updated_ms, last_charge_regen_ms },
 *   cipher: { [encryption_uuid], encryption_strength, decryption_progress }
 * }
 * ```
 */
object SuitCarrierCodec {
    const val KEY_SUIT: String = "suit"
    const val KEY_IDENTITY: String = "identity"
    const val KEY_BAKED_SPEC: String = "baked_spec"
    const val KEY_RUNTIME_STATE: String = "runtime_state"
    const val KEY_CIPHER: String = "cipher"

    // Legacy Phase 2 keys kept for graceful fallback reading of pre-2.5 stacks
    private const val LEGACY_SUIT_UUID: String = "suit_uuid"
    private const val LEGACY_SUIT_MODEL: String = "suit_model"

    fun toSuitCompound(data: SuitCarrierData): CompoundTag {
        val suitTag = CompoundTag()

        val idTag = CompoundTag().apply {
            putString("suit_uuid", data.identity.suitUuid.toString())
            putString("blueprint_id", data.identity.blueprintId)
            putInt("blueprint_revision", data.identity.blueprintRevision)
            putString("display_name", data.identity.displayName)
            putString("projection_item_id", data.identity.projectionItemId)
            data.identity.tintRgb?.let { putInt("tint_rgb", it) }
            data.identity.trimPattern?.let { putString("trim_pattern", it) }
            data.identity.trimMaterial?.let { putString("trim_material", it) }
        }
        suitTag.put(KEY_IDENTITY, idTag)

        val bakedTag = CompoundTag().apply {
            putInt("max_fuel", data.bakedSpec.maxFuel)
            putInt("impulse_fuel_cost", data.bakedSpec.impulseFuelCost)
            putDouble("impulse_heat_gain", data.bakedSpec.impulseHeatGain)
            putDouble("max_heat", data.bakedSpec.maxHeat)
            putDouble("passive_cooling_per_sec", data.bakedSpec.passiveCoolingPerSecond)
            putInt("max_impulse_charges", data.bakedSpec.maxImpulseCharges)
            putLong("charge_regen_ms", data.bakedSpec.chargeRegenMs)
            putDouble("alpha", data.bakedSpec.alpha)
            putDouble("beta", data.bakedSpec.beta)
            putDouble("base_thrust_speed", data.bakedSpec.baseThrustSpeed)
            putDouble("vertical_lift", data.bakedSpec.verticalLift)
        }
        suitTag.put(KEY_BAKED_SPEC, bakedTag)

        suitTag.put(KEY_RUNTIME_STATE, toRuntimeCompound(data.runtimeState))
        suitTag.put(KEY_CIPHER, toCipherCompound(data.cipher))
        return suitTag
    }

    fun fromSuitCompound(suitTag: CompoundTag): SuitCarrierData? {
        val idTag = suitTag.getCompound(KEY_IDENTITY).orElse(null) ?: return null
        val suitUuid = idTag.getString("suit_uuid").orElse("")
            .takeIf { it.isNotBlank() }
            ?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            ?: return null

        val blueprintId = idTag.getString("blueprint_id").orElse("standard_mk1").ifBlank { "standard_mk1" }
        val blueprintRevision = idTag.getIntOr("blueprint_revision", 1).coerceAtLeast(1)
        val displayName = idTag.getString("display_name").orElse("표준 슈트 Mk.1").ifBlank { "표준 슈트 Mk.1" }
        val projectionItemId = idTag.getString("projection_item_id")
            .orElse("minecraft:netherite_chestplate")
            .ifBlank { "minecraft:netherite_chestplate" }
        val tintRgb = if (idTag.contains("tint_rgb")) idTag.getIntOr("tint_rgb", 0) else null
        val trimPattern = idTag.getString("trim_pattern").orElse("").takeIf { it.isNotBlank() }
        val trimMaterial = idTag.getString("trim_material").orElse("").takeIf { it.isNotBlank() }

        val bakedTag = suitTag.getCompound(KEY_BAKED_SPEC).orElse(null) ?: return null
        val bakedSpec = SuitBakedSpec(
            maxFuel = bakedTag.getIntOr("max_fuel", 1_000),
            impulseFuelCost = bakedTag.getIntOr("impulse_fuel_cost", 40),
            impulseHeatGain = bakedTag.getDoubleOr("impulse_heat_gain", 18.0),
            maxHeat = bakedTag.getDoubleOr("max_heat", 100.0),
            passiveCoolingPerSecond = bakedTag.getDoubleOr("passive_cooling_per_sec", 8.0),
            maxImpulseCharges = bakedTag.getIntOr("max_impulse_charges", 2),
            chargeRegenMs = bakedTag.getLongOr("charge_regen_ms", 4_000L),
            alpha = bakedTag.getDoubleOr("alpha", 0.3),
            beta = bakedTag.getDoubleOr("beta", 0.5),
            baseThrustSpeed = bakedTag.getDoubleOr("base_thrust_speed", 1.15),
            verticalLift = bakedTag.getDoubleOr("vertical_lift", 0.65)
        )

        val runtimeTag = suitTag.getCompound(KEY_RUNTIME_STATE).orElse(null)
        val runtimeState = if (runtimeTag != null) {
            SuitFlightState(
                fuel = runtimeTag.getIntOr("fuel", bakedSpec.maxFuel).coerceIn(0, bakedSpec.maxFuel),
                heat = runtimeTag.getDoubleOr("heat", 0.0).coerceIn(0.0, bakedSpec.maxHeat),
                charges = runtimeTag.getIntOr("charges", bakedSpec.maxImpulseCharges)
                    .coerceIn(0, bakedSpec.maxImpulseCharges),
                lastUpdatedMs = runtimeTag.getLongOr("last_updated_ms", 0L),
                lastChargeRegenMs = runtimeTag.getLongOr("last_charge_regen_ms", 0L)
            )
        } else {
            SuitFlightState.initial(bakedSpec, 0L)
        }

        val cipherTag = suitTag.getCompound(KEY_CIPHER).orElse(null)
        val cipher = if (cipherTag != null) {
            val encUuid = cipherTag.getString("encryption_uuid").orElse("")
                .takeIf { it.isNotBlank() }
                ?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            if (encUuid == null) {
                SuitCipherSlot.UNENCRYPTED
            } else {
                val strength = cipherTag.getLongOr("encryption_strength", 1L).coerceAtLeast(1L)
                val progress = cipherTag.getLongOr("decryption_progress", 0L).coerceIn(0L, strength)
                SuitCipherSlot(
                    encryptionUuid = encUuid,
                    encryptionStrength = strength,
                    decryptionProgress = progress
                )
            }
        } else {
            SuitCipherSlot.UNENCRYPTED
        }

        return SuitCarrierData(
            identity = SuitCarrierIdentity(
                suitUuid = suitUuid,
                blueprintId = blueprintId,
                blueprintRevision = blueprintRevision,
                displayName = displayName,
                projectionItemId = projectionItemId,
                tintRgb = tintRgb,
                trimPattern = trimPattern,
                trimMaterial = trimMaterial
            ),
            bakedSpec = bakedSpec,
            runtimeState = runtimeState,
            cipher = cipher
        )
    }

    fun writeToRootTag(rootTag: CompoundTag, data: SuitCarrierData) {
        rootTag.put(KEY_SUIT, toSuitCompound(data))
        // Keep top-level suit_uuid for external diagnostic visibility without breaking component matching
        rootTag.putString(LEGACY_SUIT_UUID, data.identity.suitUuid.toString())
    }

    fun readFromRootTag(rootTag: CompoundTag): SuitCarrierData? {
        val suitCompound = rootTag.getCompound(KEY_SUIT).orElse(null)
        if (suitCompound != null) {
            return fromSuitCompound(suitCompound)
        }

        // Graceful fallback for legacy Phase 2 stacks containing only top-level suit_uuid / suit_model.
        val legacyUuid = rootTag.getStringOr(LEGACY_SUIT_UUID, "")
            .takeIf { it.isNotBlank() }
            ?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            ?: return null
        val modelId = rootTag.getStringOr(LEGACY_SUIT_MODEL, "standard_mk1").ifBlank { "standard_mk1" }
        val bp = SuitBlueprintRegistry.resolveOrDefault(modelId)
        return SuitCarrierData(
            identity = SuitCarrierIdentity(
                suitUuid = legacyUuid,
                blueprintId = bp.blueprintId,
                blueprintRevision = bp.revision,
                displayName = bp.displayName,
                projectionItemId = bp.projectionItemId,
                tintRgb = bp.tintRgb,
                trimPattern = bp.trimPattern,
                trimMaterial = bp.trimMaterial
            ),
            bakedSpec = bp.bakedSpec,
            runtimeState = SuitFlightState.initial(bp.bakedSpec, System.currentTimeMillis()),
            cipher = SuitCipherSlot.UNENCRYPTED
        )
    }

    fun updateRuntimeStateInRootTag(rootTag: CompoundTag, runtimeState: SuitFlightState): Boolean {
        val suitCompound = rootTag.getCompound(KEY_SUIT).orElse(null) ?: return false
        suitCompound.put(KEY_RUNTIME_STATE, toRuntimeCompound(runtimeState))
        rootTag.put(KEY_SUIT, suitCompound)
        return true
    }

    fun updateCipherInRootTag(rootTag: CompoundTag, cipher: SuitCipherSlot): Boolean {
        val suitCompound = rootTag.getCompound(KEY_SUIT).orElse(null) ?: return false
        suitCompound.put(KEY_CIPHER, toCipherCompound(cipher))
        rootTag.put(KEY_SUIT, suitCompound)
        return true
    }

    fun writeToStack(stack: ItemStack, data: SuitCarrierData) {
        CustomData.update(DataComponents.CUSTOM_DATA, stack) { tag ->
            writeToRootTag(tag, data)
        }
    }

    fun readFromStack(stack: ItemStack): SuitCarrierData? {
        if (stack.isEmpty) return null
        val customData = stack.get(DataComponents.CUSTOM_DATA) ?: return null
        return readFromRootTag(customData.copyTag())
    }

    fun readSuitUuid(stack: ItemStack): UUID? = readFromStack(stack)?.identity?.suitUuid

    fun updateRuntimeState(stack: ItemStack, runtimeState: SuitFlightState): Boolean {
        if (stack.isEmpty) return false
        var updated = false
        CustomData.update(DataComponents.CUSTOM_DATA, stack) { tag ->
            updated = updateRuntimeStateInRootTag(tag, runtimeState)
        }
        return updated
    }

    fun updateCipher(stack: ItemStack, cipher: SuitCipherSlot): Boolean {
        if (stack.isEmpty) return false
        var updated = false
        CustomData.update(DataComponents.CUSTOM_DATA, stack) { tag ->
            updated = updateCipherInRootTag(tag, cipher)
        }
        return updated
    }

    private fun toRuntimeCompound(runtimeState: SuitFlightState): CompoundTag = CompoundTag().apply {
        putInt("fuel", runtimeState.fuel)
        putDouble("heat", runtimeState.heat)
        putInt("charges", runtimeState.charges)
        putLong("last_updated_ms", runtimeState.lastUpdatedMs)
        putLong("last_charge_regen_ms", runtimeState.lastChargeRegenMs)
    }

    private fun toCipherCompound(cipher: SuitCipherSlot): CompoundTag = CompoundTag().apply {
        cipher.encryptionUuid?.let { putString("encryption_uuid", it.toString()) }
        putLong("encryption_strength", cipher.encryptionStrength)
        putLong("decryption_progress", cipher.decryptionProgress)
    }
}
