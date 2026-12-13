package prd.minecraft.suit.database

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DatabaseConfigTest {
    @Test
    fun `ADR-005 test config never falls back to runtime SUIT_DB credentials`() {
        val runtimeOnlyEnv = mapOf(
            "SUIT_DB_URL" to "jdbc:postgresql://localhost:5432/suit_dev",
            "SUIT_DB_USER" to "suit_dev",
            "SUIT_DB_PASSWORD" to "secret"
        )

        assertNull(DatabaseConfig.fromTestEnv(runtimeOnlyEnv))
        assertNotNull(DatabaseConfig.fromEnv(runtimeOnlyEnv))
    }

    @Test
    fun `ADR-005 test config reads SUIT_TEST_DB variables exclusively`() {
        val testEnv = mapOf(
            "SUIT_TEST_DB_URL" to "jdbc:postgresql://localhost:5432/suit_test",
            "SUIT_TEST_DB_USER" to "suit_test",
            "SUIT_TEST_DB_PASSWORD" to "test_pass"
        )

        val config = DatabaseConfig.fromTestEnv(testEnv)
        assertNotNull(config)
        assertEquals("jdbc:postgresql://localhost:5432/suit_test", config?.jdbcUrl)
        assertEquals("suit_test", config?.username)
        assertEquals("test_pass", config?.password)
    }

    @Test
    fun `A-05 dev mode allows URL and user defaults when password is provided`() {
        val devEnv = mapOf("SUIT_DB_PASSWORD" to "dev_secret")
        val config = DatabaseConfig.fromEnv(devEnv)
        assertNotNull(config)
        assertEquals(SuitEnvironmentMode.DEV, config?.mode)
        assertEquals(DatabaseConfig.DEFAULT_DEV_URL, config?.jdbcUrl)
        assertEquals(DatabaseConfig.DEFAULT_DEV_USER, config?.username)
        assertEquals("dev_secret", config?.password)
    }

    @Test
    fun `A-05 prod mode rejects missing URL or user and never falls back to dev defaults`() {
        val missingUrlAndUser = mapOf("SUIT_ENV" to "prod", "SUIT_DB_PASSWORD" to "prod_secret")
        val missingUser = mapOf(
            "SUIT_PROFILE" to "production",
            "SUIT_DB_URL" to "jdbc:postgresql://db.internal:5432/suit_prod",
            "SUIT_DB_PASSWORD" to "prod_secret"
        )
        val completeProd = mapOf(
            "SUIT_ENV" to "prod",
            "SUIT_DB_URL" to "jdbc:postgresql://db.internal:5432/suit_prod",
            "SUIT_DB_USER" to "suit_prod_app",
            "SUIT_DB_PASSWORD" to "prod_secret"
        )

        val err1 = assertThrows(IllegalStateException::class.java) { DatabaseConfig.fromEnv(missingUrlAndUser) }
        assertTrue(err1.message?.contains("SUIT_DB_URL") == true)
        assertTrue(err1.message?.contains("SUIT_DB_USER") == true)

        val err2 = assertThrows(IllegalStateException::class.java) { DatabaseConfig.fromEnv(missingUser) }
        assertTrue(err2.message?.contains("SUIT_DB_USER") == true)
        assertFalse(DatabaseManager.connectFromEnv(missingUrlAndUser))

        val validConfig = DatabaseConfig.fromEnv(completeProd)
        assertNotNull(validConfig)
        assertEquals(SuitEnvironmentMode.PROD, validConfig?.mode)
        assertEquals("jdbc:postgresql://db.internal:5432/suit_prod", validConfig?.jdbcUrl)
        assertEquals("suit_prod_app", validConfig?.username)
    }

    @Test
    fun `A-05 unknown SUIT_ENV profile fails fast and connectFromEnv returns false`() {
        val invalidEnv = mapOf("SUIT_ENV" to "staging-typo", "SUIT_DB_PASSWORD" to "secret")
        assertThrows(IllegalArgumentException::class.java) { DatabaseConfig.fromEnv(invalidEnv) }
        assertFalse(DatabaseManager.connectFromEnv(invalidEnv))
    }

    @Test
    fun `A-05 redactJdbcUrl masks URI credentials and sensitive query parameters while preserving target info`() {
        val raw = "jdbc:postgresql://suit_prod:superSecret123@db.prod.local:5432/suit_prod?sslmode=require&password=querySecret&token=tok123&applicationName=suit"
        val redacted = DatabaseConfig.redactJdbcUrl(raw)

        assertFalse(redacted.contains("superSecret123"))
        assertFalse(redacted.contains("querySecret"))
        assertFalse(redacted.contains("tok123"))
        assertTrue(redacted.contains("jdbc:postgresql://suit_prod:***REDACTED***@db.prod.local:5432/suit_prod"))
        assertTrue(redacted.contains("sslmode=require"))
        assertTrue(redacted.contains("password=***REDACTED***"))
        assertTrue(redacted.contains("token=***REDACTED***"))
        assertTrue(redacted.contains("applicationName=suit"))
    }

    @Test
    fun `A-04 and A-08 DatabaseConfig parses and clamps readPoolSize and slowQueryThresholdMs`() {
        val defaults = DatabaseConfig.fromEnv(mapOf("SUIT_DB_PASSWORD" to "secret"))
        assertEquals(10, defaults?.maxPoolSize)
        assertEquals(6, defaults?.readPoolSize)
        assertEquals(500L, defaults?.slowQueryThresholdMs)

        val clamped = DatabaseConfig.fromEnv(
            mapOf(
                "SUIT_DB_PASSWORD" to "secret",
                "SUIT_DB_READ_POOL_SIZE" to "999",
                "SUIT_DB_SLOW_QUERY_MS" to "250"
            )
        )
        assertEquals(DatabaseConfig.MAX_READ_POOL_SIZE, clamped?.readPoolSize)
        assertEquals(250L, clamped?.slowQueryThresholdMs)

        assertThrows(IllegalArgumentException::class.java) {
            DatabaseConfig.fromEnv(mapOf("SUIT_DB_PASSWORD" to "secret", "SUIT_DB_READ_POOL_SIZE" to "0"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            DatabaseConfig.fromEnv(mapOf("SUIT_DB_PASSWORD" to "secret", "SUIT_DB_SLOW_QUERY_MS" to "0"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            DatabaseConfig("jdbc:postgresql://localhost:5432/db", "u", "p", readPoolSize = 65)
        }
    }
}
