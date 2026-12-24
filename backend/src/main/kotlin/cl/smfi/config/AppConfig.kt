package cl.smfi.config

data class AppConfig(
    val port: Int,
    val dbUrl: String,
    val dbUser: String,
    val dbPassword: String,
    val dbMigrationUser: String,
    val dbMigrationPassword: String,
    val dbMaxPoolSize: Int,
    val sessionHours: Int,
    val sessionExtendedDays: Int,
    val maxFailedAttempts: Int,
    val lockMinutes: Int,
    val sernaPassReuseCooldownHours: Int,
    val citationEncryptionKey: String? = null,
    val ocrServiceUrl: String? = null,
    val ocrServiceToken: String? = null,
    val ocrTrustedProxyAddress: String? = null,
) {
    companion object {
        fun fromEnv(env: Map<String, String> = System.getenv()): AppConfig {
            val password = env["SMFI_DB_PASSWORD"]
                ?: error("Falta SMFI_DB_PASSWORD: defina la contraseña de la cuenta de base de datos")
            val migrationPassword = env["SMFI_DB_MIGRATION_PASSWORD"]
                ?: error("Falta SMFI_DB_MIGRATION_PASSWORD: defina la contraseña de la cuenta de migraciones")
            return AppConfig(
                port = env["SMFI_PORT"]?.toInt() ?: 8080,
                dbUrl = env["SMFI_DB_URL"] ?: "jdbc:mariadb://localhost:3306/smfi_v2",
                dbUser = env["SMFI_DB_USER"] ?: "smfi_app",
                dbPassword = password,
                dbMigrationUser = env["SMFI_DB_MIGRATION_USER"] ?: "smfi_migrator",
                dbMigrationPassword = migrationPassword,
                dbMaxPoolSize = env["SMFI_DB_MAX_POOL"]?.toInt() ?: 10,
                sessionHours = env["SMFI_SESSION_HOURS"]?.toInt() ?: 24,
                sessionExtendedDays = env["SMFI_SESSION_EXTENDED_DAYS"]?.toInt() ?: 7,
                maxFailedAttempts = env["SMFI_MAX_FAILED_ATTEMPTS"]?.toInt() ?: 5,
                lockMinutes = env["SMFI_LOCK_MINUTES"]?.toInt() ?: 15,
                sernaPassReuseCooldownHours = env["SMFI_SERNA_PASS_COOLDOWN_HOURS"]?.toInt() ?: 24,
                citationEncryptionKey = env["SMFI_CITATION_KEY"]?.takeIf { it.isNotBlank() },
                ocrServiceUrl = env["SMFI_OCR_SERVICE_URL"]?.trim()?.takeIf { it.isNotEmpty() },
                ocrServiceToken = env["SMFI_OCR_SERVICE_TOKEN"]?.trim()?.takeIf { it.isNotEmpty() },
                ocrTrustedProxyAddress = env["SMFI_OCR_TRUSTED_PROXY_ADDRESS"]?.trim()?.takeIf { it.isNotEmpty() },
            )
        }
    }
}
