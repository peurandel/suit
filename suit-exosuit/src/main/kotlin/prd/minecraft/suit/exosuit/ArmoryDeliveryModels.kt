package prd.minecraft.suit.exosuit

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import net.minecraft.core.HolderLookup
import net.minecraft.world.item.ItemStack
import java.time.Instant
import java.util.UUID

enum class ArmoryDeliveryPackageType(val displayName: String) {
    CORE_PURCHASE("물리 코어 구매"),
    STARTER_CORE_GRANT("기본 코어 수령권"),
    TUNED_OUTPUT("슈트 재튜닝 결과"),
    DETACHED_SALVAGE("탈착 회수 부품"),
    ROLLBACK_ESCROW("무기고 미확정 반환")
}

/**
 * Self-contained serializable item entry stored in PostgreSQL `armory_deliveries.payload_json`.
 * Preserves full vintage specs, cipher slots, and armor SNBTs across disconnects and server restarts
 * (`INV-SPEC-IMMUTABLE`, `INV-PART-CONSERVATION`, `INV-CNC-003`).
 */
sealed class ArmoryDeliveryItemEntry {
    abstract fun label(): String
    abstract fun toItemStack(lookup: HolderLookup.Provider? = null): ItemStack
    abstract fun toJsonObject(): JsonObject

    data class TunedSuitCarrier(
        val suitUuid: UUID,
        val modelId: String,
        val displayName: String,
        val projectionItemId: String,
        val tintRgb: Int?,
        val bakedSpec: SuitBakedSpec,
        val loadout: SuitPartLoadout,
        val armorSnapshot: SuitArmorSnapshot?,
        val deploymentMode: SuitDeploymentMode,
        val sealed: Boolean,
        val tuningCount: Int,
        val cipher: SuitCipherSlot,
        val blueprintRevision: Int = 1,
        val trimPattern: String? = null,
        val trimMaterial: String? = null,
        val runtimeState: SuitFlightState? = null,
        val nanoState: SuitNanoparticleState? = null
    ) : ArmoryDeliveryItemEntry() {
        override fun label(): String = displayName

        fun toCarrierData(nowMs: Long = System.currentTimeMillis()): SuitCarrierData {
            val resolvedRuntime = runtimeState?.clampedTo(bakedSpec)
                ?: SuitFlightState.initial(bakedSpec, nowMs)
            return SuitCarrierData(
                identity = SuitCarrierIdentity(
                    suitUuid = suitUuid,
                    blueprintId = modelId,
                    blueprintRevision = blueprintRevision.coerceAtLeast(1),
                    displayName = displayName,
                    projectionItemId = projectionItemId,
                    tintRgb = tintRgb,
                    trimPattern = trimPattern,
                    trimMaterial = trimMaterial
                ),
                bakedSpec = bakedSpec,
                runtimeState = resolvedRuntime,
                cipher = cipher,
                loadout = loadout,
                armorSnapshot = armorSnapshot,
                deploymentMode = deploymentMode,
                sealed = sealed,
                tuningCount = tuningCount,
                nanoState = nanoState
            )
        }

        override fun toItemStack(lookup: HolderLookup.Provider?): ItemStack {
            val assembly = ComposedSuitAssembly(
                displayName = displayName,
                modelId = modelId,
                projectionItemId = projectionItemId,
                tintRgb = tintRgb,
                bakedSpec = bakedSpec,
                loadout = loadout,
                armorSnapshot = armorSnapshot,
                deploymentMode = deploymentMode,
                sealed = sealed,
                tuningCount = tuningCount
            )
            return ExosuitCarrierItem.createAssembledCarrierStack(
                suitUuid = suitUuid,
                assembly = assembly,
                cipher = cipher,
                blueprintRevision = blueprintRevision,
                trimPattern = trimPattern,
                trimMaterial = trimMaterial,
                runtimeState = runtimeState,
                nanoState = nanoState
            )
        }

        override fun toJsonObject(): JsonObject = JsonObject().apply {
            addProperty("kind", KIND_TUNED_CARRIER)
            addProperty("suit_uuid", suitUuid.toString())
            addProperty("model_id", modelId)
            addProperty("blueprint_revision", blueprintRevision)
            addProperty("display_name", displayName)
            addProperty("projection_item_id", projectionItemId)
            tintRgb?.let { addProperty("tint_rgb", it) }
            trimPattern?.let { addProperty("trim_pattern", it) }
            trimMaterial?.let { addProperty("trim_material", it) }
            add("baked_spec", JsonParser.parseString(bakedSpec.toJson()))
            add("loadout", JsonParser.parseString(loadout.toJson()))
            armorSnapshot?.takeIf { !it.isEmpty }?.let { add("armor_snapshot", JsonParser.parseString(it.toJson())) }
            addProperty("deployment_mode", deploymentMode.name)
            addProperty("sealed", sealed)
            addProperty("tuning_count", tuningCount)
            add("cipher", JsonObject().apply {
                cipher.encryptionUuid?.let { addProperty("encryption_uuid", it.toString()) }
                addProperty("encryption_strength", cipher.encryptionStrength)
                addProperty("decryption_progress", cipher.decryptionProgress)
            })
            runtimeState?.let { rt ->
                add("runtime_state", JsonObject().apply {
                    addProperty("fuel", rt.fuel)
                    addProperty("heat", rt.heat)
                    addProperty("charges", rt.charges)
                    addProperty("last_updated_ms", rt.lastUpdatedMs)
                    addProperty("last_charge_regen_ms", rt.lastChargeRegenMs)
                    addProperty("overheated", rt.overheated)
                })
            }
            nanoState?.let { ns ->
                add("nano_state", JsonObject().apply {
                    addProperty("nano", ns.nano)
                    addProperty("max_nano", ns.maxNano)
                    addProperty("deployed", ns.deployed)
                    addProperty("dial_head", ns.dial.headCost)
                    addProperty("dial_chest", ns.dial.chestCost)
                    addProperty("dial_legs", ns.dial.legsCost)
                    addProperty("dial_feet", ns.dial.feetCost)
                    ns.deployedDial?.let { dd ->
                        addProperty("deployed_dial_head", dd.headCost)
                        addProperty("deployed_dial_chest", dd.chestCost)
                        addProperty("deployed_dial_legs", dd.legsCost)
                        addProperty("deployed_dial_feet", dd.feetCost)
                    }
                })
            }
        }
    }

    data class PhysicalCore(
        val coreUuid: UUID,
        val bakedDefinition: SuitPartDefinition
    ) : ArmoryDeliveryItemEntry() {
        override fun label(): String = bakedDefinition.displayName

        override fun toItemStack(lookup: HolderLookup.Provider?): ItemStack =
            SuitCoreItem.createCoreStack(coreUuid, bakedDefinition)

        override fun toJsonObject(): JsonObject = JsonObject().apply {
            addProperty("kind", KIND_PHYSICAL_CORE)
            addProperty("core_uuid", coreUuid.toString())
            add("definition", JsonParser.parseString(bakedDefinition.toFullJson()))
        }
    }

    data class PhysicalPart(
        val definition: SuitPartDefinition,
        val count: Int = 1
    ) : ArmoryDeliveryItemEntry() {
        init {
            require(count > 0) { "count must be positive" }
        }

        override fun label(): String = "${definition.displayName} x$count"

        override fun toItemStack(lookup: HolderLookup.Provider?): ItemStack =
            SuitPartItem.createPartStack(definition, count)

        override fun toJsonObject(): JsonObject = JsonObject().apply {
            addProperty("kind", KIND_PHYSICAL_PART)
            addProperty("count", count)
            add("definition", JsonParser.parseString(definition.toFullJson()))
        }
    }

    data class RawItemSnbt(
        val snbt: String,
        val itemLabel: String = "실물 갑옷/아이템"
    ) : ArmoryDeliveryItemEntry() {
        override fun label(): String = itemLabel

        override fun toItemStack(lookup: HolderLookup.Provider?): ItemStack =
            SuitArmorSnapshot.decodeStack(snbt, lookup)

        override fun toJsonObject(): JsonObject = JsonObject().apply {
            addProperty("kind", KIND_RAW_SNBT)
            addProperty("snbt", snbt)
            addProperty("label", itemLabel)
        }
    }

    companion object {
        const val KIND_TUNED_CARRIER = "TUNED_CARRIER"
        const val KIND_PHYSICAL_CORE = "PHYSICAL_CORE"
        const val KIND_PHYSICAL_PART = "PHYSICAL_PART"
        const val KIND_RAW_SNBT = "RAW_SNBT"

        fun fromJsonObject(obj: JsonObject): ArmoryDeliveryItemEntry? = runCatching {
            when (obj.get("kind")?.asString) {
                KIND_TUNED_CARRIER -> {
                    val suitUuid = UUID.fromString(obj.get("suit_uuid").asString)
                    val bakedSpec = SuitBakedSpec.fromJson(obj.get("baked_spec").toString()) ?: return null
                    val loadout = SuitPartLoadout.fromJson(obj.get("loadout").toString()) ?: return null
                    val armorSnapshot = obj.get("armor_snapshot")?.takeIf { !it.isJsonNull }
                        ?.let { SuitArmorSnapshot.fromJson(it.toString()) }
                    val mode = obj.get("deployment_mode")?.takeIf { !it.isJsonNull }?.asString
                        ?.let { runCatching { SuitDeploymentMode.valueOf(it.uppercase()) }.getOrNull() }
                        ?: SuitDeploymentMode.DIRECT_CHEST
                    val cipherObj = obj.getAsJsonObject("cipher")
                    val cipher = if (cipherObj != null && cipherObj.has("encryption_uuid") && !cipherObj.get("encryption_uuid").isJsonNull) {
                        val encUuid = UUID.fromString(cipherObj.get("encryption_uuid").asString)
                        val strength = cipherObj.get("encryption_strength").asLong
                        val progress = cipherObj.get("decryption_progress").asLong
                        SuitCipherSlot(encUuid, strength, progress)
                    } else {
                        SuitCipherSlot.UNENCRYPTED
                    }
                    val runtimeObj = obj.get("runtime_state")?.takeIf { it.isJsonObject }?.asJsonObject
                    val runtimeState = runtimeObj?.let { rt ->
                        SuitFlightState(
                            fuel = rt.get("fuel")?.asInt ?: bakedSpec.maxFuel,
                            heat = rt.get("heat")?.asDouble ?: 0.0,
                            charges = rt.get("charges")?.asInt ?: bakedSpec.maxImpulseCharges,
                            lastUpdatedMs = rt.get("last_updated_ms")?.asLong ?: System.currentTimeMillis(),
                            lastChargeRegenMs = rt.get("last_charge_regen_ms")?.asLong ?: System.currentTimeMillis(),
                            overheated = rt.get("overheated")?.takeIf { !it.isJsonNull }?.asBoolean ?: false
                        ).clampedTo(bakedSpec)
                    }
                    val nanoObj = obj.get("nano_state")?.takeIf { it.isJsonObject }?.asJsonObject
                    val nanoState = nanoObj?.let { ns ->
                        val maxNano = (ns.get("max_nano")?.takeIf { !it.isJsonNull }?.asInt ?: SuitNanoparticleState.DEFAULT_MAX_NANO)
                            .coerceIn(1, SuitNanoparticleState.MAX_ALLOWED_NANO)
                        val nano = (ns.get("nano")?.takeIf { !it.isJsonNull }?.asInt ?: maxNano).coerceIn(0, maxNano)
                        val clampDial = { v: Int -> v.coerceIn(ArmorDurabilityDial.MIN_PIECE_COST, ArmorDurabilityDial.MAX_PIECE_COST) }
                        val deployed = ns.get("deployed")?.takeIf { !it.isJsonNull }?.asBoolean ?: false
                        val dial = ArmorDurabilityDial(
                            headCost = clampDial(ns.get("dial_head")?.takeIf { !it.isJsonNull }?.asInt ?: ArmorDurabilityDial.DEFAULT_PIECE_COST),
                            chestCost = clampDial(ns.get("dial_chest")?.takeIf { !it.isJsonNull }?.asInt ?: ArmorDurabilityDial.DEFAULT_PIECE_COST),
                            legsCost = clampDial(ns.get("dial_legs")?.takeIf { !it.isJsonNull }?.asInt ?: ArmorDurabilityDial.DEFAULT_PIECE_COST),
                            feetCost = clampDial(ns.get("dial_feet")?.takeIf { !it.isJsonNull }?.asInt ?: ArmorDurabilityDial.DEFAULT_PIECE_COST)
                        )
                        val deployedDial = if (deployed && ns.has("deployed_dial_head")) {
                            ArmorDurabilityDial(
                                headCost = clampDial(ns.get("deployed_dial_head")?.takeIf { !it.isJsonNull }?.asInt ?: dial.headCost),
                                chestCost = clampDial(ns.get("deployed_dial_chest")?.takeIf { !it.isJsonNull }?.asInt ?: dial.chestCost),
                                legsCost = clampDial(ns.get("deployed_dial_legs")?.takeIf { !it.isJsonNull }?.asInt ?: dial.legsCost),
                                feetCost = clampDial(ns.get("deployed_dial_feet")?.takeIf { !it.isJsonNull }?.asInt ?: dial.feetCost)
                            )
                        } else if (deployed) {
                            dial
                        } else {
                            null
                        }
                        SuitNanoparticleState(nano = nano, maxNano = maxNano, dial = dial, deployed = deployed, deployedDial = deployedDial)
                    }
                    TunedSuitCarrier(
                        suitUuid = suitUuid,
                        modelId = obj.get("model_id").asString,
                        displayName = obj.get("display_name").asString,
                        projectionItemId = obj.get("projection_item_id").asString,
                        tintRgb = obj.get("tint_rgb")?.takeIf { !it.isJsonNull }?.asInt,
                        bakedSpec = bakedSpec,
                        loadout = loadout,
                        armorSnapshot = armorSnapshot,
                        deploymentMode = mode,
                        sealed = obj.get("sealed")?.asBoolean ?: false,
                        tuningCount = obj.get("tuning_count")?.asInt ?: 0,
                        cipher = cipher,
                        blueprintRevision = obj.get("blueprint_revision")?.takeIf { !it.isJsonNull }?.asInt?.coerceAtLeast(1) ?: 1,
                        trimPattern = obj.get("trim_pattern")?.takeIf { !it.isJsonNull }?.asString?.takeIf { it.isNotBlank() },
                        trimMaterial = obj.get("trim_material")?.takeIf { !it.isJsonNull }?.asString?.takeIf { it.isNotBlank() },
                        runtimeState = runtimeState,
                        nanoState = nanoState
                    )
                }

                KIND_PHYSICAL_CORE -> {
                    val coreUuid = UUID.fromString(obj.get("core_uuid").asString)
                    val def = SuitPartDefinition.fromFullJson(obj.get("definition").toString()) ?: return null
                    PhysicalCore(coreUuid, def)
                }

                KIND_PHYSICAL_PART -> {
                    val def = SuitPartDefinition.fromFullJson(obj.get("definition").toString()) ?: return null
                    val count = obj.get("count")?.takeIf { !it.isJsonNull }?.asInt ?: 1
                    PhysicalPart(def, count)
                }

                KIND_RAW_SNBT -> {
                    val snbt = obj.get("snbt").asString
                    val label = obj.get("label")?.takeIf { !it.isJsonNull }?.asString ?: "아이템"
                    RawItemSnbt(snbt, label)
                }

                else -> null
            }
        }.getOrNull()
    }
}

data class ArmoryDeliveryPayload(
    val items: List<ArmoryDeliveryItemEntry>
) {
    fun toJson(): String {
        val root = JsonObject().apply {
            val arr = JsonArray()
            items.forEach { arr.add(it.toJsonObject()) }
            add("items", arr)
        }
        return GSON.toJson(root)
    }

    fun toItemStacks(lookup: HolderLookup.Provider? = null): List<ItemStack> =
        items.map { it.toItemStack(lookup) }.filter { !it.isEmpty }

    companion object {
        private val GSON = GsonBuilder().disableHtmlEscaping().create()

        fun fromJson(json: String?): ArmoryDeliveryPayload? {
            if (json.isNullOrBlank()) return null
            return runCatching {
                val root = JsonParser.parseString(json).asJsonObject
                val arr = root.getAsJsonArray("items") ?: JsonArray()
                val entries = arr.mapNotNull { el ->
                    el.takeIf { it.isJsonObject }?.let { ArmoryDeliveryItemEntry.fromJsonObject(it.asJsonObject) }
                }
                ArmoryDeliveryPayload(entries)
            }.getOrNull()
        }

        fun fromTunePlan(plan: WorkbenchCommitPlan): ArmoryDeliveryPayload {
            val suitUuid = requireNotNull(plan.existingSuitUuid) { "TUNE_EXISTING requires existingSuitUuid" }
            val existingCarrier = requireNotNull(plan.existingCarrier) { "TUNE_EXISTING requires existingCarrier" }
            val entries = buildList<ArmoryDeliveryItemEntry> {
                add(
                    ArmoryDeliveryItemEntry.TunedSuitCarrier(
                        suitUuid = suitUuid,
                        modelId = plan.assembly.modelId,
                        displayName = plan.assembly.displayName,
                        projectionItemId = plan.assembly.projectionItemId,
                        tintRgb = plan.assembly.tintRgb,
                        bakedSpec = plan.assembly.bakedSpec,
                        loadout = plan.assembly.loadout,
                        armorSnapshot = plan.assembly.armorSnapshot,
                        deploymentMode = plan.assembly.deploymentMode,
                        sealed = plan.assembly.sealed,
                        tuningCount = plan.assembly.tuningCount,
                        cipher = existingCarrier.cipher,
                        blueprintRevision = existingCarrier.identity.blueprintRevision,
                        trimPattern = existingCarrier.identity.trimPattern,
                        trimMaterial = existingCarrier.identity.trimMaterial,
                        runtimeState = existingCarrier.runtimeState.clampedTo(plan.assembly.bakedSpec),
                        nanoState = if (plan.assembly.loadout.resolvePart(plan.assembly.loadout.corePartId)?.usesNanoparticles == true) {
                            existingCarrier.nanoState ?: SuitNanoparticleState()
                        } else {
                            null
                        }
                    )
                )
                for (partDef in plan.recoveredPartDefinitions) {
                    add(ArmoryDeliveryItemEntry.PhysicalPart(partDef, 1))
                }
                for ((slot, snbt) in plan.recoveredArmorSnbts) {
                    add(
                        ArmoryDeliveryItemEntry.RawItemSnbt(
                            snbt = snbt,
                            itemLabel = "탈착 갑옷(${ArmorConstraintValidator.slotDisplayName(slot)})"
                        )
                    )
                }
            }
            return ArmoryDeliveryPayload(entries)
        }

        fun fromStacks(stacks: List<ItemStack>, lookup: HolderLookup.Provider? = null): ArmoryDeliveryPayload {
            val entries = buildList<ArmoryDeliveryItemEntry> {
                for (stack in stacks) {
                    if (stack.isEmpty) continue
                    val coreData = SuitCoreItem.readCoreData(stack)
                    if (coreData != null) {
                        add(ArmoryDeliveryItemEntry.PhysicalCore(coreData.coreUuid, coreData.bakedDefinition))
                        continue
                    }
                    val partDef = SuitPartItem.readPartDefinition(stack)
                    if (partDef != null) {
                        add(ArmoryDeliveryItemEntry.PhysicalPart(partDef, stack.count))
                        continue
                    }
                    val carrier = SuitCarrierCodec.readActiveFromStack(stack)
                    if (carrier != null && carrier.loadout != null) {
                        add(
                            ArmoryDeliveryItemEntry.TunedSuitCarrier(
                                suitUuid = carrier.identity.suitUuid,
                                modelId = carrier.identity.blueprintId,
                                displayName = carrier.identity.displayName,
                                projectionItemId = carrier.identity.projectionItemId,
                                tintRgb = carrier.identity.tintRgb,
                                bakedSpec = carrier.bakedSpec,
                                loadout = carrier.loadout,
                                armorSnapshot = carrier.armorSnapshot,
                                deploymentMode = carrier.deploymentMode,
                                sealed = carrier.sealed,
                                tuningCount = carrier.tuningCount,
                                cipher = carrier.cipher,
                                blueprintRevision = carrier.identity.blueprintRevision,
                                trimPattern = carrier.identity.trimPattern,
                                trimMaterial = carrier.identity.trimMaterial,
                                runtimeState = carrier.runtimeState,
                                nanoState = carrier.nanoState
                            )
                        )
                        continue
                    }
                    val snbt = SuitArmorSnapshot.encodeStack(stack, lookup)
                    if (snbt != null) {
                        add(ArmoryDeliveryItemEntry.RawItemSnbt(snbt, stack.hoverName.string))
                    }
                }
            }
            return ArmoryDeliveryPayload(entries)
        }
    }
}

data class ArmoryDeliveryRecord(
    val deliveryId: UUID,
    val idempotencyKey: UUID?,
    val ownerUuid: UUID,
    val suitUuid: UUID?,
    val packageType: ArmoryDeliveryPackageType,
    val payloadJson: String,
    val deliveryStatus: SuitDeliveryStatus,
    val deliveryToken: UUID?,
    val deliveryReservedAt: Instant?,
    val deliveredAt: Instant?,
    val parentDeliveryId: UUID?,
    val createdAt: Instant
) {
    fun decodePayload(): ArmoryDeliveryPayload =
        ArmoryDeliveryPayload.fromJson(payloadJson) ?: ArmoryDeliveryPayload(emptyList())
}

data class ArmoryDeliveryReservation(
    val deliveryId: UUID,
    val ownerUuid: UUID,
    val suitUuid: UUID?,
    val packageType: ArmoryDeliveryPackageType,
    val payload: ArmoryDeliveryPayload,
    val deliveryToken: UUID
)

data class ArmoryDeliveryFinishResult(
    val deliveredCount: Int,
    val remainderDeliveryId: UUID?,
    val releasedToAvailable: Boolean
)

data class AssembledSuitReservation(
    val suit: SuitRecord,
    val reservation: SuitDeliveryReservation
)

data class CorePurchaseReservation(
    val core: SuitCoreRecord,
    val delivery: ArmoryDeliveryReservation
)

sealed class SuitTuneWithDeliveryResult {
    data class Success(
        val updatedSuit: SuitRecord,
        val feePaid: Long,
        val delivery: ArmoryDeliveryReservation
    ) : SuitTuneWithDeliveryResult()

    data object NotFoundOrDestroyed : SuitTuneWithDeliveryResult()
    data object Sealed : SuitTuneWithDeliveryResult()
    data class StaleCarrierVersion(val expectedTuningCount: Int, val actualTuningCount: Int) : SuitTuneWithDeliveryResult()
    data class InsufficientFunds(val required: Long, val currentBalance: Long) : SuitTuneWithDeliveryResult()
}
