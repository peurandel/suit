package prd.minecraft.suit.core.persistence

import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.item.ItemStack
import prd.minecraft.suit.database.DatabaseHandle
import java.time.Instant
import java.util.UUID

/**
 * Aggregated unclaimed asset summary for a single domain rendered by `/claim` (`INV-CLM-001`).
 */
data class UnifiedClaimSummary(
    val domainId: String,
    val displayName: String,
    val availableItemCount: Int,
    val availableCoinAmount: Long,
    val staleDeliveringCount: Int,
    val detailLines: List<String> = emptyList()
) {
    val hasClaimableAssets: Boolean
        get() = availableItemCount > 0 || availableCoinAmount > 0L
}

/**
 * Unified claim inbox SPI implemented by asset-holding modules (`bazaar`, `auction`, `cargo`, `exosuit`)
 * so `/claim` (`UnifiedClaimGui`) never bypasses domain-specific `AVAILABLE -> DELIVERING -> DELIVERED`
 * safety pipelines or auto-reissues stale `DELIVERING` records (`INV-MOD-001`, `INV-CLM-001`, `INV-CNC-005`).
 */
interface UnifiedClaimPort {
    val domainId: String
    val displayName: String
    val order: Int

    suspend fun summarize(handle: DatabaseHandle, playerUuid: UUID): UnifiedClaimSummary

    fun triggerClaim(player: ServerPlayer, onComplete: () -> Unit = {})
}

/**
 * Inspection outcome emitted by feature-module [AuctionItemInspectorPort] implementations (`INV-AUC-003`).
 */
data class AuctionItemInspection(
    val accepted: Boolean,
    val rejectReason: String = "",
    val category: String = "MISC",
    val displayName: String? = null,
    val specSummaryJson: String = "{}",
    val suitLoadoutCode: String? = null,
    val cosmeticHintJson: String = "{}"
)

/**
 * Non-fungible asset inspection SPI registered by `:suit-exosuit`, `:suit-combat`, and future `:suit-construction`
 * so `:suit-economy` can validate and index domain items without reverse module coupling (`INV-MOD-001`).
 */
interface AuctionItemInspectorPort {
    val inspectorId: String

    fun supportsItemId(normalizedItemId: String, stack: ItemStack): Boolean

    fun inspect(normalizedItemId: String, stack: ItemStack): AuctionItemInspection
}

/**
 * Snapshot of an active luxury auction listing promoted into `:suit-mothership` Showroom booths (`INV-SHW-001`).
 */
data class ShowcaseAuctionEntry(
    val listingId: Long,
    val sellerUuid: UUID,
    val title: String,
    val category: String,
    val listingMode: String,
    val currentPrice: Long,
    val binPrice: Long?,
    val bidCount: Int,
    val expiresAt: Instant,
    val specSummaryJson: String,
    val suitLoadoutCode: String?,
    val cosmeticHintJson: String = "{}"
)

/**
 * Cross-module SPI implemented by `:suit-economy` and consumed by `:suit-mothership` Showroom (`INV-MOD-001`, `INV-SHW-001`).
 */
interface AuctionShowcaseProviderPort {
    suspend fun listPromotedSuitListings(handle: DatabaseHandle, limit: Int): List<ShowcaseAuctionEntry>

    suspend fun listTopTrendingSuitLoadouts(handle: DatabaseHandle, limit: Int): List<Pair<String, String>>

    fun openListingDetailGui(player: ServerPlayer, listingId: Long)

    fun openShowroomBrowserGui(player: ServerPlayer)
}

/**
 * Cross-module SPI implemented by `:suit-exosuit` so `:suit-mothership` Track B curated Showroom booths
 * can let players import `SLB1:` loadout blueprints or query referenced Bazaar materials (`INV-MOD-001`).
 */
interface SuitLoadoutImportPort {
    fun importLoadoutToPlayer(player: ServerPlayer, title: String, loadoutCode: String)

    fun resolveReferencedBazaarItems(loadoutCode: String): List<Pair<String, Int>>

    fun describeLoadoutParts(loadoutCode: String): List<Pair<String, Int>> = emptyList()
}

/**
 * Cross-module SPI implemented by `:suit-economy` so `:suit-mothership` Track B booths can sum
 * lowest live Bazaar SELL ask prices for parts referenced by a curated Suit loadout (`INV-MOD-001`).
 */
interface BazaarPartQuotePort {
    suspend fun quoteLowestSellPrices(handle: DatabaseHandle, itemIds: List<String>): Map<String, Long>
}

/**
 * Domain section contributed to `/ops audit <player> [days]` (`ADR-027`).
 */
data class OpsAuditSection(
    val domainId: String,
    val title: String,
    val lines: List<String>
)

/**
 * Read-only audit summary contributor SPI implemented by domain modules (`bazaar/auction`, `storage`, `exosuit`, `social`).
 */
interface OpsAuditContributorPort {
    val domainId: String
    val order: Int

    suspend fun collectPlayerAudit(handle: DatabaseHandle, targetUuid: UUID, since: Instant): OpsAuditSection
}

/**
 * Alert payload emitted by [OpsEconomyAnomalySink] (strictly alert-only, never triggers auto-ban or circuit breakers).
 */
data class EconomyAnomalyAlert(
    val alertKey: String,
    val ruleId: String,
    val severity: String,
    val summary: String,
    val details: String
)

/**
 * Domain anomaly detector SPI implemented by `:suit-economy` so `:suit-ops` does not query Bazaar/Auction tables directly.
 */
interface OpsAnomalyDetectorPort {
    val detectorId: String

    suspend fun detectAnomalies(handle: DatabaseHandle, now: Instant): List<EconomyAnomalyAlert>
}

/**
 * Staff alert delivery sink implemented by `:suit-discord` to forward economy anomaly alerts to Discord Outbox.
 */
interface OpsEconomyAnomalySink {
    suspend fun onAnomaliesDetected(alerts: List<EconomyAnomalyAlert>)
}

/**
 * Cross-module SPI implemented by feature modules (`:suit-exosuit`) to update domain ownership
 * records inside the same PostgreSQL transaction when an auction listing settles (`INV-AUC-001`).
 */
interface AuctionOwnershipTransferPort {
    fun onItemSoldInConnection(
        conn: java.sql.Connection,
        category: String,
        itemId: String,
        specSummaryJson: String,
        sellerUuid: UUID,
        buyerUuid: UUID,
        listingId: Long
    )
}
