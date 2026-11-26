package prd.minecraft.suit.database

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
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
}

