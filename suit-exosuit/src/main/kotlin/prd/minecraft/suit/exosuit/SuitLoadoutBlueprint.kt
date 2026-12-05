package prd.minecraft.suit.exosuit

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import prd.minecraft.suit.core.economy.SuitEconomyApi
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
 * Pure recipe for sharing Exosuit Armory designs (`suit_loadout_blueprints` & `SBP2:` share codes).
 *
 * Strictly stores part IDs and hotbar slot layout — NEVER spawns free parts (`INV-PART-CONSERVATION`).
 */
data class SuitLoadoutRecipe(
    val corePartId: String,
    val armorPartId: String,
    val propulsionPartId: String,
    val framePartId: String,
    val hotbarSlots: Map<Int, String> = emptyMap(),
    val softwarePartIds: List<String> = emptyList()
) {
    init {
        require(corePartId.isNotBlank()) { "corePartId must not be blank" }
        require(armorPartId.isNotBlank()) { "armorPartId must not be blank" }
        require(propulsionPartId.isNotBlank()) { "propulsionPartId must not be blank" }
        require(framePartId.isNotBlank()) { "framePartId must not be blank" }
        require(hotbarSlots.keys.all { it in 0 until SuitSlotLimits.MAX_HOTBAR_SLOTS }) {
            "hotbarSlots keys must be in 0..${SuitSlotLimits.MAX_HOTBAR_SLOTS - 1}"
        }
        require(hotbarSlots.values.all { it.isNotBlank() }) { "hotbarSlots values must not be blank" }
        require(softwarePartIds.size <= SuitSlotLimits.MAX_SOFTWARE_SLOTS) {
            "softwarePartIds exceeds max ${SuitSlotLimits.MAX_SOFTWARE_SLOTS}"
        }
        require(softwarePartIds.distinct().size == softwarePartIds.size) { "Duplicate softwarePartIds not allowed" }
        require(softwarePartIds.all { it.isNotBlank() }) { "softwarePartIds must not contain blank IDs" }
    }

    /** Required functional part IDs (excluding core) in deterministic checklist order, preserving duplicate muzzles. */
    fun requiredFunctionalPartIds(): List<String> = buildList {
        add(armorPartId)
        add(propulsionPartId)
        add(framePartId)
        for (idx in hotbarSlots.keys.sorted()) {
            hotbarSlots[idx]?.let { add(it) }
        }
        addAll(softwarePartIds)
    }

    fun toJsonObject(): JsonObject = JsonObject().apply {
        addProperty("core_part_id", corePartId)
        addProperty("armor_part_id", armorPartId)
        addProperty("propulsion_part_id", propulsionPartId)
        addProperty("frame_part_id", framePartId)
        val hb = JsonObject()
        for (idx in hotbarSlots.keys.sorted()) {
            hotbarSlots[idx]?.let { hb.addProperty(idx.toString(), it) }
        }
        add("hotbar_slots", hb)
        add("software_part_ids", JsonArray().apply { softwarePartIds.forEach { add(it) } })
    }

    fun toJson(): String = GSON.toJson(toJsonObject())

    companion object {
        private val GSON = GsonBuilder().disableHtmlEscaping().create()

        fun fromJsonObject(obj: JsonObject): SuitLoadoutRecipe {
            val core = obj.get("core_part_id")?.takeIf { !it.isJsonNull }?.asString?.trim().orEmpty()
            val armor = obj.get("armor_part_id")?.takeIf { !it.isJsonNull }?.asString?.trim().orEmpty()
            val prop = obj.get("propulsion_part_id")?.takeIf { !it.isJsonNull }?.asString?.trim().orEmpty()
            val frame = obj.get("frame_part_id")?.takeIf { !it.isJsonNull }?.asString?.trim().orEmpty()
            val hotbar = linkedMapOf<Int, String>()
            obj.getAsJsonObject("hotbar_slots")?.entrySet()?.forEach { (k, v) ->
                val idx = k.toIntOrNull()
                val id = v.takeIf { !it.isJsonNull }?.asString?.trim().orEmpty()
                if (idx != null && idx in 0 until SuitSlotLimits.MAX_HOTBAR_SLOTS && id.isNotEmpty()) {
                    hotbar[idx] = id
                }
            }
            val softwares = obj.getAsJsonArray("software_part_ids")
                ?.mapNotNull { it.takeIf { !it.isJsonNull }?.asString?.trim()?.takeIf { s -> s.isNotEmpty() } }
                ?: emptyList()
            return SuitLoadoutRecipe(
                corePartId = core,
                armorPartId = armor,
                propulsionPartId = prop,
                framePartId = frame,
                hotbarSlots = hotbar.toSortedMap(),
                softwarePartIds = softwares
            )
        }

        fun fromJson(json: String): SuitLoadoutRecipe =
            fromJsonObject(JsonParser.parseString(json).asJsonObject)
    }
}

data class DecodedLoadoutBlueprint(
    val name: String,
    val description: String,
    val recipe: SuitLoadoutRecipe
)

data class SuitLoadoutBlueprintRecord(
    val blueprintId: UUID,
    val ownerUuid: UUID?,
    val name: String,
    val description: String,
    val isPublic: Boolean,
    val isOfficial: Boolean,
    val recipe: SuitLoadoutRecipe,
    val createdAt: Instant,
    val updatedAt: Instant
) {
    fun encodeShareCode(): String = SuitLoadoutBlueprintCodec.encode(name, description, recipe)
}

/**
 * Portable `SBP2:` Base64Url + CRC32 codec for player-shared Armory Loadout Blueprints
 * (imported via `/suit bp import <SBP2:...>` and exported via GUI click-to-copy or `/suit bp export`).
 */
object SuitLoadoutBlueprintCodec {
    const val PREFIX: String = "SBP2:"
    const val MAX_ENCODED_LENGTH: Int = 16_384
    const val MAX_NAME_LENGTH: Int = 64
    const val MAX_DESCRIPTION_LENGTH: Int = 200
    private val compactGson = GsonBuilder().disableHtmlEscaping().create()

    fun encode(name: String, description: String = "", recipe: SuitLoadoutRecipe): String {
        val cleanName = name.trim().take(MAX_NAME_LENGTH)
        require(cleanName.isNotEmpty()) { "Blueprint name must not be blank" }
        val cleanDesc = description.trim().take(MAX_DESCRIPTION_LENGTH)

        val root = JsonObject().apply {
            addProperty("v", 2)
            addProperty("name", cleanName)
            if (cleanDesc.isNotEmpty()) addProperty("description", cleanDesc)
            add("recipe", recipe.toJsonObject())
        }
        val jsonBytes = compactGson.toJson(root).toByteArray(StandardCharsets.UTF_8)
        val crc = CRC32().apply { update(jsonBytes) }.value.toInt()
        val payload = ByteBuffer.allocate(4 + jsonBytes.size)
            .putInt(crc)
            .put(jsonBytes)
            .array()
        return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(payload)
    }

    fun decode(encoded: String): DecodedLoadoutBlueprint {
        val trimmed = encoded.trim()
        require(trimmed.length <= MAX_ENCODED_LENGTH) {
            "SBP2 코드가 최대 길이($MAX_ENCODED_LENGTH)를 초과했습니다."
        }
        require(trimmed.startsWith(PREFIX)) { "공유 코드는 '$PREFIX'로 시작해야 합니다." }
        val rawBytes = runCatching {
            Base64.getUrlDecoder().decode(trimmed.removePrefix(PREFIX))
        }.getOrElse { throw IllegalArgumentException("잘못된 Base64Url 인코딩입니다.", it) }

        require(rawBytes.size > 4) { "손상되거나 잘린 SBP2 코드입니다." }
        val buf = ByteBuffer.wrap(rawBytes)
        val expectedCrc = buf.int
        val jsonBytes = ByteArray(rawBytes.size - 4)
        buf.get(jsonBytes)

        val actualCrc = CRC32().apply { update(jsonBytes) }.value.toInt()
        require(expectedCrc == actualCrc) { "SBP2 체크섬(CRC32)이 일치하지 않습니다." }

        val obj = runCatching {
            JsonParser.parseString(String(jsonBytes, StandardCharsets.UTF_8)).asJsonObject
        }.getOrElse { throw IllegalArgumentException("SBP2 내부 JSON 파싱에 실패했습니다.", it) }

        val version = obj.get("v")?.takeIf { !it.isJsonNull }?.asInt ?: 2
        require(version == 2) { "지원하지 않는 SBP2 버전입니다: $version" }

        val name = obj.get("name")?.takeIf { !it.isJsonNull }?.asString?.trim().orEmpty()
        require(name.isNotEmpty() && name.length <= MAX_NAME_LENGTH) {
            "청사진 이름은 1~$MAX_NAME_LENGTH 자여야 합니다."
        }
        val description = obj.get("description")?.takeIf { !it.isJsonNull }?.asString?.trim().orEmpty()
            .take(MAX_DESCRIPTION_LENGTH)
        val recipeObj = obj.getAsJsonObject("recipe")
            ?: throw IllegalArgumentException("SBP2 코드에 recipe 항목이 없습니다.")
        val recipe = SuitLoadoutRecipe.fromJsonObject(recipeObj)

        return DecodedLoadoutBlueprint(name = name, description = description, recipe = recipe)
    }
}

/**
 * PostgreSQL persistence for personal & public/official Armory Loadout Blueprints (`suit_loadout_blueprints`).
 * Always called from `SuitCoreRuntime.ioScope` (`INV-THR-001`) with SQL ownership predicates (`INV-CNC-004`).
 */
class SuitLoadoutBlueprintService(private val db: DatabaseHandle) {

    suspend fun createBlueprint(
        ownerUuid: UUID,
        name: String,
        description: String = "",
        recipe: SuitLoadoutRecipe,
        isPublic: Boolean = false
    ): SuitLoadoutBlueprintRecord {
        val cleanName = name.trim()
        require(cleanName.isNotEmpty() && cleanName.length <= SuitLoadoutBlueprintCodec.MAX_NAME_LENGTH) {
            "청사진 이름은 1~${SuitLoadoutBlueprintCodec.MAX_NAME_LENGTH}자여야 합니다."
        }
        val cleanDesc = description.trim().take(SuitLoadoutBlueprintCodec.MAX_DESCRIPTION_LENGTH)
        val id = UUID.randomUUID()
        val recipeJson = recipe.toJson()

        return db.dbQuery {
            val conn = jdbcConnection()
            SuitEconomyApi.ensureUserRow(conn, ownerUuid)
            // Lock user row to serialize per-player blueprint cap cleanly under global lock DAG (users first).
            conn.prepareStatement("SELECT uuid FROM users WHERE uuid = ? FOR NO KEY UPDATE").use { stmt ->
                stmt.setObject(1, ownerUuid)
                stmt.executeQuery().close()
            }
            val currentCount = conn.prepareStatement(
                "SELECT COUNT(*) FROM suit_loadout_blueprints WHERE owner_uuid = ?"
            ).use { stmt ->
                stmt.setObject(1, ownerUuid)
                stmt.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
            }
            require(currentCount < MAX_BLUEPRINTS_PER_PLAYER) {
                "개인 청사진 저장 한도(${MAX_BLUEPRINTS_PER_PLAYER}개)에 도달했습니다. 기존 청사진을 삭제하세요."
            }
            conn.prepareStatement(
                """
                INSERT INTO suit_loadout_blueprints (
                    blueprint_id, owner_uuid, name, description, is_public, is_official, recipe_json
                ) VALUES (?, ?, ?, ?, ?, FALSE, ?::jsonb)
                RETURNING blueprint_id, owner_uuid, name, description, is_public, is_official, recipe_json, created_at, updated_at
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, id)
                stmt.setObject(2, ownerUuid)
                stmt.setString(3, cleanName)
                stmt.setString(4, cleanDesc)
                stmt.setBoolean(5, isPublic)
                stmt.setString(6, recipeJson)
                stmt.executeQuery().use { rs ->
                    check(rs.next()) { "INSERT suit_loadout_blueprints returned no row" }
                    rs.toRecord()
                }
            }
        }
    }

    suspend fun listOwnedBlueprints(ownerUuid: UUID, limit: Int = 100): List<SuitLoadoutBlueprintRecord> =
        db.readOnlyJdbc { conn ->
            conn.prepareStatement(
                """
                SELECT blueprint_id, owner_uuid, name, description, is_public, is_official, recipe_json, created_at, updated_at
                FROM suit_loadout_blueprints
                WHERE owner_uuid = ?
                ORDER BY updated_at DESC, name ASC
                LIMIT ?
                """.trimIndent()
            ).use { stmt ->
                stmt.setObject(1, ownerUuid)
                stmt.setInt(2, limit.coerceIn(1, 200))
                stmt.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            runCatching { rs.toRecord() }.getOrNull()?.let { add(it) }
                        }
                    }
                }
            }
        }

    suspend fun listPublicBlueprints(limit: Int = 100): List<SuitLoadoutBlueprintRecord> =
        db.readOnlyJdbc { conn ->
            conn.prepareStatement(
                """
                SELECT blueprint_id, owner_uuid, name, description, is_public, is_official, recipe_json, created_at, updated_at
                FROM suit_loadout_blueprints
                WHERE is_public = TRUE
                ORDER BY is_official DESC, updated_at DESC, name ASC
                LIMIT ?
                """.trimIndent()
            ).use { stmt ->
                stmt.setInt(1, limit.coerceIn(1, 200))
                stmt.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            runCatching { rs.toRecord() }.getOrNull()?.let { add(it) }
                        }
                    }
                }
            }
        }

    suspend fun findAccessibleBlueprint(actorUuid: UUID, query: String): SuitLoadoutBlueprintRecord? {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return null
        val parsedUuid = runCatching { UUID.fromString(trimmed) }.getOrNull()
        return db.readOnlyJdbc { conn ->
            if (parsedUuid != null) {
                conn.prepareStatement(
                    """
                    SELECT blueprint_id, owner_uuid, name, description, is_public, is_official, recipe_json, created_at, updated_at
                    FROM suit_loadout_blueprints
                    WHERE blueprint_id = ? AND (owner_uuid = ? OR is_public = TRUE)
                    LIMIT 1
                    """.trimIndent()
                ).use { stmt ->
                    stmt.setObject(1, parsedUuid)
                    stmt.setObject(2, actorUuid)
                    stmt.executeQuery().use { rs -> if (rs.next()) runCatching { rs.toRecord() }.getOrNull() else null }
                }
            } else {
                conn.prepareStatement(
                    """
                    SELECT blueprint_id, owner_uuid, name, description, is_public, is_official, recipe_json, created_at, updated_at
                    FROM suit_loadout_blueprints
                    WHERE LOWER(name) = LOWER(?) AND (owner_uuid = ? OR is_public = TRUE)
                    ORDER BY (owner_uuid = ?) DESC, is_official DESC, updated_at DESC
                    LIMIT 1
                    """.trimIndent()
                ).use { stmt ->
                    stmt.setString(1, trimmed)
                    stmt.setObject(2, actorUuid)
                    stmt.setObject(3, actorUuid)
                    stmt.executeQuery().use { rs -> if (rs.next()) runCatching { rs.toRecord() }.getOrNull() else null }
                }
            }
        }
    }

    suspend fun togglePublic(ownerUuid: UUID, blueprintId: UUID): Boolean? = db.dbQuery {
        val conn = jdbcConnection()
        conn.prepareStatement(
            """
            UPDATE suit_loadout_blueprints
            SET is_public = NOT is_public, updated_at = NOW()
            WHERE blueprint_id = ? AND owner_uuid = ? AND is_official = FALSE
            RETURNING is_public
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, blueprintId)
            stmt.setObject(2, ownerUuid)
            stmt.executeQuery().use { rs -> if (rs.next()) rs.getBoolean("is_public") else null }
        }
    }

    suspend fun deleteBlueprint(ownerUuid: UUID, blueprintId: UUID): Boolean = db.dbQuery {
        val conn = jdbcConnection()
        conn.prepareStatement(
            """
            DELETE FROM suit_loadout_blueprints
            WHERE blueprint_id = ? AND owner_uuid = ? AND is_official = FALSE
            """.trimIndent()
        ).use { stmt ->
            stmt.setObject(1, blueprintId)
            stmt.setObject(2, ownerUuid)
            stmt.executeUpdate() > 0
        }
    }

    private fun ResultSet.toRecord(): SuitLoadoutBlueprintRecord = SuitLoadoutBlueprintRecord(
        blueprintId = getObject("blueprint_id", UUID::class.java),
        ownerUuid = getObject("owner_uuid", UUID::class.java),
        name = getString("name"),
        description = getString("description"),
        isPublic = getBoolean("is_public"),
        isOfficial = getBoolean("is_official"),
        recipe = SuitLoadoutRecipe.fromJson(getString("recipe_json")),
        createdAt = getTimestamp("created_at").toInstant(),
        updatedAt = getTimestamp("updated_at").toInstant()
    )

    companion object {
        const val MAX_BLUEPRINTS_PER_PLAYER: Int = 50
    }
}
