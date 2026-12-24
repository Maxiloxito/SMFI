package cl.smfi.repository

import cl.smfi.entity.AuditEvent
import cl.smfi.security.Tokens
import java.sql.Connection
import java.sql.ResultSet
import javax.sql.DataSource

class AuditRepository(private val dataSource: DataSource) {

    private val writeLock = Any()

    internal fun append(
        connection: Connection,
        userId: String,
        role: String,
        action: String,
        module: String = "AUTENTICACION",
        objectRef: String? = null,
        result: String = "SUCCESS",
        origin: String = "ONLINE",
        deviceId: String = "",
        appVersion: String = "",
        timestamp: String,
        detailsJson: String? = null,
    ): AuditEvent {
        val prevHash = lastHash(connection)
        val hash = computeHash(prevHash, userId, role, action, module, objectRef, result, origin, deviceId, appVersion, timestamp, detailsJson)
        val id = connection.insertReturningId(
            "INSERT INTO audit_events (user_id, role, action, module, object_ref, result, origin, device_id, " +
                "app_version, hash, prev_hash, created_at, details_json) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            listOf(userId, role, action, module, objectRef, result, origin, deviceId, appVersion, hash, prevHash, timestamp, detailsJson),
        )
        return AuditEvent(
            id = id, userId = userId, role = role, action = action, module = module, objectRef = objectRef,
            result = result, origin = origin, deviceId = deviceId, appVersion = appVersion,
            hash = hash, prevHash = prevHash, timestamp = timestamp, detailsJson = detailsJson,
        )
    }

    fun append(
        userId: String,
        role: String,
        action: String,
        module: String = "AUTENTICACION",
        objectRef: String? = null,
        result: String = "SUCCESS",
        origin: String = "ONLINE",
        deviceId: String = "",
        appVersion: String = "",
        timestamp: String,
        detailsJson: String? = null,
    ): AuditEvent = writeTransaction { connection ->
        append(connection, userId, role, action, module, objectRef, result, origin, deviceId, appVersion, timestamp, detailsJson)
    }

    internal fun <T> writeTransaction(block: (Connection) -> T): T = synchronized(writeLock) {
        dataSource.inTransaction(block)
    }

    fun enqueue(
        connection: Connection,
        userId: String,
        role: String,
        action: String,
        module: String,
        objectRef: String? = null,
        result: String = "SUCCESS",
        origin: String = "ONLINE",
        deviceId: String = "",
        appVersion: String = "",
        timestamp: String,
        queuedAt: String = timestamp,
        detailsJson: String? = null,
    ) {
        connection.update(
            "INSERT INTO audit_outbox (user_id, role, action, module, object_ref, result, origin, device_id, " +
                "app_version, created_at, queued_at, details_json) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            listOf(userId, role, action, module, objectRef, result, origin, deviceId, appVersion, timestamp, queuedAt, detailsJson),
        )
    }

    fun flushOutbox(): Int = writeTransaction { connection ->
        val rows = connection.query("SELECT * FROM audit_outbox ORDER BY id") { it.toOutboxRow() }
        rows.forEach { row ->
            append(
                connection, row.userId, row.role, row.action, module = row.module, objectRef = row.objectRef,
                result = row.result, origin = row.origin, deviceId = row.deviceId, appVersion = row.appVersion,
                timestamp = row.timestamp, detailsJson = row.detailsJson,
            )
            connection.update("DELETE FROM audit_outbox WHERE id = ?", listOf(row.id))
        }
        rows.size
    }

    fun forUser(username: String, limit: Int = 100): List<AuditEvent> =
        dataSource.query(
            "SELECT * FROM audit_events WHERE user_id = ? ORDER BY id DESC LIMIT ?",
            listOf(username.lowercase(), limit),
        ) { it.toAuditEvent() }

    internal fun search(query: AuditQuery): AuditPage {
        val snapshot = query.snapshot ?: dataSource.query("SELECT COALESCE(MAX(id), 0) FROM audit_events") {
            it.getLong(1)
        }.single()
        val filters = buildList<Pair<String, Any>> {
            add("id <= ?" to snapshot)
            query.from?.let { add("created_at >= ?" to it) }
            query.to?.let { add("created_at <= ?" to it) }
            query.user?.let { add("user_id = ?" to it) }
            query.action?.let { add("action = ?" to it) }
            query.module?.let { add("module = ?" to it) }
            query.result?.let { add("result = ?" to it) }
            query.objectRef?.let {
                val escaped = it.replace("!", "!!").replace("%", "!%").replace("_", "!_")
                add("object_ref LIKE ? ESCAPE '!'" to "%$escaped%")
            }
        }
        val where = filters.joinToString(" AND ") { it.first }
        val params = filters.map { it.second }
        val order = if (query.ascending) "ASC" else "DESC"
        val offset = (query.page.toLong() - 1) * AUDIT_PAGE_SIZE
        val total = dataSource.query("SELECT COUNT(*) FROM audit_events WHERE $where", params) {
            it.getLong(1)
        }.single()
        val items = dataSource.query(
            "SELECT e.*, c.event_id, c.consolidated FROM " +
                "(SELECT * FROM audit_events WHERE $where ORDER BY created_at $order, id $order LIMIT ? OFFSET ?) e " +
                "LEFT JOIN audit_client_events c ON c.audit_event_id = e.id ORDER BY e.created_at $order, e.id $order",
            params + listOf(AUDIT_PAGE_SIZE, offset),
        ) { it.toAuditEventWithReceipt() }
        return AuditPage(items, total, query.page, AUDIT_PAGE_SIZE, snapshot)
    }

    internal fun findById(id: Long): AuditEvent? =
        dataSource.query(
            "SELECT e.*, c.event_id, c.consolidated, " +
                "(SELECT p.hash FROM audit_events p WHERE p.id < e.id ORDER BY p.id DESC LIMIT 1) AS preceding_hash " +
                "FROM audit_events e LEFT JOIN audit_client_events c ON c.audit_event_id = e.id WHERE e.id = ?",
            listOf(id),
        ) { row ->
            val event = row.toAuditEventWithReceipt()
            event.copy(previousHashMatches = event.prevHash == row.getString("preceding_hash").orEmpty())
        }.firstOrNull()

    fun count(): Int =
        dataSource.query("SELECT COUNT(*) AS total FROM audit_events") { it.getInt("total") }.first()

    fun verifyChain(): Boolean {
        val events = dataSource.query("SELECT * FROM audit_events ORDER BY id") { it.toAuditEvent() }
        var previous = ""
        for (event in events) {
            if (event.prevHash != previous) return false
            val expected = computeHash(
                previous, event.userId, event.role, event.action, event.module, event.objectRef,
                event.result, event.origin, event.deviceId, event.appVersion, event.timestamp, event.detailsJson,
            )
            if (event.hash != expected) return false
            previous = event.hash
        }
        return true
    }

    private fun lastHash(connection: Connection): String =
        connection.query("SELECT hash FROM audit_events ORDER BY id DESC LIMIT 1") { it.getString("hash") }
            .firstOrNull() ?: ""

    private fun lastHash(): String =
        dataSource.query("SELECT hash FROM audit_events ORDER BY id DESC LIMIT 1") { it.getString("hash") }
            .firstOrNull() ?: ""

    private fun computeHash(
        prevHash: String,
        userId: String,
        role: String,
        action: String,
        module: String,
        objectRef: String?,
        result: String,
        origin: String,
        deviceId: String,
        appVersion: String,
        timestamp: String,
        detailsJson: String?,
    ): String = Tokens.sha256(
        (listOf(prevHash, userId, role, action, module, objectRef ?: "", result, origin, deviceId, appVersion, timestamp) +
            listOfNotNull(detailsJson?.let(Tokens::sha256))).joinToString("|"),
    )
}

private const val AUDIT_PAGE_SIZE = 100

internal data class AuditQuery(
    val from: String?,
    val to: String?,
    val user: String?,
    val action: String?,
    val module: String?,
    val result: String?,
    val objectRef: String?,
    val page: Int,
    val snapshot: Long?,
    val ascending: Boolean,
)

internal data class AuditPage(
    val items: List<AuditEvent>,
    val total: Long,
    val page: Int,
    val pageSize: Int,
    val snapshot: Long,
)

private fun ResultSet.toAuditEvent(): AuditEvent = AuditEvent(
    id = getLong("id"),
    userId = getString("user_id"),
    role = getString("role"),
    action = getString("action"),
    module = getString("module"),
    objectRef = getString("object_ref"),
    result = getString("result"),
    origin = getString("origin"),
    deviceId = getString("device_id"),
    appVersion = getString("app_version"),
    hash = getString("hash"),
    prevHash = getString("prev_hash"),
    timestamp = getString("created_at"),
    detailsJson = getString("details_json"),
)

private fun ResultSet.toAuditEventWithReceipt(): AuditEvent = toAuditEvent().copy(
    clientEventId = getString("event_id"),
    consolidated = getBoolean("consolidated"),
)

private data class OutboxRow(
    val id: Long,
    val userId: String,
    val role: String,
    val action: String,
    val module: String,
    val objectRef: String?,
    val result: String,
    val origin: String,
    val deviceId: String,
    val appVersion: String,
    val timestamp: String,
    val detailsJson: String?,
)

private fun ResultSet.toOutboxRow(): OutboxRow = OutboxRow(
    id = getLong("id"),
    userId = getString("user_id"),
    role = getString("role"),
    action = getString("action"),
    module = getString("module"),
    objectRef = getString("object_ref"),
    result = getString("result"),
    origin = getString("origin"),
    deviceId = getString("device_id"),
    appVersion = getString("app_version"),
    timestamp = getString("created_at"),
    detailsJson = getString("details_json"),
)
