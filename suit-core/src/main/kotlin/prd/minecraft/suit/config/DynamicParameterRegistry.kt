package prd.minecraft.suit.config

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import prd.minecraft.suit.core.economy.SuitEconomyApi
import prd.minecraft.suit.database.DatabaseHandle
import prd.minecraft.suit.database.jdbcConnection
import java.math.BigDecimal
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

enum class ParameterAccessTier {
    COUNCIL,
    DEV_DEBUG
}

enum class ParameterValueType {
    DOUBLE,
    LONG,
    INT,
    BOOLEAN,
    STRING
}

/**
 * Pure pricing parameters for Bazaar lazy storage fee and trade tax (read lock-free from [SystemParameterSnapshot]).
 */
data class BazaarPricingConfig(
    val storageFeeRatePerHour: Double = 0.0,
    val tradeTaxRate: Double = 0.0
) {
    val storageFeeRatePerHourBd: BigDecimal = BigDecimal.valueOf(storageFeeRatePerHour)
    val tradeTaxRateBd: BigDecimal = BigDecimal.valueOf(tradeTaxRate)

    init {
        require(storageFeeRatePerHour >= 0.0 && storageFeeRatePerHour.isFinite()) {
            "storageFeeRatePerHour must be finite and non-negative"
        }
        require(tradeTaxRate >= 0.0 && tradeTaxRate <= 1.0 && tradeTaxRate.isFinite()) {
            "tradeTaxRate must be finite and in [0.0, 1.0]"
        }
    }

    companion object {
        /** Phase 2 default: 2% basic trade tax. */
        val PHASE2_DEFAULT = BazaarPricingConfig(
            storageFeeRatePerHour = 0.0,
            tradeTaxRate = 0.02
        )
    }
}

/**
 * Virtual Mothership Safezone fallback coordinates (read lock-free from [SystemParameterSnapshot]).
 */
data class MothershipSafezoneConfig(
    val dimensionId: String = "minecraft:overworld",
    val centerX: Double = 0.0,
    val centerZ: Double = 0.0,
    val radius: Double = 64.0,
    val enabled: Boolean = true
) {
    val radiusSquared: Double = radius * radius

    init {
        require(dimensionId.isNotBlank()) { "dimensionId must not be blank" }
        require(centerX.isFinite()) { "centerX must be finite" }
        require(centerZ.isFinite()) { "centerZ must be finite" }
        require(radius >= 0.0 && radius.isFinite()) { "radius must be finite and non-negative" }
        require(radiusSquared.isFinite()) { "radiusSquared must be finite" }
    }
}

/**
 * Per-dimension atmospheric profile decoupled from suit specs.
 * Unregistered dimensions default to vacuum ([VACUUM], rho0 = 0.0).
 */
data class AtmosphereProfile(
    val yBase: Double = 64.0,
    val rho0: Double = 0.0,
    val atmosphereHeight: Double = 256.0
) {
    init {
        require(yBase.isFinite()) { "yBase must be finite" }
        require(rho0 >= 0.0 && rho0.isFinite()) { "rho0 must be finite and non-negative" }
        require(atmosphereHeight > 0.0 && atmosphereHeight.isFinite()) { "atmosphereHeight must be positive and finite" }
    }

    companion object {
        val VACUUM = AtmosphereProfile(yBase = 64.0, rho0 = 0.0, atmosphereHeight = 256.0)
        val OVERWORLD = AtmosphereProfile(yBase = 64.0, rho0 = 1.0, atmosphereHeight = 256.0)
    }
}

data class SystemParameterRecord(
    val paramKey: String,
    val category: String,
    val accessTier: ParameterAccessTier,
    val valueType: ParameterValueType,
    val paramValue: String,
    val minValue: String?,
    val maxValue: String?,
    val description: String,
    val updatedBy: UUID?,
    val updatedAt: Instant
)

data class ParameterAuditRecord(
    val id: Long,
    val paramKey: String,
    val oldValue: String?,
    val newValue: String,
    val actorUuid: UUID?,
    val reason: String,
    val changedAt: Instant
)

/**
 * Immutable lock-free snapshot exposed to 20 TPS server-thread loops (INV-THR-001).
 * Includes [rawValues] so optional future modules (`storage`, `research`, `robotics`) can read
 * typed parameters lock-free without coupling to Core snapshot fields (`ADR-017`).
 */
data class SystemParameterSnapshot(
    val bazaarPricing: BazaarPricingConfig = BazaarPricingConfig.PHASE2_DEFAULT,
    val safezone: MothershipSafezoneConfig = MothershipSafezoneConfig(),
    val defaultAtmosphere: AtmosphereProfile = AtmosphereProfile.VACUUM,
    val dimensionAtmospheres: Map<String, AtmosphereProfile> = mapOf("minecraft:overworld" to AtmosphereProfile.OVERWORLD),
    val maxThrustDensityCap: Double = 1.5,
    val minVerticalBoostOffset: Double = 0.35,
    val sneakJumpCooldownMs: Long = 600L,
    val hudIntervalTicks: Int = 10,
    val staleThresholdMinutes: Long = 5L,
    val staleCheckIntervalMs: Long = 15L * 60L * 1000L,
    val armoryDefaultTuningFeeCoins: Long = 500L,
    val armoryRequireZone: Boolean = false,
    val deathPartDropRate: Double = 1.0,
    val legacyDirectBuyEnabled: Boolean = false,
    val safezoneProtectBlocks: Boolean = false,
    val shieldCoinPerHp: Long = 10L,
    val rawValues: Map<String, String> = emptyMap()
) {
    init {
        require(maxThrustDensityCap > 0.0 && maxThrustDensityCap.isFinite()) {
            "maxThrustDensityCap must be positive and finite"
        }
        require(minVerticalBoostOffset >= 0.0 && minVerticalBoostOffset.isFinite()) {
            "minVerticalBoostOffset must be non-negative and finite"
        }
        require(sneakJumpCooldownMs > 0L) { "sneakJumpCooldownMs must be positive" }
        require(hudIntervalTicks > 0) { "hudIntervalTicks must be positive" }
        require(staleThresholdMinutes >= 0L) { "staleThresholdMinutes must be non-negative" }
        require(staleCheckIntervalMs >= 1_000L) { "staleCheckIntervalMs must be >= 1000ms" }
        require(armoryDefaultTuningFeeCoins >= 0L) { "armoryDefaultTuningFeeCoins must be non-negative" }
        require(deathPartDropRate in 0.0..1.0 && deathPartDropRate.isFinite()) {
            "deathPartDropRate must be in [0.0, 1.0]"
        }
        require(shieldCoinPerHp >= 0L) { "shieldCoinPerHp must be non-negative" }
    }

    fun atmosphereForDimension(dimensionId: String): AtmosphereProfile =
        dimensionAtmospheres[dimensionId] ?: defaultAtmosphere

    fun rawValueOrNull(key: String): String? = rawValues[key]

    fun doubleOr(key: String, default: Double): Double =
        rawValues[key]?.toDoubleOrNull()?.takeIf { it.isFinite() } ?: default

    fun longOr(key: String, default: Long): Long =
        rawValues[key]?.toLongOrNull() ?: default

    fun intOr(key: String, default: Int): Int =
        rawValues[key]?.toIntOrNull() ?: default

    fun booleanOr(key: String, default: Boolean): Boolean =
        when (rawValues[key]?.lowercase()) {
            "true" -> true
            "false" -> false
            else -> default
        }

    fun stringOr(key: String, default: String): String =
        rawValues[key]?.takeIf { it.isNotBlank() } ?: default

    companion object {
        val DEFAULT = SystemParameterSnapshot()
    }
}

/**
 * PostgreSQL-backed dynamic system & governance parameter registry (`ADR-010`, `ADR-017`).
 */
object DynamicParameterRegistry {
    private data class RegistryState(
        val snapshot: SystemParameterSnapshot,
        val parameters: List<SystemParameterRecord>
    )

    private val defaultState = RegistryState(SystemParameterSnapshot.DEFAULT, emptyList())
    private val stateRef = AtomicReference(defaultState)
    private val snapshotRefreshMutex = Mutex()

    fun snapshot(): SystemParameterSnapshot = stateRef.get().snapshot

    fun listCachedParameters(): List<SystemParameterRecord> = stateRef.get().parameters

    fun resetToDefaults() {
        stateRef.set(defaultState)
    }

    suspend fun loadFromDatabase(db: DatabaseHandle): SystemParameterSnapshot = snapshotRefreshMutex.withLock {
        val rows = db.readOnlyJdbc { conn -> loadAllRows(conn) }
        val built = buildSnapshot(rows)
        stateRef.set(RegistryState(built, rows))
        built
    }

    suspend fun listParameters(db: DatabaseHandle): List<SystemParameterRecord> = db.readOnlyJdbc { conn ->
        loadAllRows(conn)
    }

    suspend fun listAuditLogs(
        db: DatabaseHandle,
        paramKey: String? = null,
        limit: Int = 100,
        includeDevDebug: Boolean = true
    ): List<ParameterAuditRecord> = db.readOnlyJdbc { conn ->
        val boundedLimit = limit.coerceIn(1, 500)
        val sql = when {
            includeDevDebug && paramKey == null ->
                "SELECT * FROM parameter_audit_log ORDER BY changed_at DESC, id DESC LIMIT ?"
            includeDevDebug && paramKey != null ->
                "SELECT * FROM parameter_audit_log WHERE param_key = ? ORDER BY changed_at DESC, id DESC LIMIT ?"
            !includeDevDebug && paramKey == null ->
                """
                SELECT pal.*
                FROM parameter_audit_log pal
                JOIN system_parameters sp ON sp.param_key = pal.param_key
                WHERE sp.access_tier <> 'DEV_DEBUG'
                ORDER BY pal.changed_at DESC, pal.id DESC
                LIMIT ?
                """.trimIndent()
            else ->
                """
                SELECT pal.*
                FROM parameter_audit_log pal
                JOIN system_parameters sp ON sp.param_key = pal.param_key
                WHERE pal.param_key = ? AND sp.access_tier <> 'DEV_DEBUG'
                ORDER BY pal.changed_at DESC, pal.id DESC
                LIMIT ?
                """.trimIndent()
        }
        conn.prepareStatement(sql).use { stmt ->
            if (paramKey != null) {
                stmt.setString(1, paramKey)
                stmt.setInt(2, boundedLimit)
            } else {
                stmt.setInt(1, boundedLimit)
            }
            stmt.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) add(rs.toAuditRecord())
                }
            }
        }
    }

    suspend fun updateParameter(
        db: DatabaseHandle,
        paramKey: String,
        newValue: String,
        actorUuid: UUID? = null,
        reason: String = "manual update",
        allowedTiers: Set<ParameterAccessTier>? = null
    ): SystemParameterRecord = snapshotRefreshMutex.withLock {
        val (updatedRecord, allRows, nextSnapshot) = db.dbQuery {
            val conn = jdbc()
            // Preserve global lock DAG: touch users before locking child table rows (BUG-10-D).
            if (actorUuid != null) {
                ensureUserRow(conn, actorUuid)
            }
            val existing = lockParameterRow(conn, paramKey)
                ?: throw IllegalArgumentException("Unknown system parameter: $paramKey")

            if (allowedTiers != null && existing.accessTier !in allowedTiers) {
                throw IllegalArgumentException(
                    "Insufficient permission to modify ${existing.accessTier} parameter '$paramKey'"
                )
            }

            validateValueAgainstConstraints(
                paramKey = paramKey,
                valueType = existing.valueType,
                rawValue = newValue,
                minValue = existing.minValue,
                maxValue = existing.maxValue
            )

            val updated = conn.prepareStatement(
                """
                UPDATE system_parameters
                SET param_value = ?, updated_by = ?, updated_at = NOW()
                WHERE param_key = ?
                RETURNING *
                """.trimIndent()
            ).use { stmt ->
                stmt.setString(1, newValue)
                stmt.setObject(2, actorUuid)
                stmt.setString(3, paramKey)
                stmt.executeQuery().use { rs ->
                    check(rs.next()) { "Failed to update system_parameters row for $paramKey" }
                    rs.toParameterRecord()
                }
            }

            val latestRows = loadAllRows(conn)
            val candidateSnapshot = buildSnapshot(latestRows)

            insertAuditLog(
                conn = conn,
                paramKey = paramKey,
                oldValue = existing.paramValue,
                newValue = newValue,
                actorUuid = actorUuid,
                reason = reason.ifBlank { "manual update" }.take(256)
            )

            Triple(updated, latestRows, candidateSnapshot)
        }

        stateRef.set(RegistryState(nextSnapshot, allRows))
        updatedRecord
    }

    /**
     * Atomically validates and updates multiple [system_parameters] rows inside an existing JDBC transaction
     * in canonical key order (`INV-MOD-003`, `INV-MSH-002`). Caller must call [loadFromDatabase] after commit.
     */
    fun updateParametersBatchInConnection(
        conn: Connection,
        updates: Map<String, String>,
        actorUuid: UUID? = null,
        reason: String = "council law review",
        allowedTiers: Set<ParameterAccessTier>? = null
    ): List<SystemParameterRecord> {
        require(updates.isNotEmpty()) { "updates must not be empty" }
        if (actorUuid != null) {
            ensureUserRow(conn, actorUuid)
        }
        val cleanReason = reason.ifBlank { "council law review" }.take(256)
        val sortedKeys = updates.keys.sorted()
        val updatedRecords = ArrayList<SystemParameterRecord>(sortedKeys.size)
        for (paramKey in sortedKeys) {
            val newValue = updates.getValue(paramKey)
            val existing = lockParameterRow(conn, paramKey)
                ?: throw IllegalArgumentException("Unknown system parameter: $paramKey")
            if (allowedTiers != null && existing.accessTier !in allowedTiers) {
                throw IllegalArgumentException(
                    "Insufficient permission to modify ${existing.accessTier} parameter '$paramKey'"
                )
            }
            validateValueAgainstConstraints(
                paramKey = paramKey,
                valueType = existing.valueType,
                rawValue = newValue,
                minValue = existing.minValue,
                maxValue = existing.maxValue
            )
            val updated = conn.prepareStatement(
                """
                UPDATE system_parameters
                SET param_value = ?, updated_by = ?, updated_at = NOW()
                WHERE param_key = ?
                RETURNING *
                """.trimIndent()
            ).use { stmt ->
                stmt.setString(1, newValue)
                stmt.setObject(2, actorUuid)
                stmt.setString(3, paramKey)
                stmt.executeQuery().use { rs ->
                    check(rs.next()) { "Failed to update system_parameters row for $paramKey" }
                    rs.toParameterRecord()
                }
            }
            insertAuditLog(
                conn = conn,
                paramKey = paramKey,
                oldValue = existing.paramValue,
                newValue = newValue,
                actorUuid = actorUuid,
                reason = cleanReason
            )
            updatedRecords.add(updated)
        }
        return updatedRecords
    }

    suspend fun upsertParameter(
        db: DatabaseHandle,
        paramKey: String,
        category: String,
        accessTier: ParameterAccessTier,
        valueType: ParameterValueType,
        paramValue: String,
        minValue: String? = null,
        maxValue: String? = null,
        description: String = "",
        actorUuid: UUID? = null,
        reason: String = "upsert"
    ): SystemParameterRecord = snapshotRefreshMutex.withLock {
        require(paramKey.isNotBlank()) { "paramKey must not be blank" }
        validateValueAgainstConstraints(paramKey, valueType, paramValue, minValue, maxValue)

        val (saved, allRows, nextSnapshot) = db.dbQuery {
            val conn = jdbc()
            // Preserve global lock DAG: touch users before locking child table rows (BUG-10-D).
            if (actorUuid != null) {
                ensureUserRow(conn, actorUuid)
            }
            val existing = lockParameterRow(conn, paramKey)

            val savedRecord = conn.prepareStatement(
                """
                INSERT INTO system_parameters (
                    param_key, category, access_tier, value_type, param_value,
                    min_value, max_value, description, updated_by, updated_at
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, NOW())
                ON CONFLICT (param_key) DO UPDATE
                    SET category = EXCLUDED.category,
                        access_tier = EXCLUDED.access_tier,
                        value_type = EXCLUDED.value_type,
                        param_value = EXCLUDED.param_value,
                        min_value = EXCLUDED.min_value,
                        max_value = EXCLUDED.max_value,
                        description = EXCLUDED.description,
                        updated_by = EXCLUDED.updated_by,
                        updated_at = NOW()
                RETURNING *
                """.trimIndent()
            ).use { stmt ->
                stmt.setString(1, paramKey)
                stmt.setString(2, category)
                stmt.setString(3, accessTier.name)
                stmt.setString(4, valueType.name)
                stmt.setString(5, paramValue)
                stmt.setString(6, minValue)
                stmt.setString(7, maxValue)
                stmt.setString(8, description)
                stmt.setObject(9, actorUuid)
                stmt.executeQuery().use { rs ->
                    check(rs.next()) { "Failed to upsert system_parameters row for $paramKey" }
                    rs.toParameterRecord()
                }
            }

            val latestRows = loadAllRows(conn)
            val candidateSnapshot = buildSnapshot(latestRows)

            insertAuditLog(
                conn = conn,
                paramKey = paramKey,
                oldValue = existing?.paramValue,
                newValue = paramValue,
                actorUuid = actorUuid,
                reason = reason.ifBlank { "upsert" }.take(256)
            )

            Triple(savedRecord, latestRows, candidateSnapshot)
        }

        stateRef.set(RegistryState(nextSnapshot, allRows))
        saved
    }

    fun buildSnapshot(records: List<SystemParameterRecord>): SystemParameterSnapshot {
        val byKey = records.associateBy { it.paramKey }
        val rawMap = records.associate { it.paramKey to it.paramValue }
        fun doubleOr(key: String, fallback: Double): Double =
            byKey[key]?.paramValue?.toDoubleOrNull()?.takeIf { it.isFinite() } ?: fallback

        fun longOr(key: String, fallback: Long): Long =
            byKey[key]?.paramValue?.toLongOrNull() ?: fallback

        fun intOr(key: String, fallback: Int): Int =
            byKey[key]?.paramValue?.toIntOrNull() ?: fallback

        fun boolOr(key: String, fallback: Boolean): Boolean =
            byKey[key]?.paramValue?.lowercase()?.let {
                when (it) {
                    "true" -> true
                    "false" -> false
                    else -> null
                }
            } ?: fallback

        fun stringOr(key: String, fallback: String): String =
            byKey[key]?.paramValue?.takeIf { it.isNotBlank() } ?: fallback

        val pricing = BazaarPricingConfig(
            storageFeeRatePerHour = doubleOr("bazaar.storage_fee_rate_per_hour", BazaarPricingConfig.PHASE2_DEFAULT.storageFeeRatePerHour),
            tradeTaxRate = doubleOr("bazaar.trade_tax_rate", BazaarPricingConfig.PHASE2_DEFAULT.tradeTaxRate)
        )

        val safezone = MothershipSafezoneConfig(
            enabled = boolOr("mothership.safezone.enabled", true),
            dimensionId = stringOr("mothership.safezone.dimension_id", "minecraft:overworld"),
            centerX = doubleOr("mothership.safezone.center_x", 0.0),
            centerZ = doubleOr("mothership.safezone.center_z", 0.0),
            radius = doubleOr("mothership.safezone.radius", 64.0)
        )

        val defaultAtmosphere = AtmosphereProfile(
            yBase = doubleOr("atmosphere.default.y_base", AtmosphereProfile.VACUUM.yBase),
            rho0 = doubleOr("atmosphere.default.rho0", AtmosphereProfile.VACUUM.rho0),
            atmosphereHeight = doubleOr("atmosphere.default.atmosphere_height", AtmosphereProfile.VACUUM.atmosphereHeight)
        )

        val dimFields = mutableMapOf<String, MutableMap<String, Double>>()
        for (rec in records) {
            if (!rec.paramKey.startsWith("atmosphere.")) continue
            val rest = rec.paramKey.removePrefix("atmosphere.")
            val lastDot = rest.lastIndexOf('.')
            if (lastDot <= 0) continue
            val dimId = rest.substring(0, lastDot)
            if (dimId == "default") continue
            val field = rest.substring(lastDot + 1)
            if (field != "y_base" && field != "rho0" && field != "atmosphere_height") continue
            val parsed = rec.paramValue.toDoubleOrNull()
                ?: throw IllegalArgumentException("Invalid numeric atmosphere value for ${rec.paramKey}: ${rec.paramValue}")
            dimFields.getOrPut(dimId) { mutableMapOf() }[field] = parsed
        }

        val atmospheres = mutableMapOf(
            "minecraft:overworld" to AtmosphereProfile.OVERWORLD
        )
        for ((dimId, fields) in dimFields) {
            val base = if (dimId == "minecraft:overworld") AtmosphereProfile.OVERWORLD else defaultAtmosphere
            atmospheres[dimId] = AtmosphereProfile(
                yBase = fields["y_base"] ?: base.yBase,
                rho0 = fields["rho0"] ?: base.rho0,
                atmosphereHeight = fields["atmosphere_height"] ?: base.atmosphereHeight
            )
        }

        return SystemParameterSnapshot(
            bazaarPricing = pricing,
            safezone = safezone,
            defaultAtmosphere = defaultAtmosphere,
            dimensionAtmospheres = atmospheres.toMap(),
            maxThrustDensityCap = doubleOr("physics.impulse.max_thrust_density_cap", 1.5),
            minVerticalBoostOffset = doubleOr("physics.impulse.min_vertical_boost_offset", 0.35),
            sneakJumpCooldownMs = longOr("physics.flight.sneak_cooldown_ms", 600L),
            hudIntervalTicks = intOr("physics.flight.hud_interval_ticks", 10),
            staleThresholdMinutes = longOr("monitor.stale.threshold_minutes", 5L),
            staleCheckIntervalMs = longOr("monitor.stale.check_interval_ms", 15L * 60L * 1000L),
            armoryDefaultTuningFeeCoins = longOr("suit.armory.default_tuning_fee_coins", 500L),
            armoryRequireZone = boolOr("suit.armory.require_zone", false),
            deathPartDropRate = doubleOr("suit.death.part_drop_rate", 1.0),
            legacyDirectBuyEnabled = boolOr("suit.legacy_direct_buy_enabled", false),
            safezoneProtectBlocks = boolOr("mothership.safezone.protect_blocks", false),
            shieldCoinPerHp = longOr("zone.shield.coin_per_hp", 10L),
            rawValues = rawMap
        )
    }

    fun validateValueAgainstConstraints(
        paramKey: String,
        valueType: ParameterValueType,
        rawValue: String,
        minValue: String?,
        maxValue: String?
    ) {
        when (valueType) {
            ParameterValueType.DOUBLE -> {
                val v = rawValue.toDoubleOrNull()
                    ?: throw IllegalArgumentException("$paramKey expects DOUBLE, got '$rawValue'")
                require(v.isFinite()) { "$paramKey must be finite" }
                val min = minValue?.let {
                    val parsed = it.toDoubleOrNull()
                        ?: throw IllegalArgumentException("Malformed DOUBLE min_value '$it' for $paramKey")
                    require(parsed.isFinite()) { "min_value for $paramKey must be finite" }
                    parsed
                }
                val max = maxValue?.let {
                    val parsed = it.toDoubleOrNull()
                        ?: throw IllegalArgumentException("Malformed DOUBLE max_value '$it' for $paramKey")
                    require(parsed.isFinite()) { "max_value for $paramKey must be finite" }
                    parsed
                }
                if (min != null && max != null) {
                    require(min <= max) { "Inverted bounds for $paramKey: min=$min > max=$max" }
                }
                min?.let { require(v >= it) { "$paramKey=$v is below minimum $it" } }
                max?.let { require(v <= it) { "$paramKey=$v exceeds maximum $it" } }
            }

            ParameterValueType.LONG -> {
                val v = rawValue.toLongOrNull()
                    ?: throw IllegalArgumentException("$paramKey expects LONG, got '$rawValue'")
                val min = minValue?.let {
                    it.toLongOrNull() ?: throw IllegalArgumentException("Malformed LONG min_value '$it' for $paramKey")
                }
                val max = maxValue?.let {
                    it.toLongOrNull() ?: throw IllegalArgumentException("Malformed LONG max_value '$it' for $paramKey")
                }
                if (min != null && max != null) {
                    require(min <= max) { "Inverted bounds for $paramKey: min=$min > max=$max" }
                }
                min?.let { require(v >= it) { "$paramKey=$v is below minimum $it" } }
                max?.let { require(v <= it) { "$paramKey=$v exceeds maximum $it" } }
            }

            ParameterValueType.INT -> {
                val v = rawValue.toIntOrNull()
                    ?: throw IllegalArgumentException("$paramKey expects INT, got '$rawValue'")
                val min = minValue?.let {
                    it.toIntOrNull() ?: throw IllegalArgumentException("Malformed INT min_value '$it' for $paramKey")
                }
                val max = maxValue?.let {
                    it.toIntOrNull() ?: throw IllegalArgumentException("Malformed INT max_value '$it' for $paramKey")
                }
                if (min != null && max != null) {
                    require(min <= max) { "Inverted bounds for $paramKey: min=$min > max=$max" }
                }
                min?.let { require(v >= it) { "$paramKey=$v is below minimum $it" } }
                max?.let { require(v <= it) { "$paramKey=$v exceeds maximum $it" } }
            }

            ParameterValueType.BOOLEAN -> {
                val normalized = rawValue.lowercase()
                require(normalized == "true" || normalized == "false") {
                    "$paramKey expects BOOLEAN ('true' or 'false'), got '$rawValue'"
                }
            }

            ParameterValueType.STRING -> {
                require(rawValue.isNotBlank() && rawValue.length <= 256) {
                    "$paramKey STRING value must be non-blank and <= 256 characters"
                }
            }
        }
    }

    private fun org.jetbrains.exposed.v1.jdbc.JdbcTransaction.jdbc(): Connection = jdbcConnection()

    private fun ensureUserRow(conn: Connection, userUuid: UUID) = SuitEconomyApi.ensureUserRow(conn, userUuid)

    private fun loadAllRows(conn: Connection): List<SystemParameterRecord> =
        conn.prepareStatement("SELECT * FROM system_parameters ORDER BY param_key ASC").use { stmt ->
            stmt.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) add(rs.toParameterRecord())
                }
            }
        }

    private fun lockParameterRow(conn: Connection, paramKey: String): SystemParameterRecord? =
        conn.prepareStatement("SELECT * FROM system_parameters WHERE param_key = ? FOR UPDATE").use { stmt ->
            stmt.setString(1, paramKey)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.toParameterRecord() else null
            }
        }

    private fun insertAuditLog(
        conn: Connection,
        paramKey: String,
        oldValue: String?,
        newValue: String,
        actorUuid: UUID?,
        reason: String
    ) {
        conn.prepareStatement(
            """
            INSERT INTO parameter_audit_log (param_key, old_value, new_value, actor_uuid, reason, changed_at)
            VALUES (?, ?, ?, ?, ?, ?)
            """.trimIndent()
        ).use { stmt ->
            stmt.setString(1, paramKey)
            stmt.setString(2, oldValue)
            stmt.setString(3, newValue)
            stmt.setObject(4, actorUuid)
            stmt.setString(5, reason)
            stmt.setTimestamp(6, Timestamp.from(Instant.now()))
            stmt.executeUpdate()
        }
    }

    private fun ResultSet.toParameterRecord(): SystemParameterRecord = SystemParameterRecord(
        paramKey = getString("param_key"),
        category = getString("category"),
        accessTier = ParameterAccessTier.valueOf(getString("access_tier")),
        valueType = ParameterValueType.valueOf(getString("value_type")),
        paramValue = getString("param_value"),
        minValue = getString("min_value"),
        maxValue = getString("max_value"),
        description = getString("description"),
        updatedBy = getObject("updated_by")?.let { it as UUID },
        updatedAt = getTimestamp("updated_at").toInstant()
    )

    private fun ResultSet.toAuditRecord(): ParameterAuditRecord = ParameterAuditRecord(
        id = getLong("id"),
        paramKey = getString("param_key"),
        oldValue = getString("old_value"),
        newValue = getString("new_value"),
        actorUuid = getObject("actor_uuid")?.let { it as UUID },
        reason = getString("reason"),
        changedAt = getTimestamp("changed_at").toInstant()
    )
}
