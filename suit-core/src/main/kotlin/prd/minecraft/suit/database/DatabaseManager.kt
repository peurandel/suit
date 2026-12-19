package prd.minecraft.suit.database

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.flywaydb.core.Flyway
import org.flywaydb.core.api.configuration.FluentConfiguration
import org.slf4j.LoggerFactory
import prd.minecraft.suit.core.SuitCoreRuntime
import prd.minecraft.suit.core.module.ModuleMigrationSpec
import prd.minecraft.suit.core.module.SuitModuleRegistry
import prd.minecraft.suit.thread.ServerSessionGuard
import java.io.Closeable
import java.sql.Connection
import java.sql.SQLException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.sql.DataSource

/**
 * One-time idempotent bridge upgrading existing legacy single-history (`flyway_schema_history` V1..V8_4)
 * databases to per-module Flyway history tables (`flyway_history_<module>`) without touching data (`ADR-017`, `INV-MOD-002`).
 */
object LegacyFlywayMigrationBridge {
    private val logger = LoggerFactory.getLogger(LegacyFlywayMigrationBridge::class.java)
    const val REQUIRED_LEGACY_VERSION: String = "8.4"
    const val LEGACY_HISTORY_TABLE: String = "flyway_schema_history"

    fun baselineLegacyModulesIfNeeded(
        dataSource: DataSource,
        schema: String?,
        specs: List<ModuleMigrationSpec>
    ): Int {
        val (targetSchema, specsToBaseline) = dataSource.connection.use { conn ->
            val resolvedSchema = resolveTargetSchema(conn, schema)
            if (!tableExists(conn, resolvedSchema, LEGACY_HISTORY_TABLE)) {
                if (!conn.autoCommit) conn.commit()
                return 0
            }

            val pendingLegacySpecs = specs.filter { spec ->
                spec.legacyBaselineVersion != null &&
                    !tableExists(conn, resolvedSchema, spec.historyTable)
            }
            if (pendingLegacySpecs.isEmpty()) {
                if (!conn.autoCommit) conn.commit()
                return 0
            }

            if (hasFailedLegacyMigrations(conn, resolvedSchema)) {
                throw IllegalStateException(
                    "Legacy '$LEGACY_HISTORY_TABLE' in schema '$resolvedSchema' contains failed migration row(s) (success = FALSE); " +
                        "aborting per-module Flyway bridge fail-closed to prevent schema corruption."
                )
            }

            if (!hasLegacyVersionApplied(conn, resolvedSchema, REQUIRED_LEGACY_VERSION)) {
                throw IllegalStateException(
                    "Legacy '$LEGACY_HISTORY_TABLE' detected in schema '$resolvedSchema' without completed version $REQUIRED_LEGACY_VERSION; " +
                        "aborting per-module Flyway bridge fail-closed to prevent schema corruption."
                )
            }

            val eligible = mutableListOf<ModuleMigrationSpec>()
            for (spec in pendingLegacySpecs) {
                if (spec.requiredLegacyTables.isEmpty()) continue
                val presentTables = spec.requiredLegacyTables.filter { tbl -> tableExists(conn, resolvedSchema, tbl) }
                when (presentTables.size) {
                    0 -> {
                        // Module tables were not part of the legacy schema (e.g. newly added optional JAR):
                        // let normal Flyway migrate() execute V1 forward cleanly.
                    }
                    spec.requiredLegacyTables.size -> eligible.add(spec)
                    else -> {
                        val missingTables = spec.requiredLegacyTables.filterNot { it in presentTables }
                        throw IllegalStateException(
                            "Partial legacy schema detected for module '${spec.moduleId}' in schema '$resolvedSchema' " +
                                "(present=$presentTables, missing=$missingTables); aborting per-module Flyway bridge fail-closed."
                        )
                    }
                }
            }
            if (!conn.autoCommit) conn.commit()
            resolvedSchema to eligible
        }

        // Run Flyway.baseline() AFTER releasing the inspection connection so small HikariCP pools (e.g. maxPoolSize=1) never deadlock.
        var baselined = 0
        for (spec in specsToBaseline) {
            val baselineVersion = spec.legacyBaselineVersion!!
            val flyway = configureModuleFlyway(dataSource, schema, spec)
                .baselineVersion(baselineVersion)
                .baselineDescription("Baselined from legacy $LEGACY_HISTORY_TABLE V$REQUIRED_LEGACY_VERSION")
                .load()
            flyway.baseline()
            baselined++
            logger.info(
                "LegacyFlywayMigrationBridge baselined module '{}' table '{}' at V{} (schema={})",
                spec.moduleId,
                spec.historyTable,
                baselineVersion,
                targetSchema
            )
        }
        return baselined
    }

    internal fun configureModuleFlyway(
        dataSource: DataSource,
        schema: String?,
        spec: ModuleMigrationSpec
    ): FluentConfiguration {
        val cfg = Flyway.configure()
            .dataSource(dataSource)
            .table(spec.historyTable)
            .locations(spec.location)
            // Independent per-module history tables share one PostgreSQL schema; baseline at V0
            // when a module's history table is first created on a schema already populated by suit-core,
            // so V1..Vn execute cleanly while LegacyFlywayMigrationBridge handles legacy V8.4 schemas first.
            .baselineOnMigrate(true)
            .baselineVersion("0")
        if (!schema.isNullOrBlank()) {
            cfg.schemas(schema)
                .defaultSchema(schema)
                .createSchemas(true)
        }
        return cfg
    }

    private fun resolveTargetSchema(conn: Connection, configuredSchema: String?): String {
        if (!configuredSchema.isNullOrBlank()) return configuredSchema
        conn.createStatement().use { stmt ->
            stmt.executeQuery("SELECT current_schema()").use { rs ->
                return if (rs.next()) rs.getString(1) ?: "public" else "public"
            }
        }
    }

    private fun tableExists(conn: Connection, schema: String, tableName: String): Boolean {
        conn.prepareStatement(
            """
            SELECT 1
            FROM information_schema.tables
            WHERE table_schema = ? AND table_name = ?
            LIMIT 1
            """.trimIndent()
        ).use { stmt ->
            stmt.setString(1, schema)
            stmt.setString(2, tableName)
            stmt.executeQuery().use { rs -> return rs.next() }
        }
    }

    private fun hasFailedLegacyMigrations(conn: Connection, schema: String): Boolean {
        val qualified = "\"${schema.replace("\"", "\"\"")}\".\"$LEGACY_HISTORY_TABLE\""
        conn.prepareStatement(
            "SELECT 1 FROM $qualified WHERE success = FALSE LIMIT 1"
        ).use { stmt ->
            stmt.executeQuery().use { rs -> return rs.next() }
        }
    }

    private fun hasLegacyVersionApplied(conn: Connection, schema: String, version: String): Boolean {
        val qualified = "\"${schema.replace("\"", "\"\"")}\".\"$LEGACY_HISTORY_TABLE\""
        conn.prepareStatement(
            "SELECT 1 FROM $qualified WHERE version = ? AND success = TRUE LIMIT 1"
        ).use { stmt ->
            stmt.setString(1, version)
            stmt.executeQuery().use { rs -> return rs.next() }
        }
    }
}

/**
 * Receiver of [DatabaseHandle.dbQuery]: one pooled JDBC connection inside a single READ COMMITTED transaction.
 * Calling [rollback] immediately rolls back everything written so far and skips the trailing `commit()` when the block returns.
 */
class SuitTransaction internal constructor(val connection: Connection) {
    internal var rolledBack: Boolean = false
        private set

    fun rollback() {
        connection.rollback()
        rolledBack = true
    }
}

/**
 * Owns a PostgreSQL HikariCP pool, per-module Flyway migration lifecycle (`ADR-017`), and plain JDBC transactions (`ADR-007`, `ADR-025`).
 */
class DatabaseHandle private constructor(
    private val dataSource: HikariDataSource,
    private val readDataSource: HikariDataSource,
    val schema: String?,
    private val slowQueryThresholdMs: Long
) : Closeable {
    private val open = AtomicBoolean(true)

    val isOpen: Boolean
        get() = open.get() && !dataSource.isClosed && !readDataSource.isClosed

    /**
     * Executes a database transaction on Dispatchers.IO (`INV-THR-001`).
     * Commits on normal return (unless [SuitTransaction.rollback] was called), rolls back on any exception,
     * and retries pre-commit transient PostgreSQL serialization failures (`SQLState 40001`) up to [MAX_TX_ATTEMPTS] times.
     */
    suspend fun <T> dbQuery(block: SuitTransaction.() -> T): T {
        ServerSessionGuard.checkNotOnBoundServerThread("DatabaseHandle.dbQuery")
        checkNotNestedTransaction("DatabaseHandle.dbQuery")
        return withContext(Dispatchers.IO) {
            check(isOpen) { "DatabaseHandle is closed" }
            observeQuery("dbQuery") {
                executeWithRetry({ dataSource.connection }, block)
            }
        }
    }

    /**
     * Executes a single read-only JDBC query on Dispatchers.IO via the same-primary read bulkhead pool
     * without dbQuery BEGIN/COMMIT round-trips (`OPT-04`, `INV-THR-001`, `A-04`).
     */
    suspend fun <T> readOnlyJdbc(block: (Connection) -> T): T {
        ServerSessionGuard.checkNotOnBoundServerThread("DatabaseHandle.readOnlyJdbc")
        checkNotNestedTransaction("DatabaseHandle.readOnlyJdbc")
        return withContext(Dispatchers.IO) {
            check(isOpen) { "DatabaseHandle is closed" }
            observeQuery("readOnlyJdbc") {
                readDataSource.connection.use { conn ->
                    val prevAutoCommit = conn.autoCommit
                    if (!prevAutoCommit) {
                        conn.autoCommit = true
                    }
                    try {
                        block(conn)
                    } finally {
                        if (!prevAutoCommit && !conn.isClosed) {
                            conn.autoCommit = false
                        }
                    }
                }
            }
        }
    }

    /**
     * Executes multi-statement snapshot reads on Dispatchers.IO under a single `REPEATABLE READ READ ONLY`
     * transaction via the same-primary read bulkhead pool (`INV-THR-001`, `A-04`).
     */
    // shortcut: same-primary bulkhead only; do NOT point at async read replica without splitting primaryRead (C-04/checkFresh) vs replicaSafeRead
    suspend fun <T> readOnlyRepeatableReadJdbc(block: (Connection) -> T): T {
        ServerSessionGuard.checkNotOnBoundServerThread("DatabaseHandle.readOnlyRepeatableReadJdbc")
        checkNotNestedTransaction("DatabaseHandle.readOnlyRepeatableReadJdbc")
        return withContext(Dispatchers.IO) {
            check(isOpen) { "DatabaseHandle is closed" }
            observeQuery("readOnlyRepeatableReadJdbc") {
                readDataSource.connection.use { conn ->
                    conn.autoCommit = false
                    try {
                        conn.createStatement().use { stmt ->
                            stmt.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY")
                        }
                        val result = block(conn)
                        conn.commit()
                        result
                    } catch (ex: Throwable) {
                        try {
                            if (!conn.isClosed) conn.rollback()
                        } catch (rbEx: Throwable) {
                            ex.addSuppressed(rbEx)
                        }
                        throw ex
                    } finally {
                        try {
                            if (!conn.isClosed && !conn.autoCommit) conn.autoCommit = true
                        } catch (_: SQLException) {
                            // Connection is broken; HikariCP evicts it on close/return.
                        }
                    }
                }
            }
        }
    }

    private inline fun <T> observeQuery(operation: String, block: () -> T): T {
        val startNs = System.nanoTime()
        try {
            val result = block()
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            if (elapsedMs >= slowQueryThresholdMs) {
                prd.minecraft.suit.core.persistence.SuitMetricsRegistry.recordSlowQuery(
                    operation = operation,
                    elapsedMs = elapsedMs,
                    thresholdMs = slowQueryThresholdMs
                )
            }
            return result
        } catch (ex: Throwable) {
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            when {
                isPostgresDeadlock(ex) ->
                    prd.minecraft.suit.core.persistence.SuitMetricsRegistry.recordDbDeadlock(operation, elapsedMs, ex.message)
                isPostgresQueryCanceled(ex) ->
                    prd.minecraft.suit.core.persistence.SuitMetricsRegistry.recordDbTimeout(operation, elapsedMs, ex.message)
                elapsedMs >= slowQueryThresholdMs && ex !is kotlinx.coroutines.CancellationException ->
                    prd.minecraft.suit.core.persistence.SuitMetricsRegistry.recordSlowQuery(
                        operation = operation,
                        elapsedMs = elapsedMs,
                        thresholdMs = slowQueryThresholdMs
                    )
            }
            throw ex
        }
    }

    /**
     * Reads current HikariCP write connection pool utilization metrics (`ADR-020` M2).
     */
    fun poolMetrics(): prd.minecraft.suit.core.persistence.DbPoolMetrics = buildPoolMetrics(dataSource)

    /**
     * Reads current HikariCP same-primary read bulkhead pool utilization metrics (`A-04`).
     */
    fun readPoolMetrics(): prd.minecraft.suit.core.persistence.DbPoolMetrics = buildPoolMetrics(readDataSource)

    private fun buildPoolMetrics(pool: HikariDataSource): prd.minecraft.suit.core.persistence.DbPoolMetrics {
        val mx = pool.hikariPoolMXBean
        return prd.minecraft.suit.core.persistence.DbPoolMetrics(
            activeConnections = mx?.activeConnections ?: 0,
            idleConnections = mx?.idleConnections ?: 0,
            totalConnections = mx?.totalConnections ?: 0,
            threadsAwaitingConnection = mx?.threadsAwaitingConnection ?: 0,
            maxPoolSize = pool.maximumPoolSize
        )
    }

    override fun close() {
        if (open.compareAndSet(true, false)) {
            var firstError: Throwable? = null
            try {
                dataSource.close()
            } catch (t: Throwable) {
                firstError = t
            }
            try {
                readDataSource.close()
            } catch (t: Throwable) {
                if (firstError == null) firstError = t else firstError.addSuppressed(t)
            }
            if (firstError != null) throw firstError
        }
    }

    companion object {
        private val logger = LoggerFactory.getLogger(DatabaseHandle::class.java)
        internal const val MAX_TX_ATTEMPTS = 3
        private val ACTIVE_TX_DEPTH: ThreadLocal<Int> = ThreadLocal.withInitial { 0 }

        private fun checkNotNestedTransaction(caller: String) {
            check(ACTIVE_TX_DEPTH.get() == 0) {
                "Nested $caller is not permitted inside an active SuitTransaction on the same thread; pass the existing JDBC Connection instead."
            }
        }

        /**
         * Returns `true` only for PostgreSQL transient serialization failures (`40001`) whose transaction is guaranteed
         * to have been rolled back by the server. Never retries deterministic errors (`23*`/`22*`/`42*`), statement
         * timeouts (`57014`), connection/commit-ambiguous errors (`08*`), or deadlocks (`40P01`, which must be fixed
         * in the global lock DAG rather than masked, `INV-CNC-002`).
         */
        internal fun isRetryableTransactionFailure(ex: Throwable): Boolean {
            var cur: Throwable? = ex
            while (cur != null) {
                if (cur is SQLException && cur.sqlState == "40001") return true
                cur = cur.cause
            }
            return false
        }

        internal fun <T> executeWithRetry(
            connectionSupplier: () -> Connection,
            block: SuitTransaction.() -> T
        ): T {
            checkNotNestedTransaction("DatabaseHandle.dbQuery")
            var attempt = 1
            while (true) {
                var commitStarted = false
                connectionSupplier().use { conn ->
                    ACTIVE_TX_DEPTH.set(ACTIVE_TX_DEPTH.get() + 1)
                    try {
                        val tx = SuitTransaction(conn)
                        val result = tx.block()
                        if (!tx.rolledBack) {
                            commitStarted = true
                            conn.commit()
                        }
                        return result
                    } catch (ex: SQLException) {
                        rollbackQuietly(conn, ex)
                        if (commitStarted || attempt >= MAX_TX_ATTEMPTS || !isRetryableTransactionFailure(ex)) {
                            throw ex
                        }
                        logger.warn(
                            "Retrying transaction after transient PostgreSQL SQLState {} (attempt {}/{}): {}",
                            ex.sqlState,
                            attempt,
                            MAX_TX_ATTEMPTS,
                            ex.message
                        )
                    } catch (ex: Throwable) {
                        rollbackQuietly(conn, ex)
                        throw ex
                    } finally {
                        val nextDepth = ACTIVE_TX_DEPTH.get() - 1
                        if (nextDepth <= 0) ACTIVE_TX_DEPTH.remove() else ACTIVE_TX_DEPTH.set(nextDepth)
                    }
                }
                attempt++
            }
        }

        private fun rollbackQuietly(conn: Connection, cause: Throwable) {
            try {
                if (!conn.isClosed) conn.rollback()
            } catch (rollbackEx: SQLException) {
                cause.addSuppressed(rollbackEx)
            }
        }

        private fun buildHikariConfig(
            config: DatabaseConfig,
            poolName: String,
            maxPool: Int,
            readOnly: Boolean,
            autoCommit: Boolean
        ): HikariConfig = HikariConfig().apply {
            jdbcUrl = config.jdbcUrl
            username = config.username
            password = config.password
            maximumPoolSize = maxPool
            this.poolName = poolName
            isReadOnly = readOnly
            isAutoCommit = autoCommit
            if (!readOnly) {
                transactionIsolation = "TRANSACTION_READ_COMMITTED"
            } else {
                // Keep idle read connections modest (especially in isolated test schemas) while honoring readPoolSize ceiling.
                minimumIdle = minOf(if (config.schema != null) 1 else 2, maxPool)
            }
            connectionTimeout = 10_000L
            keepaliveTime = 300_000L
            leakDetectionThreshold = 60_000L
            addDataSourceProperty("reWriteBatchedInserts", "true")
            addDataSourceProperty("tcpKeepAlive", "true")
            addDataSourceProperty("connectTimeout", "10")
            addDataSourceProperty("socketTimeout", "30")
            addDataSourceProperty(
                "options",
                "-c statement_timeout=25000 -c lock_timeout=5000 -c idle_in_transaction_session_timeout=15000"
            )
            if (!config.schema.isNullOrBlank()) {
                // Use PostgreSQL startup-packet currentSchema so search_path is session-scoped
                // and cannot be rolled back by isAutoCommit = false transactions.
                addDataSourceProperty("currentSchema", config.schema)
            }
        }

        fun connect(
            config: DatabaseConfig,
            runMigrations: Boolean = true,
            migrationSpecs: List<ModuleMigrationSpec>? = null
        ): DatabaseHandle {
            val dataSource = HikariDataSource(
                buildHikariConfig(
                    config = config,
                    poolName = "suit-pg-pool",
                    maxPool = config.maxPoolSize,
                    readOnly = false,
                    autoCommit = false
                )
            )
            var readDataSource: HikariDataSource? = null
            try {
                if (runMigrations) {
                    val resolvedSpecs = migrationSpecs ?: resolveActiveMigrationSpecs()
                    migrateModules(dataSource, config.schema, resolvedSpecs)
                }

                // Open read bulkhead pool after migrations so any newly created custom schema already exists.
                readDataSource = HikariDataSource(
                    buildHikariConfig(
                        config = config,
                        poolName = "suit-pg-read-pool",
                        maxPool = config.readPoolSize,
                        readOnly = true,
                        autoCommit = true
                    )
                )
                return DatabaseHandle(dataSource, readDataSource, config.schema, config.slowQueryThresholdMs)
            } catch (ex: Throwable) {
                try {
                    readDataSource?.close()
                } catch (t: Throwable) {
                    ex.addSuppressed(t)
                }
                try {
                    dataSource.close()
                } catch (t: Throwable) {
                    ex.addSuppressed(t)
                }
                throw ex
            }
        }

        private fun resolveActiveMigrationSpecs(): List<ModuleMigrationSpec> {
            val registered = SuitCoreRuntime.registry.migrationSpecsInOrder()
            if (registered.isNotEmpty()) {
                return registered
            }
            return SuitModuleRegistry.discoverFromEnvironment().mapNotNull { it.migrationSpec }
        }

        internal fun migrateModules(
            dataSource: DataSource,
            schema: String?,
            specs: List<ModuleMigrationSpec>
        ) {
            if (specs.isEmpty()) return
            // Ensure schema exists before probing legacy history table when custom schema is configured.
            if (!schema.isNullOrBlank()) {
                val safeSchema = schema.replace("\"", "\"\"")
                dataSource.connection.use { conn ->
                    conn.createStatement().use { stmt ->
                        stmt.execute("CREATE SCHEMA IF NOT EXISTS \"$safeSchema\"")
                    }
                    if (!conn.autoCommit) conn.commit()
                }
            }

            LegacyFlywayMigrationBridge.baselineLegacyModulesIfNeeded(dataSource, schema, specs)

            for (spec in specs) {
                val result = LegacyFlywayMigrationBridge
                    .configureModuleFlyway(dataSource, schema, spec)
                    .load()
                    .migrate()
                logger.info(
                    "Flyway module '{}' migrated (historyTable={}, executed={}, targetVersion={}, schema={})",
                    spec.moduleId,
                    spec.historyTable,
                    result.migrationsExecuted,
                    result.targetSchemaVersion,
                    schema ?: "default"
                )
            }
        }
    }
}

/**
 * Runtime singleton managing the active server PostgreSQL connection (`ADR-017` Persistent Data API).
 */
object DatabaseManager {
    private val logger = LoggerFactory.getLogger(DatabaseManager::class.java)
    private val activeHandle = AtomicReference<DatabaseHandle?>(null)

    val isReady: Boolean
        get() = activeHandle.get()?.isOpen == true

    fun handleOrNull(): DatabaseHandle? = activeHandle.get()?.takeIf { it.isOpen }

    fun publishHandle(newHandle: DatabaseHandle, config: DatabaseConfig? = null) {
        val previous = activeHandle.getAndSet(newHandle)
        if (previous !== newHandle) {
            previous?.close()
        }
        if (config != null) {
            logger.info(
                "Suit PostgreSQL database is ready (mode={}, url={}, user={}, schema={})",
                config.mode,
                config.redactedJdbcUrl,
                config.username,
                config.schema ?: "default"
            )
        }
    }

    /**
     * Opens a PostgreSQL handle from environment variables without publishing it to [activeHandle] yet,
     * allowing callers to preload registries before exposing the DB handle to runtime requests (M-9).
     * When [failFastOnProd] is true and `SUIT_ENV=prod` (or invalid profile) is configured, configuration
     * or connection errors are rethrown instead of silently disabling persistence (Audit A-05).
     */
    fun openHandleFromEnv(
        env: Map<String, String> = System.getenv(),
        failFastOnProd: Boolean = false,
        migrationSpecs: List<ModuleMigrationSpec>? = null
    ): Pair<DatabaseHandle, DatabaseConfig>? {
        val config = try {
            DatabaseConfig.fromEnv(env)
        } catch (ex: IllegalArgumentException) {
            logger.error("Invalid Suit PostgreSQL configuration: {}", ex.message)
            if (failFastOnProd) throw ex
            return null
        } catch (ex: IllegalStateException) {
            logger.error("Invalid Suit PostgreSQL configuration: {}", ex.message)
            if (failFastOnProd) throw ex
            return null
        }
        if (config == null) {
            logger.warn("SUIT_DB_PASSWORD is not configured; PostgreSQL persistence is disabled until configured.")
            return null
        }
        return try {
            DatabaseHandle.connect(config, runMigrations = true, migrationSpecs = migrationSpecs) to config
        } catch (ex: Exception) {
            logger.error("Failed to initialize Suit PostgreSQL connection", ex)
            if (failFastOnProd && config.mode == SuitEnvironmentMode.PROD) {
                throw IllegalStateException("Production mode failed to connect to PostgreSQL: ${ex.message}", ex)
            }
            null
        }
    }

    fun connectFromEnv(env: Map<String, String> = System.getenv()): Boolean {
        val opened = openHandleFromEnv(env, failFastOnProd = false) ?: return false
        publishHandle(opened.first, opened.second)
        return true
    }

    fun shutdown() {
        val handle = activeHandle.getAndSet(null)
        if (handle != null) {
            logger.info("Closing Suit PostgreSQL connection pool")
            handle.close()
        }
    }
}
