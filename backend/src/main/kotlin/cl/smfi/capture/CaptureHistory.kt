package cl.smfi.capture

import cl.smfi.auth.AuthContext
import cl.smfi.auth.requireRole
import cl.smfi.catalog.SpeciesRules
import cl.smfi.entity.Role
import cl.smfi.error.notFound
import cl.smfi.inspection.InspectionRules
import cl.smfi.landing.LandingForm
import cl.smfi.repository.AuditRepository
import cl.smfi.repository.query
import cl.smfi.repository.update
import cl.smfi.security.Time
import cl.smfi.sync.fieldDocumentJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import java.sql.Connection
import java.time.Instant
import javax.sql.DataSource

@Serializable
data class CaptureVessel(val key: String, val name: String, val registration: String? = null)

@Serializable
data class CaptureQuota(
    val id: Long, val speciesId: Long, val areaCode: String?, val vesselKey: String?,
    val startsOn: String, val endsOn: String, val limitKg: Double,
) {
    internal fun applies(species: Long, vessel: String, area: String?, date: String) =
        speciesId == species && (vesselKey == null || vesselKey == vessel) && (areaCode == null || areaCode == area) &&
            date in startsOn..endsOn
}

@Serializable
data class CaptureProtection(val speciesId: Long, val normativeReference: String)

@Serializable
data class CaptureRegulations(val quotas: List<CaptureQuota>, val protections: List<CaptureProtection>)

data class CaptureHistoryFilters(val vessel: String, val from: String, val to: String, val species: String, val place: String)

@Serializable
data class CaptureHistoryItem(
    val documentId: String, val sourceType: String, val folio: String, val folioStatus: String, val date: String, val place: String,
    val vesselKey: String, val speciesId: Long? = null, val speciesName: String, val quantity: Int? = null,
    val weightKg: Double? = null, val quotaLimitKg: Double? = null, val captureId: String? = null,
    val eventTime: String? = null, val scientificName: String? = null,
    val observations: String? = null, val areaCode: String? = null,
    val quotas: List<CaptureQuota> = emptyList(),
)

@Serializable
data class CaptureHistoryTotal(val speciesName: String, val quantity: Long? = null, val weightKg: Double? = null)

@Serializable
data class CaptureHistoryPage(
    val vessel: CaptureVessel, val items: List<CaptureHistoryItem>, val total: Int, val totals: List<CaptureHistoryTotal>,
)

internal fun Connection.captureQuotas(): List<CaptureQuota> = query("SELECT * FROM capture_quotas WHERE active = TRUE ORDER BY id") {
    CaptureQuota(it.getLong("id"), it.getLong("species_id"), it.getString("area_code"), it.getString("vessel_key"),
        it.getString("starts_on"), it.getString("ends_on"), it.getDouble("limit_kg"))
}

internal fun Connection.registerVessel(form: CaptureForm): CaptureVessel {
    val key = captureVesselKey(form.vesselName, form.registrationNumber)
    val found = query("SELECT * FROM capture_vessels WHERE vessel_key = ? FOR UPDATE", listOf(key)) {
        if (!it.getBoolean("active")) captureField("vesselName", "La embarcación no está vigente.")
        CaptureVessel(key, it.getString("vessel_name"), it.getString("registration_number"))
    }.firstOrNull()
    if (found != null) return found
    update("INSERT INTO capture_vessels (vessel_key, vessel_name, registration_number) VALUES (?, ?, ?)",
        listOf(key, form.vesselName, form.registrationNumber))
    return CaptureVessel(key, form.vesselName, form.registrationNumber)
}

internal fun Connection.captureClosures(species: Long, area: String, event: Instant): List<String> {
    val at = Time.format(event)
    val parents = query("SELECT code, parent_code FROM territorial_units WHERE active = TRUE") { it.getString(1) to it.getString(2) }.toMap()
    val areas = generateSequence(area) { parents[it] }.take(parents.size + 1).distinct().toList()
    val variables = areas.joinToString(",") { "?" }
    return query("SELECT cp.id, cp.comment FROM closure_periods cp JOIN closure_period_areas a ON a.closure_id = cp.id " +
        "LEFT JOIN closure_pending p ON p.closure_id = cp.id WHERE cp.archived = FALSE AND cp.species_id = ? AND cp.starts_at <= ? " +
        "AND cp.ends_at >= ? AND (p.starts_at IS NULL OR p.starts_at > ?) AND a.area_code IN ($variables) " +
        "UNION ALL SELECT cp.id, p.comment FROM closure_pending p JOIN closure_periods cp ON cp.id = p.closure_id " +
        "JOIN closure_pending_areas a ON a.closure_id = cp.id WHERE cp.archived = FALSE AND cp.species_id = ? AND p.starts_at <= ? " +
        "AND p.ends_at >= ? AND a.area_code IN ($variables)",
        listOf(species, at, at, at) + areas + listOf(species, at, at) + areas) {
        it.getString(2)?.takeIf(String::isNotBlank) ?: "Veda registrada #${it.getLong(1)}"
    }.distinct()
}

internal fun Connection.captureQuotaWeight(quota: CaptureQuota, vessel: String, exclude: String, proposed: CaptureForm): Double =
    query("SELECT * FROM capture_records WHERE status = 'SINCRONIZADO' AND document_id <> ?", listOf(exclude)) { it.captureRow().document }
        .filter { doc ->
            val form = doc.payload
            val key = captureVesselKey(form.vesselName, form.registrationNumber)
            key == vessel && quota.applies(form.speciesId ?: -1, key, form.areaCode, form.eventDate) &&
                (proposed.sourceDocumentId == null || form.sourceDocumentId != proposed.sourceDocumentId)
        }.sumOf { it.payload.weightKg }

internal class CaptureHistory(private val dataSource: DataSource, private val audit: AuditRepository, private val clock: () -> Instant) {
    private data class Discharge(val id: String, val folio: String, val folioStatus: String, val form: LandingForm)

    fun vessels(caller: AuthContext): List<CaptureVessel> {
        caller.requireRole(Role.FISCALIZADOR, Role.CERTIFICADOR)
        return dataSource.connection.use { it.availableVessels(it.landings()) }
    }

    fun search(caller: AuthContext, filters: CaptureHistoryFilters, limit: Int, offset: Int): CaptureHistoryPage {
        caller.requireRole(Role.FISCALIZADOR, Role.CERTIFICADOR)
        val (vessel, from, to, species, place) = filters
        if (vessel.isBlank() || vessel.length > 125) captureField("vessel", "Seleccione una embarcación del registro.")
        fun date(value: String, field: String) = value.takeIf(String::isNotBlank)?.let {
            InspectionRules.normalizarFecha(it) ?: captureField(field, "Indique una fecha válida.")
        }
        val start = date(from, "from")
        val end = date(to, "to")
        if (start != null && end != null && start > end) captureField("to", "El término precede al inicio.")
        val result = dataSource.connection.use { connection ->
            val landings = connection.landings()
            val all = connection.availableVessels(landings)
            val normalized = SpeciesRules.normalize(vessel)
            val reg = captureRegistrationKey(vessel)
            val selection = all.firstOrNull { it.key.equals(vessel, true) }
                ?: all.singleOrNull { it.registration?.let(::captureRegistrationKey) == reg }
                ?: all.singleOrNull { SpeciesRules.normalize(it.name) == normalized }
                ?: throw notFound("VESSEL_NOT_FOUND", "Seleccione una embarcación del registro.")
            val names = connection.query("SELECT id, common_name, scientific_name FROM species") {
                it.getLong(1) to (it.getString(2) to it.getString(3))
            }.toMap()
            val quotas = connection.captureQuotas()
            fun quota(id: Long?, area: String?, at: String) =
                quotas.filter { it.applies(id ?: -1, selection.key, area, at) }
            val inspections = connection.query(
                "SELECT document_id, folio, folio_status FROM inspections WHERE status NOT IN ('ANULADO','ARCHIVADO')",
            ) { it.getString(1) to (it.getString(2) to it.getString(3)) }.toMap()
            val discharges = landings.associateBy { it.id }
            val rows = connection.query("SELECT * FROM capture_records WHERE status = 'SINCRONIZADO' ORDER BY id") {
                it.captureRow().document
            }.mapNotNull { record ->
                val form = record.payload
                val source = form.sourceDocumentId ?: return@mapNotNull null
                val sourceFolio = if (form.sourceType == "INSPECCION") inspections[source]
                    else discharges[source]?.let { it.folio to it.folioStatus }
                if (sourceFolio == null || captureVesselKey(form.vesselName, form.registrationNumber) != selection.key) return@mapNotNull null
                val applicable = quota(form.speciesId, form.areaCode, form.eventDate)
                CaptureHistoryItem(source, form.sourceType.orEmpty(), sourceFolio.first, sourceFolio.second, form.eventDate,
                    form.landingPlace, selection.key, form.speciesId, form.commonName ?: form.speciesName.orEmpty(), form.quantity,
                    form.weightKg, applicable.minOfOrNull { it.limitKg }, record.documentId,
                    form.eventTime, form.scientificName, form.observations, form.areaCode, applicable)
            }.toMutableList()
            val counted = rows.map { it.documentId to it.speciesId }.toSet()
            landings.filter { captureVesselKey(it.form.vesselName, it.form.registrationNumber) == selection.key }.forEach { landing ->
                val form = landing.form
                form.summary.filter { (landing.id to it.speciesId) !in counted }.forEach { resource ->
                    val applicable = quota(resource.speciesId, form.areaCode, form.eventDate)
                    rows.add(CaptureHistoryItem(landing.id, "CONTROL_DESEMBARQUE", landing.folio, landing.folioStatus,
                        form.eventDate, form.landingPlace, selection.key, resource.speciesId, names[resource.speciesId]?.first.orEmpty(),
                        weightKg = resource.totalCaught?.times(1000),
                        quotaLimitKg = applicable.minOfOrNull { it.limitKg },
                        eventTime = form.unloadingStartTime, scientificName = names[resource.speciesId]?.second, areaCode = form.areaCode,
                        quotas = applicable))
                }
            }
            val filtered = rows.filter {
                (start == null || it.date >= start) && (end == null || it.date <= end) &&
                    (species.isBlank() || it.speciesId?.toString() == species || it.speciesName.contains(species, true)
                        || it.scientificName?.contains(species, true) == true) &&
                    (place.isBlank() || it.place.contains(place, true))
            }.sortedWith(compareByDescending<CaptureHistoryItem> { it.date }.thenByDescending { it.eventTime }.thenBy { it.documentId }.thenBy { it.captureId.orEmpty() })
            val totals = filtered.groupBy { it.speciesName }.toSortedMap().map { (name, entries) ->
                CaptureHistoryTotal(name, entries.mapNotNull { it.quantity?.toLong() }.takeIf { it.isNotEmpty() }?.sum(),
                    entries.mapNotNull { it.weightKg }.takeIf { it.isNotEmpty() }?.sum())
            }
            CaptureHistoryPage(selection, filtered.drop(offset).take(limit), filtered.size, totals)
        }
        audit.append(caller.user.username, caller.user.role.name, "CAPTURA_HISTORIAL", "CAPTURA",
            deviceId = caller.session.deviceId, appVersion = caller.session.appVersion, timestamp = Time.format(clock()),
            detailsJson = buildJsonObject {
                put("vessel", result.vessel.key); put("from", from); put("to", to); put("species", species); put("place", place)
                put("results", result.total)
            }.toString())
        return result
    }

    fun source(caller: AuthContext, type: String, id: String) = dataSource.connection.use { connection ->
        caller.requireRole(Role.FISCALIZADOR, Role.CERTIFICADOR)
        val table = when (type) {
            "INSPECCION" -> "inspections"
            "CONTROL_DESEMBARQUE" -> "landing_controls"
            else -> captureField("sourceType", "Tipo de origen inválido.")
        }
        if (type == "INSPECCION" && connection.query(
                "SELECT COUNT(*) FROM capture_records WHERE status = 'SINCRONIZADO' AND payload LIKE ?",
                listOf("%\"sourceDocumentId\":\"$id\"%"),
            ) { it.getInt(1) }.single() == 0) throw notFound("CAPTURE_SOURCE_MISSING", "El origen no está vinculado a una captura sincronizada.")
        val doc = connection.query("SELECT * FROM $table WHERE document_id = ? AND status NOT IN ('ANULADO','ARCHIVADO')", listOf(id)) { row ->
            buildJsonObject {
                put("documentId", id)
                put("folio", row.getString("folio"))
                put("folioStatus", row.getString("folio_status"))
                put("status", row.getString("status"))
                put("type", type)
                if (type == "INSPECCION") {
                    put("place", row.getString("lugar"))
                    put("date", row.getString("event_date"))
                    put("time", row.getString("event_time"))
                    put("unit", row.getString("unit"))
                    put("method", row.getString("tool"))
                    put("species", JsonArray(connection.query(
                        "SELECT s.common_name FROM inspection_species i JOIN species s ON s.id = i.species_id WHERE i.inspection_id = ?",
                        listOf(row.getLong("id")),
                    ) { JsonPrimitive(it.getString(1)) }))
                } else {
                    if (row.getString("status") != "SINCRONIZADO") throw notFound("CAPTURE_SOURCE_MISSING", "El desembarque aún no está sincronizado.")
                    val form = fieldDocumentJson.decodeFromString<LandingForm>(row.getString("payload"))
                    put("place", form.landingPlace)
                    put("date", form.eventDate)
                    put("time", form.unloadingStartTime)
                    put("unit", form.vesselName)
                    put("registration", form.registrationNumber)
                    put("totalKg", form.totalUnloaded * 1000)
                }
            }
        }.firstOrNull() ?: throw notFound("CAPTURE_SOURCE_MISSING", "El documento de origen no está disponible.")
        audit.append(caller.user.username, caller.user.role.name, "CAPTURA_ORIGEN_CONSULTADO", "CAPTURA", id,
            deviceId = caller.session.deviceId, appVersion = caller.session.appVersion, timestamp = Time.format(clock()))
        doc
    }

    private fun Connection.availableVessels(landings: List<Discharge>): List<CaptureVessel> {
        val registry = query("SELECT * FROM capture_vessels ORDER BY vessel_name") {
            CaptureVessel(it.getString(1), it.getString(2), it.getString(3)) to it.getBoolean(4)
        }.toMap()
        val disabled = registry.filterValues { !it }.keys.map { it.key }.toSet()
        return (registry.filterValues { it }.keys + landings.map {
            CaptureVessel(captureVesselKey(it.form.vesselName, it.form.registrationNumber), it.form.vesselName, it.form.registrationNumber)
        }).filter { it.key !in disabled }.distinctBy { it.key }.sortedBy { it.name.lowercase() }
    }

    private fun Connection.landings(): List<Discharge> =
        query("SELECT document_id, folio, folio_status, payload FROM landing_controls WHERE status = 'SINCRONIZADO'") {
            Discharge(it.getString(1), it.getString(2), it.getString(3), fieldDocumentJson.decodeFromString(it.getString(4)))
        }
}
