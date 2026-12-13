package prd.minecraft.suit.auction

import net.minecraft.core.HolderLookup
import net.minecraft.core.component.DataComponents
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.enchantment.EnchantmentEffectComponents
import net.minecraft.world.item.enchantment.EnchantmentHelper
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.module.CapabilityRegistry
import prd.minecraft.suit.core.module.getCapabilities
import prd.minecraft.suit.core.persistence.AuctionItemInspection
import prd.minecraft.suit.core.persistence.AuctionItemInspectorPort

/**
 * Pure value representation used to unit-test auction anti-spam / anti-exploit eligibility rules
 * without requiring a booted Minecraft server registry (`INV-AUC-003`).
 */
data class AuctionItemCandidate(
    val normalizedItemId: String,
    val count: Int,
    val displayName: String,
    val payloadBytesSize: Int,
    val hasCustomName: Boolean = false,
    val hasCustomLore: Boolean = false,
    val hasEnchantments: Boolean = false,
    val hasStoredEnchantments: Boolean = false,
    val hasVanishingCurse: Boolean = false,
    val hasBindingCurse: Boolean = false,
    val hasArmorTrim: Boolean = false,
    val hasNonEmptyContainer: Boolean = false,
    val hasNonEmptyBundle: Boolean = false,
    val hasBlockEntityData: Boolean = false,
    val hasContainerLoot: Boolean = false,
    val hasSpecialPotion: Boolean = false,
    val isActiveBazaarItem: Boolean = false
) {
    val hasSpecialCustomization: Boolean
        get() = hasCustomName || hasCustomLore || hasEnchantments || hasStoredEnchantments || hasArmorTrim || hasSpecialPotion
}

data class AuctionEligibilityVerdict(
    val allowed: Boolean,
    val rejectReason: String = "",
    val category: AuctionCategory = AuctionCategory.MISC,
    val displayName: String = "",
    val specSummaryJson: String = "{}",
    val suitLoadoutCode: String? = null,
    val cosmeticHintJson: String = "{}"
)

/**
 * Dual-layer Auction eligibility & anti-spam guard (`INV-AUC-003`):
 * - Rejects junk/plain active Bazaar items, encrypted suits, `cipher_key`, `nbt_storage`, non-empty containers,
 *   Vanishing/Binding curses, and payloads > 16 KiB.
 * - Delegates domain inspection (`suit:*`, `SLB1:`, `BPC`) to registered [AuctionItemInspectorPort]s via `:suit-core` SPI.
 */
object AuctionEligibilityGuard {
    val RARE_VANILLA_WHITELIST: Set<String> = setOf(
        "minecraft:nether_star",
        "minecraft:elytra",
        "minecraft:beacon",
        "minecraft:heart_of_the_sea",
        "minecraft:heavy_core",
        "minecraft:trident",
        "minecraft:totem_of_undying",
        "minecraft:enchanted_golden_apple",
        "minecraft:netherite_upgrade_smithing_template",
        "minecraft:dragon_head",
        "minecraft:piglin_head",
        "minecraft:wither_skeleton_skull"
    )

    val BLOCKED_ITEM_IDS: Set<String> = setOf(
        "minecraft:air",
        "suit:cipher_key",
        "suit:nbt_storage"
    )

    private val TOOL_OR_ARMOR_SUFFIXES = listOf(
        "_sword", "_pickaxe", "_axe", "_shovel", "_hoe", "_bow", "_crossbow", "_trident", "_mace",
        "_helmet", "_chestplate", "_leggings", "_boots", "_shield", "_spear"
    )

    fun evaluatePure(
        candidate: AuctionItemCandidate,
        inspectorResult: AuctionItemInspection? = null
    ): AuctionEligibilityVerdict {
        val itemId = normalizeId(candidate.normalizedItemId)
        if (candidate.count <= 0 || itemId == "minecraft:air") {
            return AuctionEligibilityVerdict(false, "빈 아이템은 경매에 등록할 수 없습니다.")
        }
        if (itemId in BLOCKED_ITEM_IDS) {
            return AuctionEligibilityVerdict(
                false,
                when (itemId) {
                    "suit:cipher_key" -> "암호화 키(`suit:cipher_key`)는 보안상 경매에 등록할 수 없습니다."
                    "suit:nbt_storage" -> "컨테이너 스토리지(`suit:nbt_storage`)는 경매에 등록할 수 없습니다."
                    else -> "등록이 금지된 아이템입니다: $itemId"
                }
            )
        }
        if (candidate.payloadBytesSize <= 0 || candidate.payloadBytesSize > AuctionItemCodec.MAX_PAYLOAD_BYTES) {
            return AuctionEligibilityVerdict(
                false,
                "아이템 NBT 페이로드 크기(${candidate.payloadBytesSize}B)가 허용 상한(${AuctionItemCodec.MAX_PAYLOAD_BYTES}B)을 초과합니다."
            )
        }
        if (candidate.hasNonEmptyContainer || candidate.hasNonEmptyBundle || candidate.hasBlockEntityData || candidate.hasContainerLoot) {
            return AuctionEligibilityVerdict(false, "내용물 또는 블록 엔티티 데이터가 포함된 상자·셜커·번들은 경매에 등록할 수 없습니다.")
        }
        if (candidate.hasVanishingCurse || candidate.hasBindingCurse) {
            return AuctionEligibilityVerdict(false, "소실 저주 또는 귀속 저주가 부여된 아이템은 경매에 등록할 수 없습니다.")
        }

        if (inspectorResult != null) {
            if (!inspectorResult.accepted) {
                return AuctionEligibilityVerdict(false, inspectorResult.rejectReason.ifBlank { "모듈 검사에서 경매 등록이 거부되었습니다." })
            }
            return AuctionEligibilityVerdict(
                allowed = true,
                category = AuctionCategory.fromStorage(inspectorResult.category),
                displayName = (inspectorResult.displayName ?: candidate.displayName).take(160),
                specSummaryJson = inspectorResult.specSummaryJson.ifBlank { "{}" },
                suitLoadoutCode = inspectorResult.suitLoadoutCode,
                cosmeticHintJson = inspectorResult.cosmeticHintJson.ifBlank { "{}" }
            )
        }

        val isRareVanilla = itemId in RARE_VANILLA_WHITELIST
        if (candidate.isActiveBazaarItem && !candidate.hasSpecialCustomization && !isRareVanilla) {
            return AuctionEligibilityVerdict(
                false,
                "일반 바자 거래 품목은 경매장이 아닌 `/bazaar` 를 이용해 주세요."
            )
        }
        if (!candidate.hasSpecialCustomization && !isRareVanilla) {
            return AuctionEligibilityVerdict(
                false,
                "무수정 일반 잡템은 경매장에 등록할 수 없습니다. (마법부여·명명·특수/희귀 자산만 허용)"
            )
        }

        val category = inferVanillaCategory(itemId, candidate)
        return AuctionEligibilityVerdict(
            allowed = true,
            category = category,
            displayName = candidate.displayName.ifBlank { itemId }.take(160)
        )
    }

    fun evaluateItemStack(
        stack: ItemStack,
        lookup: HolderLookup.Provider?,
        isActiveBazaarItem: Boolean,
        capabilities: CapabilityRegistry = SuitCoreRuntime.capabilities
    ): Pair<AuctionEligibilityVerdict, ByteArray?> {
        if (stack.isEmpty) {
            return AuctionEligibilityVerdict(false, "손에 아이템을 들고 있어야 합니다.") to null
        }
        val bytes = AuctionItemCodec.encodeStack(stack, lookup)
            ?: return AuctionEligibilityVerdict(false, "아이템 직렬화에 실패했습니다.") to null
        val itemId = BuiltInRegistries.ITEM.getKey(stack.item).toString().lowercase()

        var inspectorResult: AuctionItemInspection? = null
        val inspectors = capabilities.getCapabilities<AuctionItemInspectorPort>()
        for (inspector in inspectors) {
            if (inspector.supportsItemId(itemId, stack)) {
                val res = inspector.inspect(itemId, stack)
                inspectorResult = res
                break
            }
        }

        val container = stack.get(DataComponents.CONTAINER)
        val hasNonEmptyContainer = container != null && container.nonEmptyItems().iterator().hasNext()
        val bundle = stack.get(DataComponents.BUNDLE_CONTENTS)
        val hasNonEmptyBundle = bundle != null && !bundle.isEmpty
        val hasBlockEntity = stack.has(DataComponents.BLOCK_ENTITY_DATA)
        val hasContainerLoot = stack.has(DataComponents.CONTAINER_LOOT)

        val enchants = stack.get(DataComponents.ENCHANTMENTS)
        val storedEnchants = stack.get(DataComponents.STORED_ENCHANTMENTS)
        val hasEnchants = enchants != null && !enchants.isEmpty
        val hasStoredEnchants = storedEnchants != null && !storedEnchants.isEmpty

        val hasVanishing = EnchantmentHelper.has(stack, EnchantmentEffectComponents.PREVENT_EQUIPMENT_DROP) ||
            containsEnchantmentKey(enchants, "vanishing_curse") ||
            containsEnchantmentKey(storedEnchants, "vanishing_curse")
        val hasBinding = EnchantmentHelper.has(stack, EnchantmentEffectComponents.PREVENT_ARMOR_CHANGE) ||
            containsEnchantmentKey(enchants, "binding_curse") ||
            containsEnchantmentKey(storedEnchants, "binding_curse")

        val potion = stack.get(DataComponents.POTION_CONTENTS)
        val hasSpecialPotion = potion != null && !potion.isPotionWithoutCustomEffects

        val lore = stack.get(DataComponents.LORE)
        val hasLore = lore != null && lore.lines().isNotEmpty()

        val candidate = AuctionItemCandidate(
            normalizedItemId = itemId,
            count = stack.count,
            displayName = stack.hoverName.string.ifBlank { itemId },
            payloadBytesSize = bytes.size,
            hasCustomName = stack.has(DataComponents.CUSTOM_NAME),
            hasCustomLore = hasLore,
            hasEnchantments = hasEnchants,
            hasStoredEnchantments = hasStoredEnchants,
            hasVanishingCurse = hasVanishing,
            hasBindingCurse = hasBinding,
            hasArmorTrim = stack.has(DataComponents.TRIM),
            hasNonEmptyContainer = hasNonEmptyContainer,
            hasNonEmptyBundle = hasNonEmptyBundle,
            hasBlockEntityData = hasBlockEntity,
            hasContainerLoot = hasContainerLoot,
            hasSpecialPotion = hasSpecialPotion,
            isActiveBazaarItem = isActiveBazaarItem
        )
        val verdict = evaluatePure(candidate, inspectorResult)
        return verdict to (if (verdict.allowed) bytes else null)
    }

    private fun containsEnchantmentKey(
        enchants: net.minecraft.world.item.enchantment.ItemEnchantments?,
        enchantPath: String
    ): Boolean {
        if (enchants == null || enchants.isEmpty) return false
        return enchants.keySet().any { holder ->
            holder.unwrapKey().orElse(null)?.identifier()?.path == enchantPath
        }
    }

    private fun inferVanillaCategory(itemId: String, candidate: AuctionItemCandidate): AuctionCategory {
        if (itemId == "minecraft:elytra" || itemId == "minecraft:trident" ||
            TOOL_OR_ARMOR_SUFFIXES.any { itemId.endsWith(it) } ||
            candidate.hasEnchantments || candidate.hasStoredEnchantments || candidate.hasArmorTrim
        ) {
            return AuctionCategory.TOOL_ARMOR
        }
        return AuctionCategory.MISC
    }

    private fun normalizeId(raw: String): String {
        val trimmed = raw.trim().lowercase()
        return if (':' in trimmed) trimmed else "minecraft:$trimmed"
    }
}
