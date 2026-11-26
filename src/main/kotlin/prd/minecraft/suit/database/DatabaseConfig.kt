package prd.minecraft.suit.database

data class DatabaseConfig(
    val jdbcUrl: String,
    val username: String,
    val password: String,
    val schema: String? = null,
    val maxPoolSize: Int = 10
) {
    companion object {
        const val DEFAULT_DEV_URL: String = "jdbc:postgresql://localhost:5432/suit_dev"
        const val DEFAULT_DEV_USER: String = "suit_dev"

        /**
         * Reads runtime database configuration from environment variables.
         * Returns null when SUIT_DB_PASSWORD is missing so startup can log clearly without crashing.
         */
        fun fromEnv(env: Map<String, String> = System.getenv()): DatabaseConfig? {
            val password = env["SUIT_DB_PASSWORD"]?.takeIf { it.isNotBlank() } ?: return null
            val url = env["SUIT_DB_URL"]?.takeIf { it.isNotBlank() } ?: DEFAULT_DEV_URL
            val user = env["SUIT_DB_USER"]?.takeIf { it.isNotBlank() } ?: DEFAULT_DEV_USER
            val schema = env["SUIT_DB_SCHEMA"]?.takeIf { it.isNotBlank() }
            return DatabaseConfig(
                jdbcUrl = url,
                username = user,
                password = password,
                schema = schema
            )
        }

        /**
         * Reads isolated test database configuration strictly from SUIT_TEST_DB_* (ADR-005).
         * Never falls back to SUIT_DB_* runtime credentials.
         */
        fun fromTestEnv(env: Map<String, String> = System.getenv()): DatabaseConfig? {
            val url = env["SUIT_TEST_DB_URL"]?.takeIf { it.isNotBlank() } ?: return null
            val user = env["SUIT_TEST_DB_USER"]?.takeIf { it.isNotBlank() } ?: return null
            val password = env["SUIT_TEST_DB_PASSWORD"]?.takeIf { it.isNotBlank() } ?: return null
            return DatabaseConfig(
                jdbcUrl = url,
                username = user,
                password = password
            )
        }
    }
}

