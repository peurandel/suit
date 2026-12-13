package prd.minecraft.suit.database

enum class SuitEnvironmentMode {
    DEV,
    PROD;

    companion object {
        fun fromEnv(env: Map<String, String> = System.getenv()): SuitEnvironmentMode {
            val raw = env["SUIT_ENV"]?.takeIf { it.isNotBlank() }
                ?: env["SUIT_PROFILE"]?.takeIf { it.isNotBlank() }
                ?: return DEV
            return when (raw.trim().lowercase()) {
                "dev", "development" -> DEV
                "prod", "production" -> PROD
                else -> throw IllegalArgumentException(
                    "Unsupported SUIT_ENV/SUIT_PROFILE value '$raw'; expected 'dev' or 'prod'"
                )
            }
        }
    }
}

data class DatabaseConfig(
    val jdbcUrl: String,
    val username: String,
    val password: String,
    val schema: String? = null,
    val maxPoolSize: Int = DEFAULT_MAX_POOL_SIZE,
    val mode: SuitEnvironmentMode = SuitEnvironmentMode.DEV,
    val readPoolSize: Int = DEFAULT_READ_POOL_SIZE,
    val slowQueryThresholdMs: Long = DEFAULT_SLOW_QUERY_THRESHOLD_MS
) {
    init {
        require(maxPoolSize > 0) { "maxPoolSize must be positive, got $maxPoolSize" }
        require(readPoolSize in 1..MAX_READ_POOL_SIZE) {
            "readPoolSize must be in 1..$MAX_READ_POOL_SIZE, got $readPoolSize"
        }
        require(slowQueryThresholdMs >= 1L) {
            "slowQueryThresholdMs must be >= 1, got $slowQueryThresholdMs"
        }
        if (schema != null) {
            require(VALID_SCHEMA_REGEX.matches(schema)) {
                "Invalid PostgreSQL schema identifier '$schema'; expected a single identifier matching [A-Za-z_][A-Za-z0-9_]*"
            }
        }
    }

    val redactedJdbcUrl: String
        get() = redactJdbcUrl(jdbcUrl)

    override fun toString(): String =
        "DatabaseConfig(jdbcUrl='$redactedJdbcUrl', username='$username', password='***REDACTED***', schema=$schema, maxPoolSize=$maxPoolSize, readPoolSize=$readPoolSize, slowQueryThresholdMs=$slowQueryThresholdMs, mode=$mode)"

    companion object {
        const val DEFAULT_DEV_URL: String = "jdbc:postgresql://localhost:5432/suit_dev"
        const val DEFAULT_DEV_USER: String = "suit_dev"
        const val DEFAULT_MAX_POOL_SIZE: Int = 10
        const val DEFAULT_READ_POOL_SIZE: Int = 6
        const val MAX_READ_POOL_SIZE: Int = 64
        const val DEFAULT_SLOW_QUERY_THRESHOLD_MS: Long = 500L

        private val VALID_SCHEMA_REGEX = Regex("^[A-Za-z_][A-Za-z0-9_]*$")
        private val URI_CREDENTIALS_REGEX = Regex("(jdbc:postgresql://)([^/@:]+):([^/@]+)@")
        private val SENSITIVE_QUERY_PARAM_REGEX = Regex(
            "([?&](?:password|pass|sslpassword|token|secret|apikey)=)[^&]*",
            RegexOption.IGNORE_CASE
        )

        fun redactJdbcUrl(rawUrl: String): String {
            val maskedUserInfo = URI_CREDENTIALS_REGEX.replace(rawUrl) { match ->
                "${match.groupValues[1]}${match.groupValues[2]}:***REDACTED***@"
            }
            return SENSITIVE_QUERY_PARAM_REGEX.replace(maskedUserInfo) { match ->
                "${match.groupValues[1]}***REDACTED***"
            }
        }

        /**
         * Reads runtime database configuration from environment variables.
         * - DEV (default): returns null when SUIT_DB_PASSWORD is missing so local startup can disable DB cleanly;
         *   falls back to localhost dev defaults for URL/user when omitted.
         * - PROD (`SUIT_ENV=prod` or `SUIT_PROFILE=prod`): requires explicit non-blank SUIT_DB_URL,
         *   SUIT_DB_USER, and SUIT_DB_PASSWORD with zero dev defaults (Audit A-05).
         */
        fun fromEnv(env: Map<String, String> = System.getenv()): DatabaseConfig? {
            val mode = SuitEnvironmentMode.fromEnv(env)
            val url = env["SUIT_DB_URL"]?.takeIf { it.isNotBlank() }
            val user = env["SUIT_DB_USER"]?.takeIf { it.isNotBlank() }
            val password = env["SUIT_DB_PASSWORD"]?.takeIf { it.isNotBlank() }
            val schema = env["SUIT_DB_SCHEMA"]?.trim()?.takeIf { it.isNotEmpty() }
            val maxPoolSize = env["SUIT_DB_MAX_POOL_SIZE"]?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
                raw.toIntOrNull()?.takeIf { it > 0 }
                    ?: throw IllegalArgumentException("Invalid SUIT_DB_MAX_POOL_SIZE '$raw'; expected a positive integer")
            } ?: DEFAULT_MAX_POOL_SIZE
            val readPoolSize = env["SUIT_DB_READ_POOL_SIZE"]?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
                raw.toIntOrNull()?.takeIf { it > 0 }?.coerceAtMost(MAX_READ_POOL_SIZE)
                    ?: throw IllegalArgumentException("Invalid SUIT_DB_READ_POOL_SIZE '$raw'; expected a positive integer")
            } ?: DEFAULT_READ_POOL_SIZE
            val slowQueryThresholdMs = env["SUIT_DB_SLOW_QUERY_MS"]?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
                raw.toLongOrNull()?.takeIf { it >= 1L }
                    ?: throw IllegalArgumentException("Invalid SUIT_DB_SLOW_QUERY_MS '$raw'; expected an integer >= 1")
            } ?: DEFAULT_SLOW_QUERY_THRESHOLD_MS

            if (mode == SuitEnvironmentMode.PROD) {
                val missing = buildList {
                    if (url == null) add("SUIT_DB_URL")
                    if (user == null) add("SUIT_DB_USER")
                    if (password == null) add("SUIT_DB_PASSWORD")
                }
                if (missing.isNotEmpty()) {
                    throw IllegalStateException(
                        "Production mode (SUIT_ENV=prod) requires explicit non-blank SUIT_DB_URL, SUIT_DB_USER, and SUIT_DB_PASSWORD (missing: ${missing.joinToString(", ")})"
                    )
                }
                return DatabaseConfig(
                    jdbcUrl = url!!,
                    username = user!!,
                    password = password!!,
                    schema = schema,
                    maxPoolSize = maxPoolSize,
                    mode = SuitEnvironmentMode.PROD,
                    readPoolSize = readPoolSize,
                    slowQueryThresholdMs = slowQueryThresholdMs
                )
            }

            if (password == null) {
                return null
            }
            return DatabaseConfig(
                jdbcUrl = url ?: DEFAULT_DEV_URL,
                username = user ?: DEFAULT_DEV_USER,
                password = password,
                schema = schema,
                maxPoolSize = maxPoolSize,
                mode = SuitEnvironmentMode.DEV,
                readPoolSize = readPoolSize,
                slowQueryThresholdMs = slowQueryThresholdMs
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
