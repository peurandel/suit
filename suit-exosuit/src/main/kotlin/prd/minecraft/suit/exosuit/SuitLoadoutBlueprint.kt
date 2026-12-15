package prd.minecraft.suit.exosuit

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import net.minecraft.ChatFormatting
import net.minecraft.core.component.DataComponents
import net.minecraft.nbt.CompoundTag
import net.minecraft.network.chat.Component
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.item.component.CustomData
import net.minecraft.world.item.component.ItemLore
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.jdbcConnection
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.sql.ResultSet
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.zip.CRC32

/**
 * Player-owned or tradable Armory Loadout Blueprint (`ADR-022`, `INV-PART-CONSERVATION`).
 * Stores ONLY part IDs and hotbar slot bindings — NEVER spawns free items.
 */
data class SuitLoadoutBlueprintPayload(
    val name: String,
    val corePartId: String? = null,
    val armorPartId: String? = null,
    val propulsionPartId: String? = null,
    val framePartId: String? = null,
    val activeSlots: Map<Int, String> = emptyMap(),
    val softwarePartIds: List<String> = emptyList()
) {
    init {
        val trimmed = name.trim()
        require(trimmed.length in 1..MAX_NAME_LENGTH) {
            "청사진 이름은 1..${MAX_NAME_LENGTH}자여야 합니다."
        }
        require(trimmed.none { it.code < 0x20 || it.code == 0x7F || it == '§' }) {
            "청사진 이름에 제어 문자나 색상 코드를 사용할 수 없습니다."
        }
        listOfNotNull(corePartId, armorPartId, propulsionPartId, framePartId).forEach { id ->
            require(id.isNotBlank() && id.length <= MAX_PART_ID_LENGTH) { "Invalid partId: $id" }
        }
        require(activeSlots.keys.all { it in 0 until SuitSlotLimits.MAX_ACTIVE_SLOTS }) {
            "activeSlots keys must be in 0..${SuitSlotLimits.MAX_ACTIVE_SLOTS - 1}"
        }
        require(activeSlots.values.all { it.isNotBlank() && it.length <= MAX_PART_ID_LENGTH }) {
            "activeSlots contains invalid partId"
        }
        require(softwarePartIds.size <= SuitSlotLimits.MAX_SOFTWARE_SLOTS) {
            "At most ${SuitSlotLimits.MAX_SOFTWARE_SLOTS} software chips are allowed"
        }
        require(softwarePartIds.distinct().size == softwarePartIds.size) {
            "Duplicate software chips are not allowed"
        }
        require(softwarePartIds.all { it.isNotBlank() && it.length <= MAX_PART_ID_LENGTH }) {
            "softwarePartIds contains invalid partId"
        }
    }

    fun isEmpty(): Boolean =
        corePartId == null && armorPartId == null && propulsionPartId == null &&
            framePartId == null && activeSlots.isEmpty() && softwarePartIds.isEmpty()

    fun allRequiredPartIds(): List<String> = buildList {
        corePartId?.let { add(it) }
        armorPartId?.let { add(it) }
        propulsionPartId?.let { add(it) }
        framePartId?.let { add(it) }
        activeSlots.entries.sortedBy { it.key }.forEach { add(it.value) }
        addAll(softwarePartIds)
    }

    fun toJson(): String {
        val obj = JsonObject().apply {
            addProperty("v", 1)
            addProperty("name", name.trim())
            corePartId?.let { addProperty("core", it) }
            armorPartId?.let { addProperty("armor", it) }
            propulsionPartId?.let { addProperty("propulsion", it) }
            framePartId?.let { addProperty("frame", it) }
            if (activeSlots.isNotEmpty()) {
                add("active_slots", JsonObject().apply {
                    for ((idx, id) in activeSlots.entries.sortedBy { it.key }) {
                        addProperty(idx.toString(), id)
                    }
                })
            }
            if (softwarePartIds.isNotEmpty()) {
                add("software", JsonArray().apply { softwarePartIds.forEach { add(it) } })
            }
        }
        return GSON.toJson(obj)
    }

    companion object {
        const val MAX_NAME_LENGTH: Int = 32
        const val MAX_PART_ID_LENGTH: Int = 64
        private val GSON = GsonBuilder().disableHtmlEscaping().create()
        private val COLOR_CODE_REGEX = Regex("§[0-9a-fk-orA-FK-OR]")

        fun sanitizeName(raw: String, fallback: String): String {
            val clean = COLOR_CODE_REGEX.replace(raw, "")
                .filterNot { it.code < 0x20 || it.code == 0x7F || it == '§' }
                .trim()
                .take(MAX_NAME_LENGTH)
                .trim()
            if (clean.isNotEmpty()) return clean
            return COLOR_CODE_REGEX.replace(fallback, "")
                .filterNot { it.code < 0x20 || it.code == 0x7F || it == '§' }
                .trim()
                .take(MAX_NAME_LENGTH)
                .trim()
                .ifBlank { "Suit" }
        }

        fun fromPreset(preset: SuitArmoryPreset): SuitLoadoutBlueprintPayload =
            SuitLoadoutBlueprintPayload(
                name = preset.displayName.take(MAX_NAME_LENGTH),
                corePartId = preset.corePartId,
                armorPartId = preset.armorPartId,
                propulsionPartId = preset.propulsionPartId,
                framePartId = preset.framePartId,
                activeSlots = SuitPartLoadout.buildLegacyActiveSlots(preset.muzzlePartId, preset.tacticalPartIds),
                softwarePartIds = preset.softwarePartIds
            )

        fun fromJson(json: String): SuitLoadoutBlueprintPayload {
            require(json.length <= SuitLoadoutBlueprintCodec.MAX_JSON_LENGTH) {
                "청사진 데이터가 최대 크기를 초과했습니다."
            }
            val parsed = runCatching { JsonParser.parseString(json) }
                .getOrElse { throw IllegalArgumentException("잘못된 청사진 JSON 형식입니다.", it) }
            require(parsed.isJsonObject) { "청사진 JSON 루트는 객체여야 합니다." }
            val obj = parsed.asJsonObject
            val nameEl = obj.get("name")
            if (nameEl == null || !nameEl.isJsonPrimitive || !nameEl.asJsonPrimitive.isString) {
                throw IllegalArgumentException("청사진 이름이 누락되었거나 문자열이 아닙니다.")
            }
            val name = nameEl.asString.trim()

            fun optStr(key: String): String? {
                val el = obj.get(key) ?: return null
                if (el.isJsonNull) return null
                require(el.isJsonPrimitive && el.asJsonPrimitive.isString) {
                    "필드 '$key'는 문자열이어야 합니다."
                }
                return el.asString.trim().takeIf { it.isNotEmpty() }
            }

            val activeSlots = buildMap {
                val activeEl = obj.get("active_slots")
                if (activeEl != null && !activeEl.isJsonNull) {
                    require(activeEl.isJsonObject) { "'active_slots'는 JSON 객체여야 합니다." }
                    activeEl.asJsonObject.entrySet().forEach { (k, v) ->
                        val idx = k.toIntOrNull()
                            ?: throw IllegalArgumentException("잘못된 핫바 슬롯 번호: $k")
                        require(v.isJsonPrimitive && v.asJsonPrimitive.isString) {
                            "핫바 슬롯 $k 부품 ID는 문자열이어야 합니다."
                        }
                        val pid = v.asString.trim().takeIf { it.isNotEmpty() }
                            ?: throw IllegalArgumentException("빈 핫바 부품 ID: $k")
                        put(idx, pid)
                    }
                }
            }
            val softwares = buildList {
                val swEl = obj.get("software")
                if (swEl != null && !swEl.isJsonNull) {
                    require(swEl.isJsonArray) { "'software'는 JSON 배열이어야 합니다." }
                    swEl.asJsonArray.forEach { el ->
                        require(el.isJsonPrimitive && el.asJsonPrimitive.isString) {
                            "소프트웨어 부품 ID는 문자열이어야 합니다."
                        }
                        el.asString.trim().takeIf { it.isNotEmpty() }?.let { add(it) }
                    }
                }
            }

            return SuitLoadoutBlueprintPayload(
                name = name,
                corePartId = optStr("core"),
                armorPartId = optStr("armor"),
                propulsionPartId = optStr("propulsion"),
                framePartId = optStr("frame"),
                activeSlots = activeSlots,
                softwarePartIds = softwares
            )
        }
    }
}

/**
 * Portable `SLB1:` share codec + physical paper item codec (`CUSTOM_DATA["suit_loadout_blueprint"]`).
 */
object SuitLoadoutBlueprintCodec {
    const val PREFIX: String = "SLB1:"
    const val KEY_PAPER_BLUEPRINT: String = "suit_loadout_blueprint"
    const val MAX_JSON_LENGTH: Int = 4_096
    const val MAX_ENCODED_LENGTH: Int = 8_192

    fun encode(payload: SuitLoadoutBlueprintPayload): String {
        val jsonBytes = payload.toJson().toByteArray(StandardCharsets.UTF_8)
        val crc = CRC32().apply { update(jsonBytes) }.value.toInt()
        val buf = ByteBuffer.allocate(4 + jsonBytes.size).putInt(crc).put(jsonBytes).array()
        return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(buf)
    }

    fun decode(encoded: String): SuitLoadoutBlueprintPayload {
        val trimmed = encoded.trim()
        require(trimmed.startsWith(PREFIX)) { "청사진 코드는 $PREFIX 로 시작해야 합니다." }
        require(trimmed.length <= MAX_ENCODED_LENGTH) { "청사진 코드가 최대 길이를 초과했습니다." }
        val body = trimmed.removePrefix(PREFIX)
        val raw = runCatching { Base64.getUrlDecoder().decode(body) }
            .getOrElse { throw IllegalArgumentException("청사진 Base64 디코딩에 실패했습니다.", it) }
        require(raw.size > 4) { "청사진 코드 데이터가 너무 짧습니다." }
        val expectedCrc = ByteBuffer.wrap(raw, 0, 4).int
        val jsonBytes = raw.copyOfRange(4, raw.size)
        val actualCrc = CRC32().apply { update(jsonBytes) }.value.toInt()
        require(expectedCrc == actualCrc) { "청사진 체크섬(CRC32)이 일치하지 않습니다." }
        val json = String(jsonBytes, StandardCharsets.UTF_8)
        return SuitLoadoutBlueprintPayload.fromJson(json)
    }

    fun createPaperStack(payload: SuitLoadoutBlueprintPayload): ItemStack {
        val stack = ItemStack(Items.PAPER, 1)
        val tag = CompoundTag().apply {
            putString(KEY_PAPER_BLUEPRINT, payload.toJson())
        }
        stack.set(DataComponents.CUSTOM_DATA, CustomData.of(tag))
        stack.set(
            DataComponents.CUSTOM_NAME,
            Component.literal("[설계 청사진] ${payload.name}").withStyle(ChatFormatting.AQUA)
        )
        val lore = buildList {
            payload.corePartId?.let { id ->
                add(Component.literal("코어: ${SuitPartRegistry.findPart(id)?.displayName ?: id}").withStyle(ChatFormatting.GOLD))
            }
            val skeleton = listOfNotNull(payload.armorPartId, payload.propulsionPartId, payload.framePartId)
                .map { SuitPartRegistry.findPart(it)?.displayName ?: it }
            if (skeleton.isNotEmpty()) {
                add(Component.literal("골격: ${skeleton.joinToString(" / ")}").withStyle(ChatFormatting.GRAY))
            }
            add(
                Component.literal("활성 핫바: ${payload.activeSlots.size}칸 | 소프트웨어 칩: ${payload.softwarePartIds.size}개")
                    .withStyle(ChatFormatting.LIGHT_PURPLE)
            )
            add(Component.literal("무기고 청사진 창에서 클릭: 좌=자동배치 / 우=내 DB 저장").withStyle(ChatFormatting.YELLOW))
            add(Component.literal("※ 무료 부품 생성 불가 (보유 실물 부품만 배치)").withStyle(ChatFormatting.DARK_GRAY))
        }
        stack.set(DataComponents.LORE, ItemLore(lore))
        return stack
    }

    fun parseUuidOrNull(raw: String): UUID? {
        val trimmed = raw.trim()
        if (trimmed.length != 36) return null
        return runCatching { UUID.fromString(trimmed) }.getOrNull()
    }

    fun readPaperStack(stack: ItemStack): SuitLoadoutBlueprintPayload? {
        if (stack.isEmpty || !stack.`is`(Items.PAPER)) return null
        val customData = stack.get(DataComponents.CUSTOM_DATA) ?: return null
        val json = customData.copyTag().getString(KEY_PAPER_BLUEPRINT).orElse("").takeIf { it.isNotBlank() }
            ?: return null
        return runCatching { SuitLoadoutBlueprintPayload.fromJson(json) }.getOrNull()
    }
}

data class SuitLoadoutBlueprintRecord(
    val blueprintUuid: UUID,
    val ownerUuid: UUID,
    val name: String,
    val payload: SuitLoadoutBlueprintPayload,
    val createdAt: Instant,
    val updatedAt: Instant
)

/**
 * PostgreSQL persistence service for player-owned Armory loadout blueprints (`exosuit V5`, max 18/account).
 */
class SuitLoadoutBlueprintService(
    private val db: DatabaseHandle
) {
    suspend fun listByOwner(ownerUuid: UUID): List<SuitLoadoutBlueprintRecord> = db.readOnlyJdbc { conn ->
        conn.prepareStatement(
            """
            SELECT blueprint_uuid, owner_uuid, name, payload_json::text AS payload_text, created_at, updated_at
            FROM suit_loadout_blueprints
            WHERE owner_uuid = ?
            ORDER BY updated_at DESC, blueprint_uuid ASC
            LIMIT ?
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, ownerUuid)
            stmt.setInt(2, MAX_BLUEPRINTS_PER_OWNER)
            stmt.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        runCatching { rs.toRecord() }
                            .onFailure { ex ->
                                prd.minecraft.suit.core.SuitCoreRuntime.logger.warn(
                                    "Skipping corrupt suit_loadout_blueprints row for owner={}: {}",
                                    ownerUuid, ex.message
                                )
                            }
                            .getOrNull()?.let { add(it) }
                    }
                }
            }
        }
    }

    /**
     * Looks up a blueprint directly by its shareable UUIDv4 capability ID (e.g. shared on Discord).
     * Contains only part IDs and hotbar bindings — never spawns items (`INV-PART-CONSERVATION`).
     */
    suspend fun findById(blueprintUuid: UUID): SuitLoadoutBlueprintRecord? = db.readOnlyJdbc { conn ->
        conn.prepareStatement(
            """
            SELECT blueprint_uuid, owner_uuid, name, payload_json::text AS payload_text, created_at, updated_at
            FROM suit_loadout_blueprints
            WHERE blueprint_uuid = ?
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, blueprintUuid)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) return@use null
                rs.toRecord()
            }
        }
    }

    /**
     * Clones a shared blueprint by its [sourceBlueprintUuid] into [targetOwnerUuid]'s personal 18-slot library
     * under `users FOR NO KEY UPDATE`, preserving ownership isolation (`INV-IDN-001`).
     */
    suspend fun importById(
        targetOwnerUuid: UUID,
        sourceBlueprintUuid: UUID
    ): SuitLoadoutBlueprintRecord {
        val source = findById(sourceBlueprintUuid)
            ?: throw NoSuchElementException("해당 청사진 ID를 찾을 수 없습니다: $sourceBlueprintUuid")
        return saveBlueprint(
            ownerUuid = targetOwnerUuid,
            name = source.name,
            payload = source.payload
        )
    }

    /**
     * Saves or updates a player's loadout blueprint, locking `users FOR NO KEY UPDATE` (`INV-MOD-003`)
     * so concurrent saves can NEVER exceed [MAX_BLUEPRINTS_PER_OWNER] (18 slots).
     */
    suspend fun saveBlueprint(
        ownerUuid: UUID,
        name: String,
        payload: SuitLoadoutBlueprintPayload,
        existingBlueprintUuid: UUID? = null
    ): SuitLoadoutBlueprintRecord {
        val cleanName = name.trim()
        val normalized = payload.copy(name = cleanName)
        val payloadJson = normalized.toJson()

        return db.dbQuery {
            val conn = jdbcConnection()
            // Ensure owner row exists and lock in global DAG order (users FOR NO KEY UPDATE)
            prd.minecraft.suit.core.economy.SuitEconomyApi.ensureUserRow(conn, ownerUuid)
            conn.prepareStatement("SELECT uuid FROM users WHERE uuid = ? FOR NO KEY UPDATE").use { stmt ->
                stmt.setObject(1, ownerUuid)
                stmt.executeQuery().use { rs -> check(rs.next()) { "Owner user row missing: $ownerUuid" } }
            }

            if (existingBlueprintUuid != null) {
                conn.prepareStatement(
                    """
                    UPDATE suit_loadout_blueprints
                    SET name = ?, payload_json = ?::jsonb, updated_at = NOW()
                    WHERE blueprint_uuid = ? AND owner_uuid = ?
                    RETURNING blueprint_uuid, owner_uuid, name, payload_json::text AS payload_text, created_at, updated_at
                    """.trimIndent()
                ).use { stmt ->
                    stmt.setString(1, cleanName)
                    stmt.setString(2, payloadJson)
                    stmt.setObject(3, existingBlueprintUuid)
                    stmt.setObject(4, ownerUuid)
                    stmt.executeQuery().use { rs ->
                        if (!rs.next()) {
                            throw IllegalArgumentException("청사진을 찾을 수 없거나 소유자가 아닙니다.")
                        }
                        return@dbQuery rs.toRecord()
                    }
                }
            }

            val currentCount = conn.prepareStatement(
                "SELECT COUNT(*) FROM suit_loadout_blueprints WHERE owner_uuid = ?"
            ).use { stmt ->
                stmt.setObject(1, ownerUuid)
                stmt.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
            }
            if (currentCount >= MAX_BLUEPRINTS_PER_OWNER) {
                throw IllegalStateException("개인 청사진은 최대 ${MAX_BLUEPRINTS_PER_OWNER}개까지 저장할 수 있습니다. 기존 청사진을 삭제하세요.")
            }

            val newId = UUID.randomUUID()
            conn.prepareStatement(
                """
                INSERT INTO suit_loadout_blueprints (blueprint_uuid, owner_uuid, name, payload_json, created_at, updated_at)
                VALUES (?, ?, ?, ?::jsonb, NOW(), NOW())
                RETURNING blueprint_uuid, owner_uuid, name, payload_json::text AS payload_text, created_at, updated_at
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, newId)
                stmt.setObject(2, ownerUuid)
                stmt.setString(3, cleanName)
                stmt.setString(4, payloadJson)
                stmt.executeQuery().use { rs ->
                    check(rs.next()) { "Expected RETURNING row from suit_loadout_blueprints insert" }
                    rs.toRecord()
                }
            }
        }
    }

    suspend fun deleteBlueprint(ownerUuid: UUID, blueprintUuid: UUID): Boolean = db.dbQuery {
        val conn = jdbcConnection()
        conn.prepareStatement(
            "DELETE FROM suit_loadout_blueprints WHERE blueprint_uuid = ? AND owner_uuid = ?"
        ).use { stmt ->
            stmt.setObject(1, blueprintUuid)
            stmt.setObject(2, ownerUuid)
            stmt.executeUpdate() > 0
        }
    }

    private fun ResultSet.toRecord(): SuitLoadoutBlueprintRecord {
        val bpUuid = getObject("blueprint_uuid", UUID::class.java)
        val ownerUuid = getObject("owner_uuid", UUID::class.java)
        val bpName = getString("name")
        val payload = SuitLoadoutBlueprintPayload.fromJson(getString("payload_text")).copy(name = bpName)
        val createdAt = getTimestamp("created_at").toInstant()
        val updatedAt = getTimestamp("updated_at").toInstant()
        return SuitLoadoutBlueprintRecord(
            blueprintUuid = bpUuid,
            ownerUuid = ownerUuid,
            name = bpName,
            payload = payload,
            createdAt = createdAt,
            updatedAt = updatedAt
        )
    }

    companion object {
        const val MAX_BLUEPRINTS_PER_OWNER: Int = 18
    }
}
