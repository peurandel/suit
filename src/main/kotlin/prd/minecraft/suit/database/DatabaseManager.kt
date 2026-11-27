package prd.minecraft.suit.database

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.flywaydb.core.Flyway
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.slf4j.LoggerFactory
import prd.minecraft.suit.thread.ServerSessionGuard
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Owns a PostgreSQL HikariCP pool, Flyway migration lifecycle, and Exposed Database handle.
 */
class DatabaseHandle private constructor(
    private val dataSource: HikariDataSource,
    val database: Database,
    val schema: String?
) : Closeable {
    private val open = AtomicBoolean(true)

    val isOpen: Boolean
        get() = open.get() && !dataSource.isClosed

    /**
     * Executes a database transaction on Dispatchers.IO (INV-THR-001).
     */
    suspend fun <T> dbQuery(block: JdbcTransaction.() -> T): T {
        ServerSessionGuard.checkNotOnBoundServerThread("DatabaseHandle.dbQuery")
        return withContext(Dispatchers.IO) {
            check(isOpen) { "DatabaseHandle is closed" }
            transaction(database) {
                block()
            }
        }
    }

    override fun close() {
        if (open.compareAndSet(true, false)) {
            dataSource.close()
        }
    }

    companion object {
        private val logger = LoggerFactory.getLogger(DatabaseHandle::class.java)

        fun connect(config: DatabaseConfig, runMigrations: Boolean = true): DatabaseHandle {
            val hikariConfig = HikariConfig().apply {
                jdbcUrl = config.jdbcUrl
                username = config.username
                password = config.password
                maximumPoolSize = config.maxPoolSize
                poolName = "suit-pg-pool"
                isAutoCommit = false
                if (!config.schema.isNullOrBlank()) {
                    // Use PostgreSQL startup-packet currentSchema so search_path is session-scoped
                    // and cannot be rolled back by isAutoCommit = false transactions.
                    addDataSourceProperty("currentSchema", config.schema)
                }
            }

            val dataSource = HikariDataSource(hikariConfig)
            try {
                if (runMigrations) {
                    val flywayConfig = Flyway.configure()
                        .dataSource(dataSource)
                        .locations("classpath:db/migration")
                        .baselineOnMigrate(false)

                    if (!config.schema.isNullOrBlank()) {
                        flywayConfig
                            .schemas(config.schema)
                            .defaultSchema(config.schema)
                            .createSchemas(true)
                    }

                    val result = flywayConfig.load().migrate()
                    logger.info(
                        "Flyway migrations applied (migrationsExecuted={}, targetSchemaVersion={}, schema={})",
                        result.migrationsExecuted,
                        result.targetSchemaVersion,
                        config.schema ?: "default"
                    )
                }

                val database = Database.connect(dataSource)
                return DatabaseHandle(dataSource, database, config.schema)
            } catch (ex: Throwable) {
                dataSource.close()
                throw ex
            }
        }
    }
}

/**
 * Runtime singleton managing the active server PostgreSQL connection.
 */
object DatabaseManager {
    private val logger = LoggerFactory.getLogger(DatabaseManager::class.java)
    private val activeHandle = AtomicReference<DatabaseHandle?>(null)

    val isReady: Boolean
        get() = activeHandle.get()?.isOpen == true

    fun handleOrNull(): DatabaseHandle? = activeHandle.get()?.takeIf { it.isOpen }

    fun connect(config: DatabaseConfig, runMigrations: Boolean = true): DatabaseHandle {
        val newHandle = DatabaseHandle.connect(config, runMigrations)
        val previous = activeHandle.getAndSet(newHandle)
        previous?.close()
        logger.info(
            "Suit PostgreSQL database is ready (mode={}, url={}, user={}, schema={})",
            config.mode,
            config.redactedJdbcUrl,
            config.username,
            config.schema ?: "default"
        )
        return newHandle
    }

    fun connectFromEnv(env: Map<String, String> = System.getenv()): Boolean {
        val config = try {
            DatabaseConfig.fromEnv(env)
        } catch (ex: IllegalArgumentException) {
            logger.error("Invalid Suit PostgreSQL configuration: {}", ex.message)
            return false
        } catch (ex: IllegalStateException) {
            logger.error("Invalid Suit PostgreSQL configuration: {}", ex.message)
            return false
        }
        if (config == null) {
            logger.warn("SUIT_DB_PASSWORD is not configured; PostgreSQL persistence is disabled until configured.")
            return false
        }
        return try {
            connect(config, runMigrations = true)
            true
        } catch (ex: Exception) {
            logger.error("Failed to initialize Suit PostgreSQL connection", ex)
            false
        }
    }

    fun shutdown() {
        val handle = activeHandle.getAndSet(null)
        if (handle != null) {
            logger.info("Closing Suit PostgreSQL connection pool")
            handle.close()
        }
    }
}

