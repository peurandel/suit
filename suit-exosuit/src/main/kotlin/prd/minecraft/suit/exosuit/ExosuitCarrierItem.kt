package prd.minecraft.suit.exosuit

import eu.pb4.polymer.core.api.item.PolymerItem
import net.fabricmc.fabric.api.networking.v1.context.PacketContext
import net.minecraft.ChatFormatting
import net.minecraft.core.HolderLookup
import net.minecraft.core.component.DataComponents
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.core.registries.Registries
import net.minecraft.network.chat.Component
import net.minecraft.resources.Identifier
import net.minecraft.resources.ResourceKey
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.InteractionHand
import net.minecraft.world.InteractionResult
import net.minecraft.world.entity.player.Player
import net.minecraft.world.item.Item
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.item.component.DyedItemColor
import net.minecraft.world.item.equipment.trim.ArmorTrim
import net.minecraft.world.level.Level
import java.util.UUID

/**
 * Universal data-driven Polymer exosuit carrier (Phase 2.5).
 *
 * All immutable mint-time specs (`baked_spec`), appearance projection metadata, runtime telemetry,
 * destruction state, and cipher lock state live inside `CUSTOM_DATA["suit"]`, allowing new custom/guild
 * blueprints to be minted and projected to vanilla clients without server restarts or item re-registration.
 */
class ExosuitCarrierItem(properties: Properties) : Item(properties), PolymerItem {

    /**
     * Enforces `INV-CIPHER-KEY` on right-click equip: an encrypted suit carrier cannot be equipped
     * unless the player holds a matching physical `CipherKeyItem` in main inventory or offhand.
     */
    override fun use(level: Level, player: Player, hand: InteractionHand): InteractionResult {
        if (!level.isClientSide && player is ServerPlayer) {
            val stack = player.getItemInHand(hand)
            val carrier = SuitCarrierCodec.readActiveFromStack(stack)
            if (carrier != null && carrier.cipher.isEncrypted) {
                val heldKeys = CipherKeyAuthorization.collectHeldKeyUuids(player)
                if (!canPlayerEquipCarrier(carrier, heldKeys)) {
                    val shortKey = carrier.cipher.encryptionUuid.toString().take(8)
                    player.sendOverlayMessage(
                        Component.literal("[${carrier.identity.displayName}] 암호 잠금: 키 [$shortKey] 없이는 착용할 수 없습니다.")
                            .withStyle(ChatFormatting.RED)
                    )
                    return InteractionResult.FAIL
                }
            }
        }
        return super.use(level, player, hand)
    }

    override fun getPolymerItem(itemStack: ItemStack, context: PacketContext): Item {
        val rawId = SuitCarrierCodec.readProjectionItemId(itemStack)
            ?: return Items.NETHERITE_CHESTPLATE
        val identifier = runCatching { Identifier.parse(rawId) }.getOrNull()
            ?: return Items.NETHERITE_CHESTPLATE
        val resolved = BuiltInRegistries.ITEM.getOptional(identifier).orElse(Items.NETHERITE_CHESTPLATE)
        return if (resolved == Items.AIR) Items.NETHERITE_CHESTPLATE else resolved
    }

    override fun modifyBasePolymerItemStack(
        out: ItemStack,
        stack: ItemStack,
        context: PacketContext,
        lookup: HolderLookup.Provider
    ) {
        val identity = SuitCarrierCodec.readIdentity(stack) ?: return
        out.set(DataComponents.CUSTOM_NAME, Component.literal(identity.displayName).withStyle(ChatFormatting.AQUA))

        identity.tintRgb?.let { rgb ->
            out.set(DataComponents.DYED_COLOR, DyedItemColor(rgb))
        }

        val patternId = identity.trimPattern
        val materialId = identity.trimMaterial
        if (!patternId.isNullOrBlank() && !materialId.isNullOrBlank()) {
            val patternIdentifier = runCatching { Identifier.parse(patternId) }.getOrNull()
            val materialIdentifier = runCatching { Identifier.parse(materialId) }.getOrNull()
            if (patternIdentifier != null && materialIdentifier != null) {
                val patternHolder = lookup.lookup(Registries.TRIM_PATTERN)
                    .flatMap { it.get(ResourceKey.create(Registries.TRIM_PATTERN, patternIdentifier)) }
                    .orElse(null)
                val materialHolder = lookup.lookup(Registries.TRIM_MATERIAL)
                    .flatMap { it.get(ResourceKey.create(Registries.TRIM_MATERIAL, materialIdentifier)) }
                    .orElse(null)
                if (patternHolder != null && materialHolder != null) {
                    out.set(DataComponents.TRIM, ArmorTrim(materialHolder, patternHolder))
                }
            }
        }
    }

    override fun modifyClientTooltip(
        tooltip: MutableList<Component>,
        stack: ItemStack,
        context: PacketContext
    ) {
        val carrier = SuitCarrierCodec.readFromStack(stack)
        if (carrier == null) {
            tooltip.add(Component.literal("모델: 미바인딩 외골격 슈트").withStyle(ChatFormatting.GRAY))
            return
        }

        val shortId = carrier.identity.suitUuid.toString().take(8)
        tooltip.add(
            Component.literal(
                "설계도: ${carrier.identity.blueprintId} (rev.${carrier.identity.blueprintRevision})"
            ).withStyle(ChatFormatting.AQUA)
        )
        tooltip.add(Component.literal("식별자: $shortId").withStyle(ChatFormatting.GRAY))
        if (carrier.destroyed) {
            tooltip.add(Component.literal("상태: 영구 파괴됨 (사용 불가)").withStyle(ChatFormatting.RED))
            return
        }
        tooltip.add(
            Component.literal(
                "연료: ${carrier.runtimeState.fuel}/${carrier.bakedSpec.maxFuel} | 스택: ${carrier.runtimeState.charges}/${carrier.bakedSpec.maxImpulseCharges}"
            ).withStyle(ChatFormatting.DARK_AQUA)
        )
        carrier.loadout?.let { loadout ->
            val armorName = loadout.resolvePart(loadout.armorPartId)?.displayName ?: loadout.armorPartId
            tooltip.add(
                Component.literal("장갑: $armorName (Scale x${String.format("%.2f", loadout.scaleModifier)})")
                    .withStyle(ChatFormatting.AQUA)
            )
            val activeParts = loadout.installedActiveSlotParts()
            val weapons = activeParts.filter { it.second.slot == SuitPartSlot.MUZZLE }
            if (weapons.isEmpty()) {
                tooltip.add(Component.literal("무장: 없음 (비무장 운용 | 한도 0/${loadout.maxWeapons})").withStyle(ChatFormatting.GRAY))
            } else {
                val weaponText = weapons.joinToString(", ") { (idx, def) -> "[${idx + 1}]${def.displayName}" }
                tooltip.add(Component.literal("무장(${weapons.size}/${loadout.maxWeapons}): $weaponText").withStyle(ChatFormatting.RED))
            }
            val tacticals = activeParts.filter { it.second.slot == SuitPartSlot.TACTICAL }
            if (tacticals.isNotEmpty()) {
                val tacNames = tacticals.joinToString(", ") { (idx, def) -> "[${idx + 1}]${def.displayName}" }
                tooltip.add(Component.literal("액티브(${activeParts.size}/${loadout.activeSlotCapacity}): $tacNames").withStyle(ChatFormatting.LIGHT_PURPLE))
            }
            if (loadout.softwarePartIds.isNotEmpty()) {
                val swNames = loadout.softwarePartIds.map { loadout.resolvePart(it)?.displayName ?: it }.joinToString(", ")
                tooltip.add(Component.literal("소프트웨어(${loadout.softwarePartIds.size}/${loadout.softwareSlotCapacity}): $swNames").withStyle(ChatFormatting.BLUE))
            }
            val sealLabel = if (carrier.sealed) "영구 봉인됨" else "무기고 재튜닝 가능 (튜닝 ${carrier.tuningCount}회)"
            tooltip.add(
                Component.literal("전개: ${carrier.deploymentMode.displayName} | $sealLabel")
                    .withStyle(if (carrier.sealed) ChatFormatting.GOLD else ChatFormatting.GRAY)
            )
        }
        if (carrier.cipher.isEncrypted) {
            val keyShort = carrier.cipher.encryptionUuid.toString().take(8)
            tooltip.add(
                Component.literal(
                    "암호 잠금: $keyShort (해독 ${carrier.cipher.decryptionProgress}/${carrier.cipher.encryptionStrength})"
                ).withStyle(ChatFormatting.LIGHT_PURPLE)
            )
        } else {
            tooltip.add(Component.literal("암호 잠금: 없음 (공개 운용)").withStyle(ChatFormatting.GREEN))
        }
        tooltip.add(Component.literal("웅크리기 + F: 전투 모드 토글 | 웅크리기 + 점프: 추진 도약").withStyle(ChatFormatting.YELLOW))
        tooltip.add(Component.literal("경고: 착용 사망 시 코어 영구 파괴 + 갑옷/부품 드롭").withStyle(ChatFormatting.RED))
    }

    companion object {
        fun isActiveSuitStack(stack: ItemStack): Boolean =
            !stack.isEmpty && SuitItems.isCarrierItemType(stack) && SuitCarrierCodec.readActiveFromStack(stack) != null

        /**
         * Pure deterministic gate (`INV-CIPHER-KEY`, C-1): returns false when an active encrypted
         * carrier is equipped without holding a matching physical `CipherKeyItem`.
         */
        fun canPlayerEquipCarrier(carrier: SuitCarrierData?, heldKeyUuids: Set<UUID>): Boolean {
            if (carrier == null || carrier.destroyed) return true
            return CipherKeyAuthorization.canOperateSuit(carrier.cipher, heldKeyUuids)
        }

        fun createCarrierStack(
            suitUuid: UUID,
            blueprint: SuitBlueprint,
            cipher: SuitCipherSlot = SuitCipherSlot.UNENCRYPTED,
            nowMs: Long = System.currentTimeMillis()
        ): ItemStack {
            val stack = ItemStack(SuitItems.carrierItemOrTestFallback(), 1)
            stack.set(
                DataComponents.CUSTOM_NAME,
                Component.literal(blueprint.displayName).withStyle(ChatFormatting.AQUA)
            )
            val data = SuitCarrierData(
                identity = SuitCarrierIdentity(
                    suitUuid = suitUuid,
                    blueprintId = blueprint.blueprintId,
                    blueprintRevision = blueprint.revision,
                    displayName = blueprint.displayName,
                    projectionItemId = blueprint.projectionItemId,
                    tintRgb = blueprint.tintRgb,
                    trimPattern = blueprint.trimPattern,
                    trimMaterial = blueprint.trimMaterial
                ),
                bakedSpec = blueprint.bakedSpec,
                runtimeState = SuitFlightState.initial(blueprint.bakedSpec, nowMs),
                cipher = cipher
            )
            SuitCarrierCodec.writeToStack(stack, data)
            return stack
        }

        fun createAssembledCarrierStack(
            suitUuid: UUID,
            assembly: ComposedSuitAssembly,
            cipher: SuitCipherSlot = SuitCipherSlot.UNENCRYPTED,
            nowMs: Long = System.currentTimeMillis(),
            blueprintRevision: Int = 1,
            trimPattern: String? = null,
            trimMaterial: String? = null,
            runtimeState: SuitFlightState? = null,
            nanoState: SuitNanoparticleState? = null
        ): ItemStack {
            val stack = ItemStack(SuitItems.carrierItemOrTestFallback(), 1)
            stack.set(
                DataComponents.CUSTOM_NAME,
                Component.literal(assembly.displayName).withStyle(ChatFormatting.AQUA)
            )
            val resolvedRuntime = runtimeState?.clampedTo(assembly.bakedSpec)
                ?: SuitFlightState.initial(assembly.bakedSpec, nowMs)
            val resolvedNano = nanoState
                ?: if (assembly.loadout.bakedParts[assembly.loadout.corePartId]?.usesNanoparticles == true) {
                    SuitNanoparticleState()
                } else {
                    null
                }
            val data = SuitCarrierData(
                identity = SuitCarrierIdentity(
                    suitUuid = suitUuid,
                    blueprintId = assembly.modelId,
                    blueprintRevision = blueprintRevision.coerceAtLeast(1),
                    displayName = assembly.displayName,
                    projectionItemId = assembly.projectionItemId,
                    tintRgb = assembly.tintRgb,
                    trimPattern = trimPattern,
                    trimMaterial = trimMaterial
                ),
                bakedSpec = assembly.bakedSpec,
                runtimeState = resolvedRuntime,
                cipher = cipher,
                loadout = assembly.loadout,
                armorSnapshot = assembly.armorSnapshot,
                deploymentMode = assembly.deploymentMode,
                sealed = assembly.sealed,
                tuningCount = assembly.tuningCount,
                nanoState = resolvedNano
            )
            SuitCarrierCodec.writeToStack(stack, data)
            return stack
        }

        /**
         * Pure data reconstruction strictly from persisted PostgreSQL snapshot columns
         * (`baked_spec_json`, `loadout_json`, `armor_snapshot_json`, `deployment_mode`, `sealed`, `tuning_count`)
         * without recalculating from live part catalogs (`INV-SPEC-IMMUTABLE`, `REQ-3A1-007`).
         */
        fun buildCarrierDataFromReservation(
            reservation: SuitDeliveryReservation,
            nowMs: Long = System.currentTimeMillis()
        ): SuitCarrierData {
            val bakedSpec = reservation.bakedSpecJson?.let { SuitBakedSpec.fromJson(it) }
            val loadout = reservation.loadoutJson?.let { SuitPartLoadout.fromJson(it) }
            val armorSnapshot = SuitArmorSnapshot.fromJson(reservation.armorSnapshotJson)

            if (bakedSpec != null && loadout != null) {
                val coreName = loadout.resolvePart(loadout.corePartId)?.displayName?.substringBefore(' ')
                    ?: loadout.corePartId
                val armorPart = loadout.resolvePart(loadout.armorPartId)
                val armorName = armorPart?.displayName?.substringBefore(' ') ?: loadout.armorPartId
                val displayName = reservation.displayName?.takeIf { it.isNotBlank() }
                    ?: "커스텀 슈트 [$coreName·$armorName]"
                val projectionItemId = armorPart?.projectionItemId ?: "minecraft:netherite_chestplate"
                val resolvedNano = if (loadout.resolvePart(loadout.corePartId)?.usesNanoparticles == true) {
                    SuitNanoparticleState()
                } else {
                    null
                }
                return SuitCarrierData(
                    identity = SuitCarrierIdentity(
                        suitUuid = reservation.suitUuid,
                        blueprintId = reservation.modelId,
                        blueprintRevision = reservation.blueprintRevision.coerceAtLeast(1),
                        displayName = displayName,
                        projectionItemId = projectionItemId,
                        tintRgb = armorPart?.tintRgb
                    ),
                    bakedSpec = bakedSpec,
                    runtimeState = SuitFlightState.initial(bakedSpec, nowMs),
                    cipher = SuitCipherSlot.UNENCRYPTED,
                    loadout = loadout,
                    armorSnapshot = armorSnapshot,
                    deploymentMode = reservation.deploymentMode,
                    sealed = reservation.sealed,
                    tuningCount = reservation.tuningCount,
                    nanoState = resolvedNano
                )
            }

            val blueprint = SuitBlueprintRegistry.resolveOrDefault(reservation.modelId)
            val resolvedBakedSpec = bakedSpec ?: blueprint.bakedSpec
            val resolvedDisplayName = reservation.displayName?.takeIf { it.isNotBlank() } ?: blueprint.displayName
            return SuitCarrierData(
                identity = SuitCarrierIdentity(
                    suitUuid = reservation.suitUuid,
                    blueprintId = reservation.modelId.ifBlank { blueprint.blueprintId },
                    blueprintRevision = reservation.blueprintRevision.coerceAtLeast(1),
                    displayName = resolvedDisplayName,
                    projectionItemId = blueprint.projectionItemId,
                    tintRgb = blueprint.tintRgb,
                    trimPattern = blueprint.trimPattern,
                    trimMaterial = blueprint.trimMaterial
                ),
                bakedSpec = resolvedBakedSpec,
                runtimeState = SuitFlightState.initial(resolvedBakedSpec, nowMs),
                cipher = SuitCipherSlot.UNENCRYPTED
            )
        }

        fun createFromReservationSnapshot(
            reservation: SuitDeliveryReservation,
            nowMs: Long = System.currentTimeMillis()
        ): ItemStack {
            val data = buildCarrierDataFromReservation(reservation, nowMs)
            val stack = ItemStack(SuitItems.carrierItemOrTestFallback(), 1)
            stack.set(
                DataComponents.CUSTOM_NAME,
                Component.literal(data.identity.displayName).withStyle(ChatFormatting.AQUA)
            )
            SuitCarrierCodec.writeToStack(stack, data)
            return stack
        }
    }
}
