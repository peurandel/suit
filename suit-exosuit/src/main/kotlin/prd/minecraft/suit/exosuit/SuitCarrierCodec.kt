package prd.minecraft.suit.exosuit

import net.minecraft.core.component.DataComponents
import net.minecraft.nbt.CompoundTag
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.component.CustomData
import java.util.UUID

/**
 * Self-contained NBT codec for `CUSTOM_DATA["suit"]` on suit carriers (Phase 2.5 + Phase 3A-1).
 *
 * Structure under root `CUSTOM_DATA`:
 * ```
 * suit: {
 *   identity: { suit_uuid, blueprint_id, blueprint_revision, display_name, projection_item_id, [tint_rgb], [trim_pattern], [trim_material] },
 *   baked_spec: { max_fuel, impulse_fuel_cost, impulse_heat_gain, max_heat, passive_cooling_per_sec, max_impulse_charges, charge_regen_ms, alpha, beta, base_thrust_speed, vertical_lift },
 *   runtime_state: { fuel, heat, charges, last_updated_ms, last_charge_regen_ms },
 *   cipher: { [encryption_uuid], encryption_strength, decryption_progress },
 *   destroyed: boolean,
 *   [deployment_mode]: string,
 *   [sealed]: boolean,
 *   [tuning_count]: int,
 *   [loadout_json]: string (full JSON with vintage baked_parts),
 *   [armor_snapshot]: { [head], [chest], [legs], [feet] }
 * }
 * ```
 */
object SuitCarrierCodec {
    const val KEY_SUIT: String = "suit"
    const val KEY_IDENTITY: String = "identity"
    const val KEY_BAKED_SPEC: String = "baked_spec"
    const val KEY_RUNTIME_STATE: String = "runtime_state"
    const val KEY_CIPHER: String = "cipher"
    const val KEY_DESTROYED: String = "destroyed"
    const val KEY_LOADOUT: String = "loadout"
    const val KEY_LOADOUT_JSON: String = "loadout_json"
    const val KEY_ARMOR_SNAPSHOT: String = "armor_snapshot"
    const val KEY_DEPLOYMENT_MODE: String = "deployment_mode"
    const val KEY_SEALED: String = "sealed"
    const val KEY_TUNING_COUNT: String = "tuning_count"
    const val KEY_AUTHORIZED_WEARER_UUID: String = "authorized_wearer_uuid"
    const val KEY_NANO_STATE: String = "nano_state"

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
        suitTag.putBoolean(KEY_DESTROYED, data.destroyed)
        suitTag.putString(KEY_DEPLOYMENT_MODE, data.deploymentMode.name)
        suitTag.putBoolean(KEY_SEALED, data.sealed)
        suitTag.putInt(KEY_TUNING_COUNT, data.tuningCount)
        data.authorizedWearerUuid?.let {
            suitTag.putString(KEY_AUTHORIZED_WEARER_UUID, it.toString())
        }
        data.loadout?.let {
            suitTag.putString(KEY_LOADOUT_JSON, it.toJson())
        }
        data.armorSnapshot?.takeIf { !it.isEmpty }?.let {
            suitTag.put(KEY_ARMOR_SNAPSHOT, it.toCompoundTag())
        }
        data.nanoState?.let { ns ->
            suitTag.put(KEY_NANO_STATE, toNanoCompound(ns))
        }
        return suitTag
    }

    private fun toNanoCompound(ns: SuitNanoparticleState): CompoundTag = CompoundTag().apply {
        putInt("nano", ns.nano)
        putInt("max_nano", ns.maxNano)
        putBoolean("deployed", ns.deployed)
        putInt("dial_head", ns.dial.headCost)
        putInt("dial_chest", ns.dial.chestCost)
        putInt("dial_legs", ns.dial.legsCost)
        putInt("dial_feet", ns.dial.feetCost)
        ns.deployedDial?.let { dd ->
            putInt("deployed_dial_head", dd.headCost)
            putInt("deployed_dial_chest", dd.chestCost)
            putInt("deployed_dial_legs", dd.legsCost)
            putInt("deployed_dial_feet", dd.feetCost)
        }
    }

    fun fromSuitCompound(suitTag: CompoundTag): SuitCarrierData? {
        val idTag = suitTag.getCompound(KEY_IDENTITY).orElse(null) ?: return null
        val suitUuid = idTag.getString("suit_uuid").orElse("")
            .takeIf { it.isNotBlank() }
            ?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            ?: return null

        val blueprintId = idTag.getString("blueprint_id").orElse("").takeIf { it.isNotBlank() } ?: return null
        val blueprintRevision = idTag.getIntOr("blueprint_revision", 0)
        if (blueprintRevision < 1) return null
        val displayName = idTag.getString("display_name").orElse("").takeIf { it.isNotBlank() } ?: return null
        val projectionItemId = idTag.getString("projection_item_id").orElse("").takeIf { it.isNotBlank() } ?: return null
        val tintRgb = if (idTag.contains("tint_rgb")) idTag.getIntOr("tint_rgb", 0) else null
        val trimPattern = idTag.getString("trim_pattern").orElse("").takeIf { it.isNotBlank() }
        val trimMaterial = idTag.getString("trim_material").orElse("").takeIf { it.isNotBlank() }

        val bakedTag = suitTag.getCompound(KEY_BAKED_SPEC).orElse(null) ?: return null
        val bakedSpec = runCatching {
            SuitBakedSpec(
                maxFuel = bakedTag.getIntOr("max_fuel", 0),
                impulseFuelCost = bakedTag.getIntOr("impulse_fuel_cost", 0),
                impulseHeatGain = bakedTag.getDoubleOr("impulse_heat_gain", Double.NaN),
                maxHeat = bakedTag.getDoubleOr("max_heat", Double.NaN),
                passiveCoolingPerSecond = bakedTag.getDoubleOr("passive_cooling_per_sec", Double.NaN),
                maxImpulseCharges = bakedTag.getIntOr("max_impulse_charges", 0),
                chargeRegenMs = bakedTag.getLongOr("charge_regen_ms", 0L),
                alpha = bakedTag.getDoubleOr("alpha", Double.NaN),
                beta = bakedTag.getDoubleOr("beta", Double.NaN),
                baseThrustSpeed = bakedTag.getDoubleOr("base_thrust_speed", Double.NaN),
                verticalLift = bakedTag.getDoubleOr("vertical_lift", Double.NaN)
            )
        }.getOrNull() ?: return null

        val runtimeTag = suitTag.getCompound(KEY_RUNTIME_STATE).orElse(null) ?: return null
        if (!runtimeTag.contains("fuel") || !runtimeTag.contains("heat") || !runtimeTag.contains("charges")) {
            return null
        }
        val rawHeat = runtimeTag.getDoubleOr("heat", 0.0)
        val safeHeat = if (rawHeat.isFinite()) rawHeat.coerceIn(0.0, bakedSpec.maxHeat) else bakedSpec.maxHeat
        val runtimeState = SuitFlightState(
            fuel = runtimeTag.getIntOr("fuel", 0).coerceIn(0, bakedSpec.maxFuel),
            heat = safeHeat,
            charges = runtimeTag.getIntOr("charges", 0).coerceIn(0, bakedSpec.maxImpulseCharges),
            lastUpdatedMs = runtimeTag.getLongOr("last_updated_ms", 0L),
            lastChargeRegenMs = runtimeTag.getLongOr("last_charge_regen_ms", 0L),
            overheated = runtimeTag.getBooleanOr("overheated", false) || !rawHeat.isFinite()
        )

        val cipherTag = suitTag.getCompound(KEY_CIPHER).orElse(null)
        val cipher = parseCipherSlot(cipherTag)

        val destroyed = suitTag.getBooleanOr(KEY_DESTROYED, false)
        val deploymentMode = suitTag.getString(KEY_DEPLOYMENT_MODE).orElse("")
            .takeIf { it.isNotBlank() }
            ?.let { runCatching { SuitDeploymentMode.valueOf(it.uppercase()) }.getOrNull() }
            ?: SuitDeploymentMode.DIRECT_CHEST
        val sealed = suitTag.getBooleanOr(KEY_SEALED, false)
        val tuningCount = suitTag.getIntOr(KEY_TUNING_COUNT, 0).coerceAtLeast(0)
        val authorizedWearerUuid = suitTag.getString(KEY_AUTHORIZED_WEARER_UUID).orElse("")
            .takeIf { it.isNotBlank() }
            ?.let { runCatching { UUID.fromString(it) }.getOrNull() }

        val loadout = suitTag.getString(KEY_LOADOUT_JSON).orElse("")
            .takeIf { it.isNotBlank() }
            ?.let { SuitPartLoadout.fromJson(it) }
            ?: parseLegacyLoadout(suitTag.getCompound(KEY_LOADOUT).orElse(null))
        val armorSnapshot = SuitArmorSnapshot.fromCompoundTag(suitTag.getCompound(KEY_ARMOR_SNAPSHOT).orElse(null))
        val nanoState = suitTag.getCompound(KEY_NANO_STATE).orElse(null)?.let { nt ->
            runCatching {
                val maxNano = nt.getIntOr("max_nano", SuitNanoparticleState.DEFAULT_MAX_NANO)
                    .coerceIn(1, SuitNanoparticleState.MAX_ALLOWED_NANO)
                val nano = nt.getIntOr("nano", maxNano).coerceIn(0, maxNano)
                val clampDial = { v: Int -> v.coerceIn(ArmorDurabilityDial.MIN_PIECE_COST, ArmorDurabilityDial.MAX_PIECE_COST) }
                val deployed = nt.getBooleanOr("deployed", false)
                val dial = ArmorDurabilityDial(
                    headCost = clampDial(nt.getIntOr("dial_head", ArmorDurabilityDial.DEFAULT_PIECE_COST)),
                    chestCost = clampDial(nt.getIntOr("dial_chest", ArmorDurabilityDial.DEFAULT_PIECE_COST)),
                    legsCost = clampDial(nt.getIntOr("dial_legs", ArmorDurabilityDial.DEFAULT_PIECE_COST)),
                    feetCost = clampDial(nt.getIntOr("dial_feet", ArmorDurabilityDial.DEFAULT_PIECE_COST))
                )
                val deployedDial = if (deployed && nt.contains("deployed_dial_head")) {
                    ArmorDurabilityDial(
                        headCost = clampDial(nt.getIntOr("deployed_dial_head", dial.headCost)),
                        chestCost = clampDial(nt.getIntOr("deployed_dial_chest", dial.chestCost)),
                        legsCost = clampDial(nt.getIntOr("deployed_dial_legs", dial.legsCost)),
                        feetCost = clampDial(nt.getIntOr("deployed_dial_feet", dial.feetCost))
                    )
                } else if (deployed) {
                    dial
                } else {
                    null
                }
                SuitNanoparticleState(
                    nano = nano,
                    maxNano = maxNano,
                    dial = dial,
                    deployed = deployed,
                    deployedDial = deployedDial
                )
            }.getOrNull()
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
            cipher = cipher,
            destroyed = destroyed,
            loadout = loadout,
            armorSnapshot = armorSnapshot,
            deploymentMode = deploymentMode,
            sealed = sealed,
            tuningCount = tuningCount,
            authorizedWearerUuid = authorizedWearerUuid,
            nanoState = nanoState
        )
    }

    fun writeToRootTag(rootTag: CompoundTag, data: SuitCarrierData) {
        rootTag.put(KEY_SUIT, toSuitCompound(data))
    }

    fun readFromCustomData(customData: CustomData): SuitCarrierData? =
        readFromRootTag(customData.copyTag())

    fun readFromRootTag(rootTag: CompoundTag): SuitCarrierData? {
        val suitCompound = rootTag.getCompound(KEY_SUIT).orElse(null) ?: return null
        return fromSuitCompound(suitCompound)
    }

    fun readActiveFromRootTag(rootTag: CompoundTag): SuitCarrierData? =
        readFromRootTag(rootTag)?.takeIf { !it.destroyed }

    private inline fun mutateActiveSuitTag(rootTag: CompoundTag, block: (CompoundTag) -> Unit): Boolean {
        val suitCompound = rootTag.getCompound(KEY_SUIT).orElse(null) ?: return false
        if (suitCompound.getBooleanOr(KEY_DESTROYED, false)) return false
        block(suitCompound)
        rootTag.put(KEY_SUIT, suitCompound)
        return true
    }

    fun updateRuntimeStateInRootTag(rootTag: CompoundTag, runtimeState: SuitFlightState): Boolean =
        mutateActiveSuitTag(rootTag) { it.put(KEY_RUNTIME_STATE, toRuntimeCompound(runtimeState)) }

    fun updateCipherInRootTag(rootTag: CompoundTag, cipher: SuitCipherSlot): Boolean =
        mutateActiveSuitTag(rootTag) { it.put(KEY_CIPHER, toCipherCompound(cipher)) }

    fun updateNanoStateInRootTag(rootTag: CompoundTag, nanoState: SuitNanoparticleState): Boolean =
        mutateActiveSuitTag(rootTag) { it.put(KEY_NANO_STATE, toNanoCompound(nanoState)) }

    fun setAuthorizedWearerUuidInRootTag(rootTag: CompoundTag, wearerUuid: UUID?): Boolean {
        val suitCompound = rootTag.getCompound(KEY_SUIT).orElse(null) ?: return false
        if (suitCompound.getBooleanOr(KEY_DESTROYED, false)) return false
        if (wearerUuid != null) {
            suitCompound.putString(KEY_AUTHORIZED_WEARER_UUID, wearerUuid.toString())
        } else {
            suitCompound.remove(KEY_AUTHORIZED_WEARER_UUID)
        }
        rootTag.put(KEY_SUIT, suitCompound)
        return true
    }

    fun refuelInRootTag(
        rootTag: CompoundTag,
        addFuel: Int,
        nowMs: Long = System.currentTimeMillis()
    ): SuitCarrierData? {
        require(addFuel > 0) { "addFuel must be positive" }
        val carrier = readActiveFromRootTag(rootTag) ?: return null
        val advanced = ImpulseThrusterPhysics.advanceState(carrier.runtimeState, nowMs, carrier.bakedSpec)
        val nextFuel = (advanced.fuel.toLong() + addFuel.toLong())
            .coerceAtMost(carrier.bakedSpec.maxFuel.toLong())
            .toInt()
        val updated = carrier.copy(runtimeState = advanced.copy(fuel = nextFuel))
        writeToRootTag(rootTag, updated)
        return updated
    }

    fun markDestroyedInRootTag(rootTag: CompoundTag): Boolean {
        val suitCompound = rootTag.getCompound(KEY_SUIT).orElse(null) ?: return false
        suitCompound.putBoolean(KEY_DESTROYED, true)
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

    fun readActiveFromStack(stack: ItemStack): SuitCarrierData? =
        readFromStack(stack)?.takeIf { !it.destroyed }

    fun readSuitUuid(stack: ItemStack): UUID? =
        readActiveFromStack(stack)?.identity?.suitUuid

    private class LightCustomDataCacheEntry(
        val ref: java.lang.ref.WeakReference<CustomData>,
        val projectionItemId: String?,
        val identity: SuitCarrierIdentity?
    )

    private const val LIGHT_CACHE_MASK: Int = 255 // 256-slot direct-mapped lock-free cache
    private val lightCustomDataCache = java.util.concurrent.atomic.AtomicReferenceArray<LightCustomDataCacheEntry?>(LIGHT_CACHE_MASK + 1)

    private fun readLightCached(customData: CustomData): LightCustomDataCacheEntry {
        val slot = System.identityHashCode(customData) and LIGHT_CACHE_MASK
        val existing = lightCustomDataCache.get(slot)
        if (existing != null && existing.ref.get() === customData) {
            return existing
        }
        val rootTag = customData.copyTag()
        val identity = readIdentityFromRootTag(rootTag)
        val projectionId = identity?.projectionItemId ?: readProjectionItemIdFromRootTag(rootTag)
        val fresh = LightCustomDataCacheEntry(
            ref = java.lang.ref.WeakReference(customData),
            projectionItemId = projectionId,
            identity = identity
        )
        lightCustomDataCache.set(slot, fresh)
        return fresh
    }

    /**
     * Lightweight Polymer hot-path reader (`O-06`, `OPT-01`): reads ONLY `suit.identity.projection_item_id`
     * without parsing `baked_spec`, `runtime_state`, `cipher`, or `loadout_json` (Gson), and caches per
     * immutable `CustomData` reference identity (`===`) to avoid repeated `copyTag()` deep copies.
     */
    fun readProjectionItemIdFromRootTag(rootTag: CompoundTag): String? {
        val suitCompound = rootTag.getCompound(KEY_SUIT).orElse(null) ?: return null
        val idTag = suitCompound.getCompound(KEY_IDENTITY).orElse(null) ?: return null
        return idTag.getString("projection_item_id").orElse("").takeIf { it.isNotBlank() }
    }

    fun readProjectionItemId(stack: ItemStack): String? {
        if (stack.isEmpty) return null
        val customData = stack.get(DataComponents.CUSTOM_DATA) ?: return null
        return readLightCached(customData).projectionItemId
    }

    /**
     * Lightweight Polymer hot-path reader (`O-06`, `OPT-01`): reads ONLY `suit.identity` (name, tint, trim)
     * without parsing `loadout_json` (Gson) or `armor_snapshot`, cached per immutable `CustomData` ref.
     */
    fun readIdentityFromRootTag(rootTag: CompoundTag): SuitCarrierIdentity? {
        val suitCompound = rootTag.getCompound(KEY_SUIT).orElse(null) ?: return null
        val idTag = suitCompound.getCompound(KEY_IDENTITY).orElse(null) ?: return null
        val suitUuid = idTag.getString("suit_uuid").orElse("")
            .takeIf { it.isNotBlank() }
            ?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            ?: return null
        val blueprintId = idTag.getString("blueprint_id").orElse("").takeIf { it.isNotBlank() } ?: return null
        val blueprintRevision = idTag.getIntOr("blueprint_revision", 0)
        if (blueprintRevision < 1) return null
        val displayName = idTag.getString("display_name").orElse("").takeIf { it.isNotBlank() } ?: return null
        val projectionItemId = idTag.getString("projection_item_id").orElse("").takeIf { it.isNotBlank() } ?: return null
        val tintRgb = if (idTag.contains("tint_rgb")) idTag.getIntOr("tint_rgb", 0) else null
        val trimPattern = idTag.getString("trim_pattern").orElse("").takeIf { it.isNotBlank() }
        val trimMaterial = idTag.getString("trim_material").orElse("").takeIf { it.isNotBlank() }
        return SuitCarrierIdentity(
            suitUuid = suitUuid,
            blueprintId = blueprintId,
            blueprintRevision = blueprintRevision,
            displayName = displayName,
            projectionItemId = projectionItemId,
            tintRgb = tintRgb,
            trimPattern = trimPattern,
            trimMaterial = trimMaterial
        )
    }

    fun readIdentity(stack: ItemStack): SuitCarrierIdentity? {
        if (stack.isEmpty) return null
        val customData = stack.get(DataComponents.CUSTOM_DATA) ?: return null
        return readLightCached(customData).identity
    }

    private inline fun updateStackRootTag(stack: ItemStack, crossinline fn: (CompoundTag) -> Boolean): Boolean {
        if (stack.isEmpty) return false
        var updated = false
        CustomData.update(DataComponents.CUSTOM_DATA, stack) { tag ->
            updated = fn(tag)
        }
        return updated
    }

    fun updateRuntimeState(stack: ItemStack, runtimeState: SuitFlightState): Boolean =
        updateStackRootTag(stack) { updateRuntimeStateInRootTag(it, runtimeState) }

    fun updateCipher(stack: ItemStack, cipher: SuitCipherSlot): Boolean =
        updateStackRootTag(stack) { updateCipherInRootTag(it, cipher) }

    fun updateNanoState(stack: ItemStack, nanoState: SuitNanoparticleState): Boolean =
        updateStackRootTag(stack) { updateNanoStateInRootTag(it, nanoState) }

    fun setAuthorizedWearerUuid(stack: ItemStack, wearerUuid: UUID?): Boolean {
        if (stack.isEmpty) return false
        var updated = false
        CustomData.update(DataComponents.CUSTOM_DATA, stack) { tag ->
            updated = setAuthorizedWearerUuidInRootTag(tag, wearerUuid)
        }
        return updated
    }

    fun clearAuthorizedWearerUuid(stack: ItemStack): Boolean =
        setAuthorizedWearerUuid(stack, null)

    fun refuelStack(
        stack: ItemStack,
        addFuel: Int,
        nowMs: Long = System.currentTimeMillis()
    ): SuitCarrierData? {
        require(addFuel > 0) { "addFuel must be positive" }
        if (stack.isEmpty) return null
        var updated: SuitCarrierData? = null
        CustomData.update(DataComponents.CUSTOM_DATA, stack) { tag ->
            updated = refuelInRootTag(tag, addFuel, nowMs)
        }
        return updated
    }

    fun markDestroyed(stack: ItemStack): Boolean {
        if (stack.isEmpty) return false
        var marked = false
        CustomData.update(DataComponents.CUSTOM_DATA, stack) { tag ->
            marked = markDestroyedInRootTag(tag)
        }
        return marked
    }

    private fun parseCipherSlot(cipherTag: CompoundTag?): SuitCipherSlot {
        if (cipherTag == null) return SuitCipherSlot.UNENCRYPTED
        val encUuidRaw = cipherTag.getString("encryption_uuid").orElse("")
        if (encUuidRaw.isBlank()) return SuitCipherSlot.UNENCRYPTED
        val encUuid = runCatching { UUID.fromString(encUuidRaw) }.getOrNull()
            ?: return SuitCipherSlot.UNENCRYPTED
        val strength = cipherTag.getLongOr("encryption_strength", 0L)
        if (strength <= 0L) return SuitCipherSlot.UNENCRYPTED
        val progress = cipherTag.getLongOr("decryption_progress", 0L).coerceIn(0L, strength)
        return SuitCipherSlot(
            encryptionUuid = encUuid,
            encryptionStrength = strength,
            decryptionProgress = progress
        )
    }

    private fun toRuntimeCompound(runtimeState: SuitFlightState): CompoundTag = CompoundTag().apply {
        putInt("fuel", runtimeState.fuel)
        putDouble("heat", runtimeState.heat)
        putInt("charges", runtimeState.charges)
        putLong("last_updated_ms", runtimeState.lastUpdatedMs)
        putLong("last_charge_regen_ms", runtimeState.lastChargeRegenMs)
        putBoolean("overheated", runtimeState.overheated)
    }

    private fun toCipherCompound(cipher: SuitCipherSlot): CompoundTag = CompoundTag().apply {
        cipher.encryptionUuid?.let { putString("encryption_uuid", it.toString()) }
        putLong("encryption_strength", cipher.encryptionStrength)
        putLong("decryption_progress", cipher.decryptionProgress)
    }

    private fun parseLegacyLoadout(loadoutTag: CompoundTag?): SuitPartLoadout? {
        if (loadoutTag == null) return null
        val coreId = loadoutTag.getString("core_part_id").orElse("").takeIf { it.isNotBlank() } ?: return null
        val armorId = loadoutTag.getString("armor_part_id").orElse("").takeIf { it.isNotBlank() } ?: return null
        val propId = loadoutTag.getString("propulsion_part_id").orElse("").takeIf { it.isNotBlank() } ?: return null
        val frameId = loadoutTag.getString("frame_part_id").orElse("").takeIf { it.isNotBlank() } ?: return null
        val muzzleId = loadoutTag.getString("muzzle_part_id").orElse("").takeIf { it.isNotBlank() } ?: return null
        val tacticalRaw = loadoutTag.getString("tactical_part_ids").orElse("")
        val tacticals = tacticalRaw.split(",")
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
            .take(SuitPartLoadout.MAX_TACTICAL_SLOTS)
        return runCatching {
            SuitPartLoadout(
                corePartId = coreId,
                armorPartId = armorId,
                propulsionPartId = propId,
                framePartId = frameId,
                muzzlePartId = muzzleId,
                tacticalPartIds = tacticals,
                tacticalSlotCapacity = maxOf(2, tacticals.size),
                scaleModifier = loadoutTag.getDoubleOr("scale_modifier", 1.0),
                ballisticMitigation = loadoutTag.getDoubleOr("ballistic_mitigation", 0.0),
                explosionMitigation = loadoutTag.getDoubleOr("explosion_mitigation", 0.0),
                recoilReduction = loadoutTag.getDoubleOr("recoil_reduction", 0.0)
            )
        }.getOrNull()
    }
}
