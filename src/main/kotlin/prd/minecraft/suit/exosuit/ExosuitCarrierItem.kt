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
import net.minecraft.world.item.Item
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.item.component.DyedItemColor
import net.minecraft.world.item.equipment.trim.ArmorTrim
import java.util.UUID

/**
 * Universal data-driven Polymer exosuit carrier (Phase 2.5).
 *
 * All immutable mint-time specs (`baked_spec`), appearance projection metadata, runtime telemetry,
 * destruction state, and cipher lock state live inside `CUSTOM_DATA["suit"]`, allowing new custom/guild
 * blueprints to be minted and projected to vanilla clients without server restarts or item re-registration.
 */
class ExosuitCarrierItem(properties: Properties) : Item(properties), PolymerItem {

    override fun getPolymerItem(itemStack: ItemStack, context: PacketContext): Item {
        val rawId = SuitCarrierCodec.readFromStack(itemStack)?.identity?.projectionItemId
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
        val carrier = SuitCarrierCodec.readFromStack(stack) ?: return
        out.set(DataComponents.CUSTOM_NAME, Component.literal(carrier.identity.displayName).withStyle(ChatFormatting.AQUA))

        carrier.identity.tintRgb?.let { rgb ->
            out.set(DataComponents.DYED_COLOR, DyedItemColor(rgb))
        }

        val patternId = carrier.identity.trimPattern
        val materialId = carrier.identity.trimMaterial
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
        tooltip.add(Component.literal("웅크리기 + 점프 또는 /suit impulse 로 추진 도약").withStyle(ChatFormatting.YELLOW))
        tooltip.add(Component.literal("경고: 착용 사망 시 영구 파괴(Permadeath)").withStyle(ChatFormatting.RED))
    }

    companion object {
        fun isActiveSuitStack(stack: ItemStack): Boolean =
            !stack.isEmpty && stack.item is ExosuitCarrierItem && SuitCarrierCodec.readActiveFromStack(stack) != null

        fun createCarrierStack(
            suitUuid: UUID,
            blueprint: SuitBlueprint,
            cipher: SuitCipherSlot = SuitCipherSlot.UNENCRYPTED,
            nowMs: Long = System.currentTimeMillis()
        ): ItemStack {
            val stack = ItemStack(SuitItems.EXOSUIT_CARRIER, 1)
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
    }
}
