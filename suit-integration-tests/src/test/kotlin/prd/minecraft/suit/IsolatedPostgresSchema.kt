package prd.minecraft.suit

import org.junit.jupiter.api.Assumptions.assumeTrue
import prd.minecraft.suit.core.module.ModuleMigrationSpec
import prd.minecraft.suit.database.DatabaseConfig
import prd.minecraft.suit.database.DatabaseHandle
import java.sql.DriverManager
import java.util.UUID

/**
 * Reusable isolated PostgreSQL test schema helper (`AUD-48`, `AGENTS.md §4`).
 * Strictly reads `SUIT_TEST_DB_*` via [DatabaseConfig.fromTestEnv] — NEVER production `SUIT_DB_*`.
 */
class IsolatedPostgresSchema private constructor(
    private val baseConfig: DatabaseConfig,
    val schemaName: String,
    val handle: DatabaseHandle
) : AutoCloseable {

    fun openRawConnection(): java.sql.Connection =
        DriverManager.getConnection(baseConfig.jdbcUrl, baseConfig.username, baseConfig.password)

    override fun close() {
        runCatching { handle.close() }
        dropSchemaQuietly(baseConfig, schemaName)
    }

    companion object {
        private fun dropSchemaQuietly(base: DatabaseConfig, schemaName: String) {
            runCatching {
                DriverManager.getConnection(base.jdbcUrl, base.username, base.password).use { conn ->
                    conn.createStatement().use { st ->
                        st.execute("DROP SCHEMA IF EXISTS \"$schemaName\" CASCADE")
                    }
                }
            }
        }

        fun openOrSkip(
            prefix: String,
            migrationSpecs: List<ModuleMigrationSpec>? = null,
            maxPoolSize: Int = 10
        ): IsolatedPostgresSchema {
            val base = DatabaseConfig.fromTestEnv()
            assumeTrue(base != null, "PostgreSQL test env (SUIT_TEST_DB_URL) not configured")
            val schemaName = "${prefix}_${UUID.randomUUID().toString().replace("-", "").take(12)}"
            val cfg = base!!.copy(schema = schemaName, maxPoolSize = maxPoolSize)
            val handle = try {
                DatabaseHandle.connect(cfg, runMigrations = true, migrationSpecs = migrationSpecs)
            } catch (t: Throwable) {
                dropSchemaQuietly(base, schemaName)
                throw t
            }
            return IsolatedPostgresSchema(base, schemaName, handle)
        }
    }
}
