package cl.smfi

import cl.smfi.config.AppConfig
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class AppConfigTest {

    @Test
    fun `la cuenta de migraciones es independiente de la cuenta de ejecucion`() {
        val config = AppConfig.fromEnv(
            mapOf(
                "SMFI_DB_PASSWORD" to "clave-app",
                "SMFI_DB_USER" to "smfi_app",
                "SMFI_DB_MIGRATION_USER" to "smfi_migrator",
                "SMFI_DB_MIGRATION_PASSWORD" to "clave-migrador",
            ),
        )
        assertEquals("smfi_app", config.dbUser)
        assertEquals("clave-app", config.dbPassword)
        assertEquals("smfi_migrator", config.dbMigrationUser)
        assertEquals("clave-migrador", config.dbMigrationPassword)
        assertNotEquals(config.dbPassword, config.dbMigrationPassword)
    }

    @Test
    fun `los usuarios por defecto coinciden con docs mariadb-setup sql`() {
        val config = AppConfig.fromEnv(
            mapOf("SMFI_DB_PASSWORD" to "clave-app", "SMFI_DB_MIGRATION_PASSWORD" to "clave-migrador"),
        )
        assertEquals("smfi_app", config.dbUser)
        assertEquals("smfi_migrator", config.dbMigrationUser)
    }

    @Test
    fun `sin SMFI_DB_PASSWORD el arranque falla`() {
        assertThrows<IllegalStateException> { AppConfig.fromEnv(emptyMap()) }
    }

    @Test
    fun `sin SMFI_DB_MIGRATION_PASSWORD el arranque falla`() {
        val error = assertThrows<IllegalStateException> {
            AppConfig.fromEnv(mapOf("SMFI_DB_PASSWORD" to "clave-app"))
        }
        assertTrue(error.message!!.contains("SMFI_DB_MIGRATION_PASSWORD"))
    }
}