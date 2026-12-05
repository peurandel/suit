package prd.minecraft.suit.exosuit

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.jdbcConnection
import java.sql.Connection
import java.sql.ResultSet
import java.util.concurrent.atomic.AtomicReference

/**
 * PostgreSQL-backed permanent suit blueprint library (Phase 2.5).
 *
 * Guarantees:
 * - Server thread reads only lock-free [AtomicReference] snapshots (`INV-THR-001`).
 * - Updating or retiring a blueprint in [suit_blueprints] never mutates already-minted suits
 *   whose `baked_spec` was permanently frozen into `CUSTOM_DATA["suit"]` (`INV-SPEC-IMMUTABLE`).
 * - Concurrent refreshes serialize commit + cache publication via [registryRefreshMutex] (`M-9`).
 */
object SuitBlueprintRegistry {
    private val blueprintsRef = AtomicReference(
        mapOf(SuitBlueprint.STANDARD_MK1.blueprintId to SuitBlueprint.STANDARD_MK1)
    )
    private val registryRefreshMutex = Mutex()

    fun resetToDefaults() {
        blueprintsRef.set(mapOf(SuitBlueprint.STANDARD_MK1.blueprintId to SuitBlueprint.STANDARD_MK1))
    }

    fun resolve(blueprintId: String): SuitBlueprint? = blueprintsRef.get()[blueprintId]

    fun resolveOrDefault(blueprintId: String): SuitBlueprint =
        blueprintsRef.get()[blueprintId] ?: defaultStandardBlueprint()

    fun defaultStandardBlueprint(): SuitBlueprint =
        blueprintsRef.get()[SuitBlueprint.STANDARD_MK1.blueprintId] ?: SuitBlueprint.STANDARD_MK1

    fun defaultStandardMk1Spec(): SuitMk1Spec =
        defaultStandardBlueprint().toMk1CompatibilitySpec()

    fun listCached(): List<SuitBlueprint> = blueprintsRef.get().values.toList()

    suspend fun loadFromDatabase(db: DatabaseHandle): Map<String, SuitBlueprint> = registryRefreshMutex.withLock {
        val loaded = db.dbQuery { loadAllMap(jdbc()) }
        val withFallback = loaded.ifEmpty {
            mapOf(SuitBlueprint.STANDARD_MK1.blueprintId to SuitBlueprint.STANDARD_MK1)
        }
        blueprintsRef.set(withFallback)
        withFallback
    }

    suspend fun registerOrUpdateBlueprint(db: DatabaseHandle, blueprint: SuitBlueprint): SuitBlueprint =
        registryRefreshMutex.withLock {
            val (saved, updatedMap) = db.dbQuery {
                val conn = jdbc()
                val existing = lockBlueprintRow(conn, blueprint.blueprintId)
                val nextRevision = if (existing == null) blueprint.revision else maxOf(existing.revision + 1, blueprint.revision)
                val normalized = blueprint.copy(revision = nextRevision)
                val specJson = SuitBlueprintCodec.toSpecJson(normalized)
                val encoded = SuitBlueprintCodec.encode(normalized)

                val persisted = conn.prepareStatement(
                    """
                    INSERT INTO suit_blueprints (
                        blueprint_id, revision, display_name, purchase_price, spec_json, encoded_blueprint, active, created_at, updated_at
                    )
                    VALUES (?, ?, ?, ?, ?::jsonb, ?, ?, NOW(), NOW())
                    ON CONFLICT (blueprint_id) DO UPDATE
                        SET revision = GREATEST(suit_blueprints.revision + 1, EXCLUDED.revision),
                            display_name = EXCLUDED.display_name,
                            purchase_price = EXCLUDED.purchase_price,
                            spec_json = EXCLUDED.spec_json,
                            encoded_blueprint = EXCLUDED.encoded_blueprint,
                            active = EXCLUDED.active,
                            updated_at = NOW()
                    RETURNING *
                    """.trimIndent()
                ).use { stmt ->
                    stmt.setString(1, normalized.blueprintId)
                    stmt.setInt(2, normalized.revision)
                    stmt.setString(3, normalized.displayName)
                    stmt.setLong(4, normalized.purchasePrice)
                    stmt.setString(5, specJson)
                    stmt.setString(6, encoded)
                    stmt.setBoolean(7, normalized.active)
                    stmt.executeQuery().use { rs ->
                        check(rs.next()) { "Expected RETURNING row from suit_blueprints upsert" }
                        rs.toBlueprint()
                    }
                }

                persisted to loadAllMap(conn)
            }

            blueprintsRef.set(updatedMap)
            saved
        }

    suspend fun importEncodedBlueprint(db: DatabaseHandle, encoded: String): SuitBlueprint {
        val decoded = SuitBlueprintCodec.decode(encoded, active = true)
        return registerOrUpdateBlueprint(db, decoded)
    }

    suspend fun exportEncodedBlueprint(db: DatabaseHandle, blueprintId: String): String? {
        val blueprint = db.dbQuery {
            jdbc().prepareStatement("SELECT * FROM suit_blueprints WHERE blueprint_id = ?").use { stmt ->
                stmt.setString(1, blueprintId)
                stmt.executeQuery().use { rs ->
                    if (rs.next()) rs.toBlueprint() else null
                }
            }
        } ?: return null
        return SuitBlueprintCodec.encode(blueprint)
    }

    suspend fun retireBlueprint(db: DatabaseHandle, blueprintId: String): Boolean = registryRefreshMutex.withLock {
        val (changed, updatedMap) = db.dbQuery {
            val conn = jdbc()
            val updated = conn.prepareStatement(
                "UPDATE suit_blueprints SET active = FALSE, updated_at = NOW() WHERE blueprint_id = ? AND active = TRUE"
            ).use { stmt ->
                stmt.setString(1, blueprintId)
                stmt.executeUpdate() > 0
            }
            updated to loadAllMap(conn)
        }
        blueprintsRef.set(updatedMap)
        changed
    }

    private fun org.jetbrains.exposed.v1.jdbc.JdbcTransaction.jdbc(): Connection = jdbcConnection()

    private fun loadAllMap(conn: Connection): Map<String, SuitBlueprint> =
        conn.prepareStatement("SELECT * FROM suit_blueprints ORDER BY blueprint_id ASC").use { stmt ->
            stmt.executeQuery().use { rs ->
                buildMap {
                    while (rs.next()) {
                        val rowId = runCatching { rs.getString("blueprint_id") }.getOrDefault("<unknown>")
                        val bp = runCatching { rs.toBlueprint() }.onFailure { ex ->
                            SuitCoreRuntime.logger.error("Skipping malformed suit_blueprints row '{}'", rowId, ex)
                        }.getOrNull() ?: continue
                        put(bp.blueprintId, bp)
                    }
                }
            }
        }

    private fun lockBlueprintRow(conn: Connection, blueprintId: String): SuitBlueprint? =
        conn.prepareStatement("SELECT * FROM suit_blueprints WHERE blueprint_id = ? FOR UPDATE").use { stmt ->
            stmt.setString(1, blueprintId)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.toBlueprint() else null
            }
        }

    private fun ResultSet.toBlueprint(): SuitBlueprint {
        val active = getBoolean("active")
        val encoded = getString("encoded_blueprint")
        val specJson = getString("spec_json")
        val parsed = if (encoded.startsWith(SuitBlueprintCodec.PREFIX) && encoded != "SBP1:SEED_V4_STANDARD_MK1") {
            runCatching { SuitBlueprintCodec.decode(encoded, active = active) }
                .getOrElse { SuitBlueprintCodec.fromSpecJson(specJson, active = active) }
        } else {
            SuitBlueprintCodec.fromSpecJson(specJson, active = active)
        }
        return parsed.copy(
            blueprintId = getString("blueprint_id"),
            revision = getInt("revision"),
            displayName = getString("display_name"),
            purchasePrice = getLong("purchase_price"),
            active = active
        )
    }
}
