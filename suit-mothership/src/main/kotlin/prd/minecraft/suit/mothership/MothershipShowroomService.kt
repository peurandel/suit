package prd.minecraft.suit.mothership

import prd.minecraft.suit.config.DynamicParameterRegistry
import prd.minecraft.suit.config.SystemParameterSnapshot
import prd.minecraft.suit.core.economy.SuitEconomyApi
import prd.minecraft.suit.core.persistence.ShowcaseAuctionEntry
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.jdbcConnection
import java.sql.ResultSet
import java.time.Instant
import java.util.UUID

enum class ShowroomZoneKind {
    LUXURY,
    CURATED;

    companion object {
        fun fromStorage(raw: String): ShowroomZoneKind =
            entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) } ?: LUXURY
    }
}

data class ShowroomSlotRecord(
    val slotIndex: Int,
    val dimensionId: String,
    val posX: Double,
    val posY: Double,
    val posZ: Double,
    val yaw: Float,
    val zoneKind: ShowroomZoneKind,
    val enabled: Boolean,
    val updatedByUuid: UUID?,
    val updatedAt: Instant
)

data class ShowroomCuratedRecord(
    val curatedId: Long,
    val title: String,
    val curatorNote: String,
    val suitLoadoutCode: String,
    val cosmeticHintJson: String,
    val displayOrder: Int,
    val active: Boolean,
    val createdByUuid: UUID?,
    val createdAt: Instant,
    val updatedAt: Instant
)

data class ShowroomConfigSnapshot(
    val suitMinPrice: Long = 50_000L,
    val suitListingFee: Long = 2_500L,
    val rotationIntervalSec: Int = 60,
    val maxSlots: Int = 8,
    val enabled: Boolean = true
) {
    companion object {
        fun from(snapshot: SystemParameterSnapshot): ShowroomConfigSnapshot = ShowroomConfigSnapshot(
            suitMinPrice = snapshot.longOr("showroom.suit_min_price", 50_000L).coerceIn(0L, 100_000_000L),
            suitListingFee = snapshot.longOr("showroom.suit_listing_fee", 2_500L).coerceIn(0L, 10_000_000L),
            rotationIntervalSec = snapshot.intOr("showroom.rotation_interval_sec", 60).coerceIn(5, 3600),
            maxSlots = snapshot.intOr("showroom.max_slots", 8).coerceIn(1, 32),
            enabled = snapshot.booleanOr("showroom.enabled", true)
        )
    }
}

val SystemParameterSnapshot.showroomConfig: ShowroomConfigSnapshot
    get() = ShowroomConfigSnapshot.from(this)

sealed interface ShowroomDisplayTarget {
    data class LuxuryAuction(val entry: ShowcaseAuctionEntry) : ShowroomDisplayTarget
    data class CuratedOrTrend(
        val curatedId: Long?,
        val title: String,
        val note: String,
        val loadoutCode: String,
        val cosmeticHintJson: String,
        val isTrendAuto: Boolean
    ) : ShowroomDisplayTarget
}

data class ShowroomDisplayAssignment(
    val slot: ShowroomSlotRecord,
    val target: ShowroomDisplayTarget
)

/**
 * PostgreSQL-backed Suit Luxury & Curated Trend Showroom service (`ADR-027`, `INV-SHW-001`).
 */
class MothershipShowroomService(private val db: DatabaseHandle) {

    suspend fun upsertSlot(
        slotIndex: Int,
        dimensionId: String,
        posX: Double,
        posY: Double,
        posZ: Double,
        yaw: Float,
        zoneKind: ShowroomZoneKind,
        actorUuid: UUID?,
        enabled: Boolean = true
    ): ShowroomSlotRecord {
        require(slotIndex in 1..32) { "전시장 슬롯 번호는 1..32 범위여야 합니다." }
        val cleanDim = dimensionId.trim().ifBlank { "minecraft:overworld" }.take(128)
        return db.dbQuery {
            val conn = jdbcConnection()
            if (actorUuid != null) {
                SuitEconomyApi.ensureUserRow(conn, actorUuid)
            }
            conn.prepareStatement(
                """
                INSERT INTO mothership_showroom_slots (
                    slot_index, dimension_id, pos_x, pos_y, pos_z, yaw, zone_kind, enabled, updated_by_uuid, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, NOW())
                ON CONFLICT (slot_index) DO UPDATE
                    SET dimension_id = EXCLUDED.dimension_id,
                        pos_x = EXCLUDED.pos_x,
                        pos_y = EXCLUDED.pos_y,
                        pos_z = EXCLUDED.pos_z,
                        yaw = EXCLUDED.yaw,
                        zone_kind = EXCLUDED.zone_kind,
                        enabled = EXCLUDED.enabled,
                        updated_by_uuid = EXCLUDED.updated_by_uuid,
                        updated_at = NOW()
                RETURNING *
                """.trimIndent()
            ).use { st ->
                st.setShort(1, slotIndex.toShort())
                st.setString(2, cleanDim)
                st.setDouble(3, posX)
                st.setDouble(4, posY)
                st.setDouble(5, posZ)
                st.setFloat(6, yaw)
                st.setString(7, zoneKind.name)
                st.setBoolean(8, enabled)
                if (actorUuid != null) st.setObject(9, actorUuid) else st.setNull(9, java.sql.Types.OTHER)
                st.executeQuery().use { rs ->
                    check(rs.next())
                    rs.toSlotRecord()
                }
            }
        }
    }

    suspend fun removeSlot(slotIndex: Int): Boolean {
        if (slotIndex !in 1..32) return false
        return db.dbQuery {
            jdbcConnection().prepareStatement("DELETE FROM mothership_showroom_slots WHERE slot_index = ?").use { st ->
                st.setShort(1, slotIndex.toShort())
                st.executeUpdate() > 0
            }
        }
    }

    suspend fun listEnabledSlots(limit: Int = 32): List<ShowroomSlotRecord> = db.readOnlyJdbc { conn ->
        conn.prepareStatement(
            "SELECT * FROM mothership_showroom_slots WHERE enabled = TRUE ORDER BY slot_index ASC LIMIT ?"
        ).use { st ->
            st.setInt(1, limit.coerceIn(1, 32))
            st.executeQuery().use { rs ->
                buildList { while (rs.next()) add(rs.toSlotRecord()) }
            }
        }
    }

    suspend fun listAllSlots(): List<ShowroomSlotRecord> = db.readOnlyJdbc { conn ->
        conn.prepareStatement(
            "SELECT * FROM mothership_showroom_slots ORDER BY slot_index ASC"
        ).use { st ->
            st.executeQuery().use { rs ->
                buildList { while (rs.next()) add(rs.toSlotRecord()) }
            }
        }
    }

    suspend fun addCurated(
        title: String,
        curatorNote: String,
        suitLoadoutCode: String,
        cosmeticHintJson: String = "{}",
        displayOrder: Int = 100,
        actorUuid: UUID?
    ): ShowroomCuratedRecord {
        val cleanTitle = title.trim().take(96)
        require(cleanTitle.isNotEmpty()) { "전시 제목은 비어 있을 수 없습니다." }
        val cleanCode = suitLoadoutCode.trim()
        require(cleanCode.isNotEmpty()) { "슈트 청사진 코드(SLB1:)는 비어 있을 수 없습니다." }
        val cleanHint = cosmeticHintJson.trim().ifBlank { "{}" }
        return db.dbQuery {
            val conn = jdbcConnection()
            if (actorUuid != null) {
                SuitEconomyApi.ensureUserRow(conn, actorUuid)
            }
            conn.prepareStatement(
                """
                INSERT INTO mothership_showroom_curated (
                    title, curator_note, suit_loadout_code, cosmetic_hint_json, display_order, active, created_by_uuid, created_at, updated_at
                ) VALUES (?, ?, ?, ?::jsonb, ?, TRUE, ?, NOW(), NOW())
                RETURNING *
                """.trimIndent()
            ).use { st ->
                st.setString(1, cleanTitle)
                st.setString(2, curatorNote.trim().take(256))
                st.setString(3, cleanCode)
                st.setString(4, cleanHint)
                st.setInt(5, displayOrder)
                if (actorUuid != null) st.setObject(6, actorUuid) else st.setNull(6, java.sql.Types.OTHER)
                st.executeQuery().use { rs ->
                    check(rs.next())
                    rs.toCuratedRecord()
                }
            }
        }
    }

    suspend fun deactivateCurated(curatedId: Long): Boolean = db.dbQuery {
        jdbcConnection().prepareStatement(
            "UPDATE mothership_showroom_curated SET active = FALSE, updated_at = NOW() WHERE curated_id = ? AND active = TRUE"
        ).use { st ->
            st.setLong(1, curatedId)
            st.executeUpdate() > 0
        }
    }

    suspend fun listActiveCurated(limit: Int = 32): List<ShowroomCuratedRecord> = db.readOnlyJdbc { conn ->
        conn.prepareStatement(
            """
            SELECT * FROM mothership_showroom_curated
            WHERE active = TRUE
            ORDER BY display_order ASC, curated_id ASC
            LIMIT ?
            """.trimIndent()
        ).use { st ->
            st.setInt(1, limit.coerceIn(1, 64))
            st.executeQuery().use { rs ->
                buildList { while (rs.next()) add(rs.toCuratedRecord()) }
            }
        }
    }

    companion object {
        fun currentConfig(): ShowroomConfigSnapshot = DynamicParameterRegistry.snapshot().showroomConfig

        /**
         * Deterministically maps enabled showroom slots to Track A (luxury auctions) and Track B
         * (curated + trending suit loadouts), fairly rotating when candidates exceed booth capacity (`INV-SHW-001`).
         */
        fun selectDisplayEntriesForSlotTick(
            slots: List<ShowroomSlotRecord>,
            luxuryListings: List<ShowcaseAuctionEntry>,
            curatedList: List<ShowroomCuratedRecord>,
            trendingLoadouts: List<Pair<String, String>>,
            rotationStep: Long,
            maxSlots: Int = 8
        ): List<ShowroomDisplayAssignment> {
            val activeSlots = slots.filter { it.enabled }.sortedBy { it.slotIndex }.take(maxSlots.coerceIn(1, 32))
            if (activeSlots.isEmpty()) return emptyList()

            val luxurySlots = activeSlots.filter { it.zoneKind == ShowroomZoneKind.LUXURY }
            val curatedSlots = activeSlots.filter { it.zoneKind == ShowroomZoneKind.CURATED }

            val assignments = ArrayList<ShowroomDisplayAssignment>(activeSlots.size)
            val safeStep = rotationStep.coerceAtLeast(0L)

            if (luxurySlots.isNotEmpty() && luxuryListings.isNotEmpty()) {
                val count = minOf(luxurySlots.size, luxuryListings.size)
                val offset = (safeStep % luxuryListings.size).toInt()
                for (i in 0 until count) {
                    val entry = luxuryListings[(offset + i) % luxuryListings.size]
                    assignments.add(ShowroomDisplayAssignment(luxurySlots[i], ShowroomDisplayTarget.LuxuryAuction(entry)))
                }
            }

            if (curatedSlots.isNotEmpty()) {
                val pool = ArrayList<ShowroomDisplayTarget.CuratedOrTrend>()
                val seenCodes = HashSet<String>()
                for (c in curatedList.filter { it.active }) {
                    if (seenCodes.add(c.suitLoadoutCode)) {
                        pool.add(
                            ShowroomDisplayTarget.CuratedOrTrend(
                                curatedId = c.curatedId,
                                title = c.title,
                                note = c.curatorNote,
                                loadoutCode = c.suitLoadoutCode,
                                cosmeticHintJson = c.cosmeticHintJson,
                                isTrendAuto = false
                            )
                        )
                    }
                }
                for ((title, code) in trendingLoadouts) {
                    if (seenCodes.add(code)) {
                        pool.add(
                            ShowroomDisplayTarget.CuratedOrTrend(
                                curatedId = null,
                                title = "[트렌드] $title",
                                note = "최근 경매 인기 로드아웃",
                                loadoutCode = code,
                                cosmeticHintJson = "{}",
                                isTrendAuto = true
                            )
                        )
                    }
                }
                if (pool.isNotEmpty()) {
                    val count = minOf(curatedSlots.size, pool.size)
                    val offset = (safeStep % pool.size).toInt()
                    for (i in 0 until count) {
                        val target = pool[(offset + i) % pool.size]
                        assignments.add(ShowroomDisplayAssignment(curatedSlots[i], target))
                    }
                }
            }

            return assignments.sortedBy { it.slot.slotIndex }
        }
    }
}

private fun ResultSet.toSlotRecord(): ShowroomSlotRecord = ShowroomSlotRecord(
    slotIndex = getShort("slot_index").toInt(),
    dimensionId = getString("dimension_id"),
    posX = getDouble("pos_x"),
    posY = getDouble("pos_y"),
    posZ = getDouble("pos_z"),
    yaw = getFloat("yaw"),
    zoneKind = ShowroomZoneKind.fromStorage(getString("zone_kind")),
    enabled = getBoolean("enabled"),
    updatedByUuid = getObject("updated_by_uuid")?.let { it as UUID },
    updatedAt = getTimestamp("updated_at").toInstant()
)

private fun ResultSet.toCuratedRecord(): ShowroomCuratedRecord = ShowroomCuratedRecord(
    curatedId = getLong("curated_id"),
    title = getString("title"),
    curatorNote = getString("curator_note") ?: "",
    suitLoadoutCode = getString("suit_loadout_code"),
    cosmeticHintJson = getString("cosmetic_hint_json") ?: "{}",
    displayOrder = getInt("display_order"),
    active = getBoolean("active"),
    createdByUuid = getObject("created_by_uuid")?.let { it as UUID },
    createdAt = getTimestamp("created_at").toInstant(),
    updatedAt = getTimestamp("updated_at").toInstant()
)
