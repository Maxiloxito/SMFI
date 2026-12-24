package cl.smfi.data.export

import cl.smfi.AppContainer
import cl.smfi.data.api.FieldReport
import cl.smfi.data.api.InspectionListResponse
import cl.smfi.data.api.InspectionRequest
import cl.smfi.data.api.InspectionResponse
import cl.smfi.data.api.field
import cl.smfi.data.api.rows
import cl.smfi.data.repository.InspectionFilters
import cl.smfi.data.repository.LocalSession
import cl.smfi.data.repository.citationObject
import cl.smfi.data.repository.citationLaws
import cl.smfi.data.repository.citationNotificationMethods
import cl.smfi.data.repository.citationNotificationRecipients
import cl.smfi.data.repository.landingTotal
import kotlinx.coroutines.CancellationException
import android.net.Uri
import java.io.File
import io.ktor.client.call.body
import io.ktor.http.isSuccess
import java.io.IOException
import androidx.room.withTransaction
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject

internal class ExportSources(private val container: AppContainer) {
    private val json = Json { ignoreUnknownKeys = true }
    private val speciesNames = mutableMapOf<Long, String>()
    private var areaNames: Map<String, String>? = null
    private var inspectionFolios: Map<String, String>? = null

    suspend fun official(
        type: ExportType, session: LocalSession, documentId: String?, includePhotos: Boolean = false,
    ): List<ExportRecord> =
        if (type == ExportType.INSPECTION) {
            if (documentId == null) officialInspections(session, null, null)
            else listOf(inspectionGet<InspectionResponse>("/api/v1/inspections/by-document/$documentId", session).export(session.takeIf { includePhotos }))
        } else {
            val reports = if (documentId == null) container.fieldReports.refresh(session.userId, type.code, session.token)
            else listOf(container.fieldReports.refreshOne(session.userId, type.code, documentId, session.token))
            reports.map { it.export(type, session, includePhotos, true) }
        }

    suspend fun local(
        type: ExportType, session: LocalSession, documentId: String?, includeEvidence: Boolean = true, includePhotos: Boolean = false,
    ): List<ExportRecord> =
        if (type == ExportType.INSPECTION) {
            container.database.withTransaction { localInspections(session, documentId, includeEvidence, includePhotos) }
        } else {
            val reports = if (documentId == null) container.fieldReports.visible(session.userId, session.deviceId, type.code)
            else listOfNotNull(container.fieldReports.detail(session, type.code, documentId))
            reports.map { it.export(type, session, includePhotos, false) }
        }

    suspend fun periodOptions(session: LocalSession): PeriodOptions =
        inspectionGet("/api/v1/inspections/report-filters", session)

    suspend fun officialPeriod(session: LocalSession, type: PeriodReportType, period: PeriodCriteria): List<ExportRecord> =
        officialInspections(session, type, period)

    private suspend fun officialInspections(
        session: LocalSession, type: PeriodReportType?, period: PeriodCriteria?,
    ): List<ExportRecord> {
        val records = mutableListOf<ExportRecord>()
        val path = if (period == null) {
            "/api/v1/inspections?documentType=INSPECCION&sort=createdAt&direction=asc&pageSize=50&includeSnapshot=true&includeEvidence=true"
        } else {
            "/api/v1/inspections/report-records?kind=${checkNotNull(type).name}&from=${period.from}&to=${period.to}"
        }
        var page = 1
        while (true) {
            val batch = inspectionGet<InspectionListResponse>("$path&page=$page", session)
            check(batch.page == page) { "No se pudo completar la consulta de inspecciones." }
            val snapshots = batch.items.map { checkNotNull(it.snapshot) { "El servidor devolvió una inspección incompleta." } }
            if (period != null) container.database.withTransaction {
                snapshots.forEach { container.inspectionRepository.cache(session.userId, it, detail = false) }
            }
            records += snapshots.map { it.export() }
            if (page.toLong() * batch.pageSize >= batch.total) return records
            check(batch.items.isNotEmpty()) { "No se pudo completar la consulta de inspecciones." }
            page++
        }
    }

    private suspend inline fun <reified T> inspectionGet(path: String, session: LocalSession): T {
        val response = container.apiClient.authorizedGetRaw(path, session.token)
        when (response.status.value) {
            401, 403 -> throw ExportError("La sesión en el servidor no permite exportar inspecciones.")
            502, 503, 504 -> throw IOException("El servidor no está disponible.")
        }
        check(response.status.isSuccess()) { "El servidor rechazó la consulta de inspecciones." }
        return response.body()
    }

    private suspend fun localInspections(session: LocalSession, documentId: String?, includeEvidence: Boolean, includePhotos: Boolean = false): List<ExportRecord> {
        val database = container.database
        val userId = session.userId
        val queue = database.syncQueueDao().outstandingDocuments(userId, session.deviceId).toSet()
        val cache = database.inspectionCacheDao()
        val entries = if (documentId == null) cache.list(userId) else listOfNotNull(cache.find(userId, documentId))
        val official = entries.map(container.inspectionRepository::decode)
            .filter { it.documentType == ExportType.INSPECTION.code }
            .associate { it.documentId to it.export() }
            .toMutableMap()
        val dao = database.inspectionDraftDao()
        val drafts = if (documentId == null) dao.findAllByUser(userId) else listOfNotNull(dao.findByDocumentId(documentId, userId))
        for (draft in drafts) {
            if (draft.deviceId != session.deviceId || draft.documentType != ExportType.INSPECTION.code) continue
            val central = official[draft.documentId]
            if (!central?.archiveMark.isNullOrEmpty()) continue
            val photos = if (includeEvidence) database.inspectionEvidenceLocalDao().findByDraftId(draft.id) else emptyList()
            val pending = draft.serverVersion == null || draft.documentId in queue ||
                draft.status !in setOf("CERRADA", "SINCRONIZADO") || photos.any { it.status != "SUBIDO" }
            if (!pending && central != null && central.version >= draft.version) continue
            val request = json.decodeFromString<InspectionRequest>(draft.payloadJson)
            val species = request.speciesIds.associateWith { speciesName(it) }
            val fields = inspectionFields(json.encodeToJsonElement(request).jsonObject) + mapOf(
                "createdBy" to (central?.fields?.get("createdBy") ?: session.username),
                "createdAt" to draft.createdAt,
                "updatedAt" to draft.updatedAt,
                "species" to species.values.joinToString(" / "),
                "inspectors" to request.inspectors.joinToString(" / "),
                "archiveReason" to request.reason.orEmpty().takeIf { draft.status in setOf("ANULADO", "ARCHIVADO") }.orEmpty(),
            )
            val evidence = photos.map { ExportEvidence(it.fileName, "${it.sizeBytes} B", it.capturedAt, it.sha256, if (includePhotos) localPhoto(it.contentUri) else null) }
            official[draft.documentId] = ExportRecord(
                draft.documentId, draft.folio, draft.folioStatus, draft.status, draft.serverVersion ?: 0, pending, fields,
                signatures = mapOf("Persona fiscalizada" to request.signature.orEmpty()).filterValues(String::isNotBlank),
                evidence = (central?.evidence.orEmpty() + evidence).distinctBy { it.checksum.ifBlank { it.description() } },
                inspectorUsernames = request.inspectors,
                inspectedSpecies = species,
            )
        }
        return official.values.toList()
    }

    private suspend fun InspectionResponse.export(photos: LocalSession? = null) = ExportRecord(
        documentId, folio, folioStatus, status, version,
        fields = inspectionFields(json.encodeToJsonElement(this).jsonObject) + mapOf(
            "species" to species.joinToString(" / ") { it.commonName ?: it.scientificName ?: "#${it.speciesId}" },
            "inspectors" to inspectors.joinToString(" / "),
        ),
        signatures = mapOf("Persona fiscalizada" to signature.orEmpty()).filterValues(String::isNotBlank),
        evidence = evidence.map {
            ExportEvidence(it.fileName.orEmpty(), "${it.sizeBytes} B", it.capturedAt.orEmpty(), it.sha256.orEmpty(), photos?.let { session -> serverPhoto(session, id, it.id) })
        },
        inspectorUsernames = inspectors,
        inspectedSpecies = species.associate { it.speciesId to (it.commonName ?: it.scientificName ?: "#${it.speciesId}") },
    )

    private fun inspectionFields(payload: JsonObject) =
        (ExportType.INSPECTION.columns + exportMetadata).associate { (key, _) -> key to payload.field(key) } +
            mapOf("cr" to yesNo(payload.field("cr")), "pr" to yesNo(payload.field("pr")))

    private suspend fun FieldReport.export(type: ExportType, session: LocalSession, includePhotos: Boolean, online: Boolean): ExportRecord {
        val data = type.columns.associate { (key, _) -> key to payload.field(key) }.toMutableMap()
        data += mapOf(
            "createdBy" to createdBy.ifBlank { session.username }, "createdAt" to createdAt, "updatedAt" to updatedAt,
            "archivedBy" to archivedBy.orEmpty(), "archivedAt" to archivedAt.orEmpty(), "archiveReason" to archiveReason.orEmpty(),
        )
        val signatures = when (type) {
            ExportType.COMETIDO -> {
                data["participants"] = payload.rows("participants").joinToString("\n") { participant ->
                    listOf("programInstitution", "fullName", "rut").joinFields(participant)
                }
                data["vehicles"] = payload.rows("vehicles").joinToString("\n") { vehicle ->
                    listOf(
                        vehicle.field("plate"),
                        "Km: ${vehicle.field("kmStart")}–${vehicle.field("kmEnd")}",
                        vehicle.field("observations"),
                    ).filter(String::isNotBlank).joinToString(" · ")
                }
                mapOf("Responsable" to payload.field("signatureResponsible"), "V°B°" to payload.field("signatureVobo"))
            }
            ExportType.LANDING -> {
                data["areaCode"] = areaName(payload.field("areaCode"))
                data["announcedResources"] = payload.rows("announcedResources").map {
                    "${speciesName(it.field("speciesId").toLongOrNull())}: ${it.field("tons")} t"
                }.joinToString("\n")
                data["summary"] = payload.rows("summary").map { summary ->
                    val total = landingTotal(summary)?.toBigDecimal()?.stripTrailingZeros()?.toPlainString().orEmpty()
                    listOf(
                        speciesName(summary.field("speciesId").toLongOrNull()),
                        "Muestras: ${summary.field("samples")}",
                        "Cajas: ${summary.field("boxes")}",
                        "Promedio/porcentaje: ${summary.field("average")}",
                        "Subtotal: ${summary.field("subtotal")}",
                        "Factor: ${summary.field("factor")}",
                        "Total: $total",
                    ).joinToString(" · ")
                }.joinToString("\n")
                data["warnings"] = payload.rows("warnings").map {
                    "${speciesName(it.field("speciesId").toLongOrNull())}: ${it.field("normativeReference")}"
                }.joinToString("\n")
                data["automaticObservations"] = (payload["automaticObservations"] as? JsonArray).orEmpty()
                    .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.joinToString("\n")
                mapOf("Armador o representante" to payload.field("signatureRepresentative"), "Inspector" to payload.field("signatureInspector"))
            }
            ExportType.CAPTURE -> {
                data["areaCode"] = areaName(payload.field("areaCode"))
                data["commonName"] = payload.field("commonName").ifBlank {
                    payload.field("speciesName").ifBlank { speciesName(payload.field("speciesId").toLongOrNull()) }
                }
                data["warnings"] = payload.rows("warnings").joinToString("\n") {
                    listOf(it.field("normativeReference"), it.field("limitKg").takeIf(String::isNotBlank)
                        ?.let { max -> "${it.field("usedKg")} de $max kg" }.orEmpty()).filter(String::isNotBlank).joinToString(" · ")
                }
                emptyMap()
            }
            ExportType.CITATION -> {
                val personFields = listOf("name", "rut", "address", "phone", "email")
                data["inspectionId"] = inspectionFolio(session, payload.field("inspectionId"), online)
                data["offender"] = personFields.joinFields(payload.citationObject("offender"))
                data["representative"] = personFields.joinFields(payload.citationObject("representative"))
                data["seizure"] = listOf("items", "quantity", "weightKg", "condition", "seals", "place", "storage", "date", "time")
                    .joinFields(payload.citationObject("seizure"))
                data["witnesses"] = payload.rows("witnesses").joinToString("\n") {
                    listOf("name", "rut", "institution").joinFields(it) + if (it.field("refused") == "true") " · Negativa a firmar" else ""
                }
                data["vehicles"] = payload.rows("vehicles").joinToString("\n") {
                    listOf("owner", "address", "plate", "engineNumber", "model").joinFields(it) +
                        if (it.field("refused") == "true") " · Negativa a firmar" else ""
                }
                data["law"] = citationLaws[payload.field("law")].orEmpty()
                data["notificationMethod"] = citationNotificationMethods[payload.field("notificationMethod")].orEmpty()
                data["via"] = citationNotificationRecipients[payload.field("via")].orEmpty()
                data["notificationStatus"] = notificationStatus?.let(::exportCode).orEmpty()
                data["closedAt"] = closedAt.orEmpty()
                data["archiveDevice"] = archiveDevice.orEmpty()
                buildMap {
                    put("Funcionario denunciante", payload.field("officerSignature"))
                    payload.rows("witnesses").forEachIndexed { index, row -> put("Testigo ${index + 1}", row.field("signature")) }
                    payload.rows("vehicles").forEachIndexed { index, row -> put("Vehículo ${index + 1}", row.field("signature")) }
                }
            }
            ExportType.INSPECTION, ExportType.OCR -> emptyMap()
        }
        val refusal = if (payload.field("signatureRefusal") == "true") {
            listOf("Sí", payload.field("signatureRefusalAt").ifBlank { payload.field("signatureCapturedAt") })
                .filter(String::isNotBlank).joinToString(" · ")
        } else ""
        return ExportRecord(
            documentId, folio, folioStatus, status, version, pending, data,
            signatures.filterValues(String::isNotBlank), refusal,
            evidence.map {
                val size = it.field("sizeBytes").takeIf(String::isNotBlank)?.let { "$it B" }.orEmpty()
                val photo = if (includePhotos && type == ExportType.CAPTURE) try {
                    val local = Uri.parse(it.field("localUri")).path?.let(::File)
                    val id = it.field("id").toLongOrNull()
                    when {
                        local != null && local.isFile && local.length() <= 500 * 1024 -> local.readBytes()
                        online && id != null -> container.fieldReports.evidenceBytes(session, type.code, documentId, id)
                        else -> null
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                } else null
                ExportEvidence(it.field("fileName"), size, it.field("capturedAt"), it.field("sha256"), photo)
            },
        )
    }

    private fun localPhoto(uri: String): ByteArray? = runCatching {
        Uri.parse(uri).path?.let(::File)?.takeIf { it.isFile && it.length() <= 600 * 1024 }?.readBytes()
    }.getOrNull()

    private suspend fun serverPhoto(session: LocalSession, inspectionId: Long, evidenceId: Long): ByteArray? = try {
        val response = container.inspectionRepository.getEvidenceBytesOnline(session.token, inspectionId, evidenceId)
        if (response.status.isSuccess()) response.body<ByteArray>().takeIf { it.size <= 600 * 1024 } else null
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private suspend fun speciesName(id: Long?): String {
        if (id == null) return ""
        return speciesNames.getOrPut(id) { container.catalogRepository.getSpeciesById(id)?.commonName ?: "#$id" }
    }

    private suspend fun areaName(code: String): String {
        if (code.isBlank()) return code
        val names = areaNames ?: container.database.catalogTerritorialDao().all()
            .filter { it.source == "UNIDADES_TERRITORIALES" }.associate { it.code to it.name }.also { areaNames = it }
        return names[code] ?: code
    }

    private suspend fun inspectionFolio(session: LocalSession, id: String, online: Boolean): String {
        if (id.isBlank()) return id
        val folios = inspectionFolios ?: container.inspectionRepository.inbox(session.userId, session.deviceId,
            InspectionFilters(documentType = "INSPECCION"), null).associate { it.documentId to it.folio }.also { inspectionFolios = it }
        folios[id]?.let { return it }
        if (!online) return id
        return try {
            inspectionGet<InspectionResponse>("/api/v1/inspections/by-document/$id", session).folio
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            id
        }
    }

    private fun yesNo(value: String) = if (value == "true") "Sí" else "No"
    private fun List<String>.joinFields(row: JsonObject) = map(row::field).filter(String::isNotBlank).joinToString(" · ")
}
