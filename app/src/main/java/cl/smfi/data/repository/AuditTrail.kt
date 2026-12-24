package cl.smfi.data.repository

import androidx.room.withTransaction
import cl.smfi.AppContainer
import cl.smfi.BuildConfig
import cl.smfi.auth.SessionPolicy
import cl.smfi.data.api.AuditEventResponse
import cl.smfi.data.api.AuditPageResponse
import cl.smfi.data.db.AuditLogEntity
import java.io.IOException
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal data class AuditCriteria(
    val from: String? = null,
    val to: String? = null,
    val user: String? = null,
    val action: String? = null,
    val module: String? = null,
    val result: String? = null,
    val objectRef: String? = null,
    val ascending: Boolean = false,
) {
    fun normalized(): AuditCriteria {
        val zone = ZoneId.systemDefault()
        fun String?.day() = term(10)?.let { LocalDate.parse(inspectionDate(it)) }
        return copy(
            from = from.day()?.atStartOfDay(zone)?.toInstant()?.toString(),
            to = to.day()?.plusDays(1)?.atStartOfDay(zone)?.toInstant()?.minusMillis(1)?.toString(),
            user = user.term(50)?.lowercase(), action = action.term(50)?.uppercase(),
            module = module.term(50)?.uppercase(), result = result.term(20)?.uppercase(),
            objectRef = objectRef.term(100),
        ).also {
            require(it.from != null && it.to != null || listOf(it.user, it.action, it.module, it.result, it.objectRef).any { term -> term != null }) {
                "Indica un rango de fechas completo u otro filtro."
            }
            require(it.from == null || it.to == null || Instant.parse(it.from) <= Instant.parse(it.to)) { "Revisa el rango de fechas." }
        }
    }

    fun matches(row: AuditEventResponse): Boolean =
        (from == null || row.at() >= Instant.parse(from)) && (to == null || row.at() <= Instant.parse(to)) &&
            (user == null || row.userId == user) && (action == null || row.action == action) &&
            (module == null || row.module == module) && (result == null || row.result == result) &&
            (objectRef == null || row.objectRef?.contains(objectRef, ignoreCase = true) == true)

    fun labels(): Map<String, String> = buildMap {
        from?.let { put("Desde (UTC)", it) }
        to?.let { put("Hasta (UTC)", it) }
        user?.let { put("Usuario", it) }
        action?.let { put("Acción", it) }
        module?.let { put("Módulo", it) }
        result?.let { put("Resultado", it) }
        objectRef?.let { put("Folio o ID", it) }
        put("Orden", if (ascending) "Más antiguos primero" else "Más recientes primero")
    }

    private fun String?.term(max: Int): String? = this?.trim()?.takeIf(String::isNotEmpty)?.also {
        require(it.length <= max) { "Ingresa valores de hasta $max caracteres." }
    }
}

internal const val AUDIT_PAGE_SIZE = 100
internal val AuditEventResponse.pending: Boolean get() = id < 0 && !locallyAcknowledged
internal val AuditEventResponse.displayId: String get() = if (id < 0) checkNotNull(clientEventId) else id.toString()
private fun AuditEventResponse.at(): Instant = Instant.parse(timestamp).truncatedTo(ChronoUnit.MILLIS)

internal data class AuditPageView(
    val rows: List<AuditEventResponse>,
    val number: Int,
    val hasNext: Boolean,
    val partial: Boolean,
)

internal class AuditTimeline(
    private val local: List<AuditEventResponse>,
    private val ascending: Boolean,
    private val fetch: (suspend (page: Int, snapshot: Long?) -> AuditPageResponse)?,
) {
    private val remote = mutableListOf<AuditEventResponse>()
    private var snapshot: Long? = null
    private var complete = fetch == null
    private var partial = fetch == null
    private var next = 1
    private val order = compareBy<AuditEventResponse> { it.at() }.thenBy { it.id }
        .let { if (ascending) it else it.reversed() }

    suspend fun page(number: Int): AuditPageView {
        val start = (number - 1) * AUDIT_PAGE_SIZE
        val end = start + AUDIT_PAGE_SIZE
        var rows = merged()
        while (!complete && (remote.isEmpty() || rows.size <= end || !beforeCutoff(rows[end], remote.last()))) {
            fetchNext()
            rows = merged()
        }
        return AuditPageView(rows.drop(start).take(AUDIT_PAGE_SIZE), number, rows.size > end, partial)
    }

    suspend fun all(): AuditPageView {
        while (!complete) fetchNext()
        return AuditPageView(merged(), 1, false, partial)
    }

    fun retainRows(): List<AuditEventResponse> = remote.toList()

    fun restoreRows(rows: List<AuditEventResponse>) {
        check(fetch == null)
        remote.addAll(rows)
    }

    private suspend fun fetchNext() {
        val page = try {
            checkNotNull(fetch).invoke(next, snapshot)
        } catch (failure: Exception) {
            if (failure !is IOException && !(failure is cl.smfi.data.api.ApiFailure &&
                    (failure.isConnectionProblem || failure.code in setOf("HTTP_502", "HTTP_503", "HTTP_504")))) throw failure
            remote.clear()
            partial = true
            complete = true
            return
        }
        check(page.page == next && page.pageSize == AUDIT_PAGE_SIZE && (snapshot == null || page.snapshot == snapshot)) {
            "El servidor devolvió una página de auditoría inesperada."
        }
        snapshot = page.snapshot
        remote += page.items
        complete = page.items.isEmpty() || next.toLong() * AUDIT_PAGE_SIZE >= page.total
        next++
    }

    private fun beforeCutoff(row: AuditEventResponse, cutoff: AuditEventResponse): Boolean =
        if (ascending) row.at() < cutoff.at() else row.at() > cutoff.at()

    private fun merged(): List<AuditEventResponse> {
        val receipts = remote.filter { it.clientEventId != null }.mapTo(hashSetOf()) { it.receiptKey() }
        return (remote + local.filterNot { it.receiptKey() in receipts }).sortedWith(order)
    }

    private fun AuditEventResponse.receiptKey() = Triple(userId, deviceId, clientEventId)
}

internal class AuditTrail(private val container: AppContainer) {
    suspend fun timeline(requested: LocalSession, criteria: AuditCriteria, online: Boolean, retained: List<AuditEventResponse> = emptyList()): AuditTimeline {
        val session = active(requested)
        val persisted = if (online) container.database.auditLogDao().findUnsynced(session.userId)
            else container.database.auditLogDao().findByUser(session.userId, Int.MAX_VALUE)
        val local = persisted
            .filter { it.deviceId == session.deviceId }
            .mapNotNull { it.toAuditRow(session) }
            .filter(criteria::matches)
        val fetch: (suspend (Int, Long?) -> AuditPageResponse)? = if (online) { page, snapshot ->
            val current = active(requested)
            container.auditApi.query(current.token, criteria.from, criteria.to, criteria.user,
                criteria.action, criteria.module, criteria.result, criteria.objectRef, criteria.ascending, page, snapshot)
        } else null
        return AuditTimeline(local, criteria.ascending, fetch).also { if (!online) it.restoreRows(retained.filter(criteria::matches)) }
    }

    suspend fun detail(requested: LocalSession, row: AuditEventResponse, online: Boolean): AuditEventResponse {
        val session = active(requested)
        val detail = if (!online || row.id < 0) {
            record(session, "AUDIT_EVENT_VIEWED", row.displayId, source = if (online) "MIXED" else "OFFLINE")
            row
        } else container.auditApi.getEvent(session.token, row.id)
        active(requested)
        return detail
    }

    suspend fun searched(requested: LocalSession, criteria: AuditCriteria, page: AuditPageView) {
        val source = when {
            page.partial -> "OFFLINE"
            page.rows.any { it.pending } -> "MIXED"
            else -> "ONLINE"
        }
        record(requested, "AUDIT_SEARCHED", source = source, criteria = criteria, page = page)
    }

    suspend fun searchFailed(requested: LocalSession, criteria: AuditCriteria, online: Boolean) {
        record(requested, "AUDIT_SEARCH_FAILURE", source = if (online) "ONLINE" else "OFFLINE", criteria = criteria)
    }

    private suspend fun record(
        requested: LocalSession, type: String, reference: String? = null, source: String,
        criteria: AuditCriteria? = null, page: AuditPageView? = null,
    ) = container.database.withTransaction {
        val session = active(requested)
        container.database.auditLogDao().insert(AuditLogEntity(
            eventId = UUID.randomUUID().toString(), userId = session.userId, deviceId = session.deviceId,
            eventType = type, entityType = "AUDITORIA", entityId = reference, timestamp = Instant.now().toString(),
            detailsJson = buildJsonObject {
                put("source", source)
                criteria?.let { put("filters", buildJsonObject { it.labels().forEach { (key, value) -> put(key, value) } }) }
                page?.let {
                    put("page", it.number)
                    put("count", it.rows.size)
                }
            }.toString(),
        ))
    }

    suspend fun active(requested: LocalSession): LocalSession = container.repository.currentSession()?.takeIf {
        it.userId == requested.userId && it.deviceId == requested.deviceId && it.createdAt == requested.createdAt &&
            !it.locked && it.role == "ADMINISTRADOR" && SessionPolicy.canUnlockOffline(it.expiresAt, it.absoluteExpiresAt, Instant.now())
    } ?: throw IllegalStateException("La sesión de administrador ya no está disponible.")
}

private fun AuditLogEntity.toAuditRow(session: LocalSession): AuditEventResponse? {
    val event = toOfflineAuditEvent()
    val occurredAt = runCatching { Instant.parse(event.occurredAt).truncatedTo(ChronoUnit.MILLIS) }.getOrNull() ?: return null
    val row = AuditEventResponse(
        id = -id, userId = session.username, role = session.role, action = event.action, module = event.module,
        objectRef = event.objectRef, result = event.result ?: "SUCCESS", origin = event.origin ?: "OFFLINE",
        deviceId = deviceId, appVersion = BuildConfig.VERSION_NAME, timestamp = occurredAt.toString(),
        prevHash = "", detailsJson = event.detailsJson, clientEventId = event.eventId,
        locallyAcknowledged = synced,
    )
    return row.copy(hash = auditEventHash(row))
}

internal fun auditEventHash(row: AuditEventResponse): String {
    fun sha(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
    return sha((listOf(row.prevHash.orEmpty(), row.userId, row.role, row.action, row.module, row.objectRef.orEmpty(), row.result,
        row.origin, row.deviceId, row.appVersion, row.timestamp) + listOfNotNull(row.detailsJson?.let(::sha))).joinToString("|"))
}

internal fun auditIntegrity(row: AuditEventResponse): String = when {
    row.hash.isNullOrBlank() -> "Sin hash"
    row.hash != auditEventHash(row) || row.previousHashMatches == false -> "Integridad inválida"
    row.pending -> "Sello local"
    row.locallyAcknowledged -> "Sello local · envío confirmado"
    row.previousHashMatches == true -> "Hash y enlace verificados"
    else -> "Hash verificado"
}
