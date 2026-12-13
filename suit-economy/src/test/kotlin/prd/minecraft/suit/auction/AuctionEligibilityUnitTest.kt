package prd.minecraft.suit.auction

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import prd.minecraft.suit.core.persistence.AuctionItemInspection

class AuctionEligibilityUnitTest {

    @Test
    fun `rejects plain active bazaar items, junk items, blocked ids, curses, nested containers, and oversized NBT`() {
        // 1. Plain active Bazaar item -> redirect to /bazaar
        val plainDiamond = AuctionEligibilityGuard.evaluatePure(
            AuctionItemCandidate(
                normalizedItemId = "minecraft:diamond",
                count = 16,
                displayName = "다이아몬드",
                payloadBytesSize = 120,
                isActiveBazaarItem = true
            )
        )
        assertFalse(plainDiamond.allowed)
        assertTrue(plainDiamond.rejectReason.contains("/bazaar"))

        // 2. Modified (enchanted / named) item -> allowed even if active Bazaar base item
        val namedEnchantedTool = AuctionEligibilityGuard.evaluatePure(
            AuctionItemCandidate(
                normalizedItemId = "minecraft:netherite_pickaxe",
                count = 1,
                displayName = "마스터 곡괭이",
                payloadBytesSize = 480,
                hasCustomName = true,
                hasEnchantments = true,
                isActiveBazaarItem = false
            )
        )
        assertTrue(namedEnchantedTool.allowed)
        assertEquals(AuctionCategory.TOOL_ARMOR, namedEnchantedTool.category)

        // 3. Unmodified non-bazaar common junk -> rejected
        val cobble = AuctionEligibilityGuard.evaluatePure(
            AuctionItemCandidate(
                normalizedItemId = "minecraft:cobblestone",
                count = 64,
                displayName = "조약돌",
                payloadBytesSize = 90,
                isActiveBazaarItem = false
            )
        )
        assertFalse(cobble.allowed)

        // 4. Rare vanilla whitelist -> allowed
        val netherStar = AuctionEligibilityGuard.evaluatePure(
            AuctionItemCandidate(
                normalizedItemId = "minecraft:nether_star",
                count = 1,
                displayName = "네더의 별",
                payloadBytesSize = 80
            )
        )
        assertTrue(netherStar.allowed)
        assertEquals(AuctionCategory.MISC, netherStar.category)

        // 5. Blocked Suit security/container IDs
        val cipherKey = AuctionEligibilityGuard.evaluatePure(
            AuctionItemCandidate("suit:cipher_key", 1, "암호화 키", 256)
        )
        assertFalse(cipherKey.allowed)
        val nbtStorage = AuctionEligibilityGuard.evaluatePure(
            AuctionItemCandidate("suit:nbt_storage", 1, "스토리지", 256)
        )
        assertFalse(nbtStorage.allowed)

        // 6. Vanishing / Binding curses
        val vanished = AuctionEligibilityGuard.evaluatePure(
            AuctionItemCandidate("minecraft:netherite_sword", 1, "저주 검", 300, hasEnchantments = true, hasVanishingCurse = true)
        )
        assertFalse(vanished.allowed)
        val binding = AuctionEligibilityGuard.evaluatePure(
            AuctionItemCandidate("minecraft:netherite_helmet", 1, "귀속 투구", 300, hasEnchantments = true, hasBindingCurse = true)
        )
        assertFalse(binding.allowed)

        // 7. Non-empty Shulker / Bundle / BlockEntityData
        val filledShulker = AuctionEligibilityGuard.evaluatePure(
            AuctionItemCandidate("minecraft:shulker_box", 1, "가득찬 셜커", 512, hasCustomName = true, hasNonEmptyContainer = true)
        )
        assertFalse(filledShulker.allowed)
        val filledBundle = AuctionEligibilityGuard.evaluatePure(
            AuctionItemCandidate("minecraft:bundle", 1, "번들", 512, hasCustomName = true, hasNonEmptyBundle = true)
        )
        assertFalse(filledBundle.allowed)

        // 8. Oversized payload (> 16 KiB)
        val oversized = AuctionEligibilityGuard.evaluatePure(
            AuctionItemCandidate("minecraft:netherite_sword", 1, "거대 NBT", AuctionItemCodec.MAX_PAYLOAD_BYTES + 1, hasCustomName = true)
        )
        assertFalse(oversized.allowed)

        // 9. Inspector rejection (encrypted suit) vs acceptance (unencrypted suit)
        val encryptedSuit = AuctionEligibilityGuard.evaluatePure(
            AuctionItemCandidate("suit:exosuit_carrier", 1, "암호화 슈트", 1200, hasCustomName = true),
            inspectorResult = AuctionItemInspection(accepted = false, rejectReason = "암호화된 슈트는 경매할 수 없습니다.")
        )
        assertFalse(encryptedSuit.allowed)
        assertTrue(encryptedSuit.rejectReason.contains("암호화"))

        val cleanSuit = AuctionEligibilityGuard.evaluatePure(
            AuctionItemCandidate("suit:exosuit_carrier", 1, "아크 슈트", 1400, hasCustomName = true),
            inspectorResult = AuctionItemInspection(
                accepted = true,
                category = "SUIT",
                displayName = "아크 Mk.IV",
                suitLoadoutCode = "SLB1:test"
            )
        )
        assertTrue(cleanSuit.allowed)
        assertEquals(AuctionCategory.SUIT, cleanSuit.category)
        assertEquals("아크 Mk.IV", cleanSuit.displayName)
        assertEquals("SLB1:test", cleanSuit.suitLoadoutCode)
    }

    @Test
    fun `upfront listing fee and sales tax use CEILING rounding and minimum floor safely`() {
        val cfg = AuctionConfigSnapshot()
        // minListingFee = 100
        assertEquals(100L, cfg.computeListingFee(100L, AuctionDurationBucket.H12))
        // 50,000 * 1.5% (24h) = 750
        assertEquals(750L, cfg.computeListingFee(50_000L, AuctionDurationBucket.H24))
        // 10,001 * 3.0% (72h) = 300.03 -> CEILING = 301
        assertEquals(301L, cfg.computeListingFee(10_001L, AuctionDurationBucket.H72))
        // 101 * 2% sales tax = 2.02 -> CEILING = 3
        assertEquals(3L, cfg.computeSalesTax(101L))
        // 100,000 * 2% = 2,000
        assertEquals(2_000L, cfg.computeSalesTax(100_000L))
    }
}
