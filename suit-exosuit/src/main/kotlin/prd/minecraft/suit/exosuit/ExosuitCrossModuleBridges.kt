package prd.minecraft.suit.exosuit

import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.minecraft.ChatFormatting
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerPlayer
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.module.CapabilityRegistry
import prd.minecraft.suit.core.module.registerCapability
import prd.minecraft.suit.core.persistence.AuctionItemInspectorPort
import prd.minecraft.suit.core.persistence.AuctionOwnershipTransferPort
import prd.minecraft.suit.core.persistence.OpsAuditContributorPort
import prd.minecraft.suit.core.persistence.OpsAuditSection
import prd.minecraft.suit.core.persistence.SuitLoadoutImportPort
import prd.minecraft.suit.core.persistence.UnifiedClaimPort
import prd.minecraft.suit.core.persistence.UnifiedClaimSummary
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.DatabaseManager
import prd.minecraft.suit.exosuit.command.SuitCommand
import prd.minecraft.suit.thread.ServerSessionGuard
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

/**
 * Registers `:suit-exosuit` cross-module capability bridges (`ADR-027`, `INV-MOD-001`, `INV-CLM-001`, `INV-SHW-001`).
 */
internal fun registerExosuitCrossModuleBridges(capabilities: CapabilityRegistry) {
    capabilities.registerCapability<AuctionItemInspectorPort>(ExosuitAuctionInspector())

    capabilities.registerCapability<AuctionOwnershipTransferPort>(object : AuctionOwnershipTransferPort {
        override fun onItemSoldInConnection(
            conn: java.sql.Connection,
            category: String,
            itemId: String,
            specSummaryJson: String,
            sellerUuid: UUID,
            buyerUuid: UUID,
            listingId: Long
        ) {
            if (category != "SUIT" || itemId != "suit:exosuit_carrier") return
            val rawSuitUuid = runCatching {
                JsonParser.parseString(specSummaryJson).asJsonObject.get("suitUuid")?.asString
            }.getOrNull() ?: return
            val suitUuid = runCatching { UUID.fromString(rawSuitUuid) }.getOrNull() ?: return

            val updated = conn.prepareStatement(
                "UPDATE suits SET owner_uuid = ? WHERE suit_uuid = ? AND status = 'ACTIVE'"
            ).use { st ->
                st.setObject(1, buyerUuid)
                st.setObject(2, suitUuid)
                st.executeUpdate()
            }
            if (updated > 0) {
                conn.prepareStatement(
                    "INSERT INTO suit_events (suit_uuid, actor_uuid, event_type, detail) VALUES (?, ?, 'DELIVERED', ?)"
                ).use { st ->
                    st.setObject(1, suitUuid)
                    st.setObject(2, buyerUuid)
                    st.setString(3, "Auction #$listingId ownership transfer ($sellerUuid -> $buyerUuid)")
                    st.executeUpdate()
                }
            }
        }
    })

    capabilities.registerCapability<UnifiedClaimPort>(object : UnifiedClaimPort {
        override val domainId: String = "exosuit"
        override val displayName: String = "슈트 · 무기고 수령함 (/suit claim)"
        override val order: Int = 40

        override suspend fun summarize(handle: DatabaseHandle, playerUuid: UUID): UnifiedClaimSummary {
            val (suitAvail, suitStale, armoryAvail, armoryStale) = handle.readOnlyJdbc { conn ->
                val s = conn.prepareStatement(
                    """
                    SELECT
                        COUNT(*) FILTER (WHERE status = 'ACTIVE' AND delivery_status = 'AVAILABLE') AS avail_cnt,
                        COUNT(*) FILTER (WHERE status = 'ACTIVE' AND delivery_status = 'DELIVERING') AS stale_cnt
                    FROM suits
                    WHERE owner_uuid = ?
                    """.trimIndent()
                ).use { st ->
                    st.setObject(1, playerUuid)
                    st.executeQuery().use { rs ->
                        if (rs.next()) rs.getInt("avail_cnt") to rs.getInt("stale_cnt") else 0 to 0
                    }
                }
                val a = conn.prepareStatement(
                    """
                    SELECT
                        COUNT(*) FILTER (WHERE delivery_status = 'AVAILABLE') AS avail_cnt,
                        COUNT(*) FILTER (WHERE delivery_status = 'DELIVERING') AS stale_cnt
                    FROM armory_deliveries
                    WHERE owner_uuid = ?
                    """.trimIndent()
                ).use { st ->
                    st.setObject(1, playerUuid)
                    st.executeQuery().use { rs ->
                        if (rs.next()) rs.getInt("avail_cnt") to rs.getInt("stale_cnt") else 0 to 0
                    }
                }
                listOf(s.first, s.second, a.first, a.second)
            }
            val detail = if (suitAvail > 0 || armoryAvail > 0) {
                listOf("슈트 ${suitAvail}기, 무기고 물품 ${armoryAvail}건 대기")
            } else {
                emptyList()
            }
            return UnifiedClaimSummary(
                domainId = domainId,
                displayName = displayName,
                availableItemCount = suitAvail + armoryAvail,
                availableCoinAmount = 0L,
                staleDeliveringCount = suitStale + armoryStale,
                detailLines = detail
            )
        }

        override fun triggerClaim(player: ServerPlayer, onComplete: () -> Unit) {
            SuitCommand.triggerClaimAll(player, onComplete)
        }
    })

    capabilities.registerCapability<SuitLoadoutImportPort>(object : SuitLoadoutImportPort {
        override fun importLoadoutToPlayer(player: ServerPlayer, title: String, loadoutCode: String) {
            if (SuitCoreRuntime.isShuttingDown || !ServerSessionGuard.isLivePlayer(player)) return
            val payload = runCatching { SuitLoadoutBlueprintCodec.decode(loadoutCode) }.getOrElse { ex ->
                player.sendSystemMessage(
                    Component.literal("[Suit] 청사진 코드 해석 실패: ${ex.message ?: "잘못된 형식"}")
                        .withStyle(ChatFormatting.RED)
                )
                return
            }
            val handle = DatabaseManager.handleOrNull() ?: run {
                player.sendSystemMessage(
                    Component.literal("[Suit] 데이터베이스가 준비되지 않았습니다.").withStyle(ChatFormatting.RED)
                )
                return
            }
            val cleanName = title.trim().ifBlank { payload.name }
                .take(SuitLoadoutBlueprintPayload.MAX_NAME_LENGTH)
            val playerUuid = player.uuid
            val server = player.level().server

            SuitCoreRuntime.ioScope.launch {
                try {
                    val saved = SuitLoadoutBlueprintService(handle).saveBlueprint(playerUuid, cleanName, payload)
                    ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) { live ->
                        live.sendSystemMessage(
                            Component.literal(
                                "[Suit] 청사진 '${saved.name}' 저장 완료! ID: ${saved.blueprintUuid} (`/suit blueprint import ${saved.blueprintUuid}`)"
                            ).withStyle(ChatFormatting.GREEN)
                        )
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (ex: Exception) {
                    SuitCoreRuntime.logger.warn("Failed to import showroom loadout blueprint for {}", playerUuid, ex)
                    ServerSessionGuard.runOnValidatedPlayer(server, playerUuid, player) { live ->
                        live.sendSystemMessage(
                            Component.literal("[Suit] 청사진 저장 실패: ${ex.message ?: "오류"}")
                                .withStyle(ChatFormatting.RED)
                        )
                    }
                }
            }
        }

        override fun resolveReferencedBazaarItems(loadoutCode: String): List<Pair<String, Int>> = emptyList()

        override fun describeLoadoutParts(loadoutCode: String): List<Pair<String, Int>> {
            val payload = runCatching { SuitLoadoutBlueprintCodec.decode(loadoutCode) }.getOrNull() ?: return emptyList()
            val partIds = buildList {
                payload.corePartId?.let { add(it) }
                payload.armorPartId?.let { add(it) }
                payload.propulsionPartId?.let { add(it) }
                payload.framePartId?.let { add(it) }
                addAll(payload.activeSlots.toSortedMap().values)
                addAll(payload.softwarePartIds)
            }
            val counts = LinkedHashMap<String, Int>()
            for (partId in partIds) {
                val def = SuitPartRegistry.findAnyPartIncludingRetired(partId) ?: continue
                counts[def.displayName] = (counts[def.displayName] ?: 0) + 1
            }
            return counts.entries.map { it.key to it.value }
        }
    })

    capabilities.registerCapability<OpsAuditContributorPort>(object : OpsAuditContributorPort {
        override val domainId: String = "exosuit"
        override val order: Int = 30

        override suspend fun collectPlayerAudit(handle: DatabaseHandle, targetUuid: UUID, since: Instant): OpsAuditSection {
            val lines = handle.readOnlyJdbc { conn ->
                val out = ArrayList<String>()
                conn.prepareStatement(
                    """
                    SELECT
                        COUNT(*) FILTER (WHERE status = 'ACTIVE') AS active_cnt,
                        COUNT(*) FILTER (WHERE status = 'DESTROYED') AS destroyed_cnt,
                        COUNT(*) FILTER (WHERE status = 'ACTIVE' AND delivery_status = 'AVAILABLE') AS avail_cnt
                    FROM suits
                    WHERE owner_uuid = ?
                    """.trimIndent()
                ).use { st ->
                    st.setObject(1, targetUuid)
                    st.executeQuery().use { rs ->
                        if (rs.next()) {
                            out.add(
                                "보유 슈트: 활성 ${rs.getInt("active_cnt")}기 (미수령 ${rs.getInt("avail_cnt")}기) | 영구 파괴 ${rs.getInt("destroyed_cnt")}기"
                            )
                        }
                    }
                }
                conn.prepareStatement(
                    """
                    SELECT event_type, COALESCE(detail, '-') AS detail, created_at
                    FROM suit_events
                    WHERE actor_uuid = ? AND created_at >= ?
                    ORDER BY created_at DESC
                    LIMIT 8
                    """.trimIndent()
                ).use { st ->
                    st.setObject(1, targetUuid)
                    st.setTimestamp(2, Timestamp.from(since))
                    st.executeQuery().use { rs ->
                        while (rs.next()) {
                            out.add(
                                " - [${rs.getTimestamp("created_at").toInstant()}] ${rs.getString("event_type")}: ${rs.getString("detail").take(80)}"
                            )
                        }
                    }
                }
                out
            }
            return OpsAuditSection(domainId = domainId, title = "엑소슈트 · 무기고 이력", lines = lines)
        }
    })
}
