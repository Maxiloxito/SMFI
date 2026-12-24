package cl.smfi

import cl.smfi.repository.AuditRepository
import cl.smfi.repository.query
import cl.smfi.repository.update
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.mariadb.jdbc.MariaDbDataSource
import java.time.Instant
import java.util.UUID

@EnabledIfEnvironmentVariable(named = "SMFI_TEST_MARIADB_URL", matches = "jdbc:mariadb://127\\.0\\.0\\.1:[0-9]+/smfi_upgrade_test")
class MariaDbUpgradeTest {
    @Test
    fun upgradesV19WithExistingDocumentsReceiptsAndAudit() {
        val url = System.getenv("SMFI_TEST_MARIADB_URL")
        val password = checkNotNull(System.getenv("SMFI_TEST_MARIADB_PASSWORD"))
        val source = MariaDbDataSource(url).apply {
            user = "root"
            setPassword(password)
        }
        check(source.query("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE()") { it.getInt(1) }.single() == 0) {
            "La prueba exige un esquema aislado y vacío."
        }
        fun flyway() = Flyway.configure().dataSource(source).locations("classpath:db/migration")
        val v19 = flyway().target("19").load()
        v19.migrate()
        assertEquals("19", v19.info().current().version.version)
        val receipt = UUID.randomUUID().toString()
        val document = UUID.randomUUID().toString()
        val eventId = UUID.randomUUID().toString()
        val deviceKey = "a".repeat(64)
        val hash = "b".repeat(64)
        val payload = """{"vesselName":"Embarcación de prueba","quantity":8}"""
        val timestamp = "2026-01-02T12:00:00.000Z"
        val audit = AuditRepository(source)
        val existing = audit.append("fiscal", "FISCALIZADOR", "FIELD_REPORT", "CAPTURA", document,
            deviceId = "equipo", appVersion = "2.0.0", timestamp = timestamp)
        source.update(
            "INSERT INTO capture_records (document_id,folio,folio_status,status,version,payload,created_by,created_at) VALUES (?,?,?,?,?,?,?,?)",
            listOf(document, "CAP-000075", "DEFINITIVO", "SINCRONIZADO", 2, payload, "fiscal", timestamp),
        )
        source.update(
            "INSERT INTO sync_applied_operations (user_id,device_key,operation_id,request_hash,server_version,document_id,folio,folio_status,applied_at) VALUES (?,?,?,?,?,?,?,?,?)",
            listOf(9L, deviceKey, receipt, hash, 2, document, "CAP-000075", "DEFINITIVO", timestamp),
        )
        source.update(
            "INSERT INTO audit_client_events (event_id,user_id,device_key,audit_event_id,consolidated,received_at) VALUES (?,?,?,?,?,?)",
            listOf(eventId, 9L, deviceKey, existing.id, true, timestamp),
        )
        val upgraded = flyway().target("21").load()
        assertEquals(2, upgraded.migrate().migrationsExecuted)
        assertEquals("21", upgraded.info().current().version.version)
        assertEquals(0, upgraded.migrate().migrationsExecuted)
        assertEquals(payload, source.query("SELECT payload FROM capture_records WHERE document_id = ?", listOf(document)) { it.getString(1) }.single())
        assertEquals(hash to 2, source.query("SELECT request_hash, server_version FROM sync_applied_operations WHERE operation_id = ?", listOf(receipt)) {
            it.getString(1) to it.getInt(2)
        }.single())
        val linked = checkNotNull(audit.findById(existing.id))
        assertEquals(eventId, linked.clientEventId)
        assertEquals(existing.hash, linked.hash)
        assertTrue(linked.consolidated)
        assertTrue(audit.verifyChain())
        assertEquals(0L, source.query("SELECT COUNT(*) FROM ocr_documents") { it.getLong(1) }.single())
    }
}
