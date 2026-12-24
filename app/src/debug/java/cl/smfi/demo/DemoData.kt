package cl.smfi.demo

import android.content.Context
import android.net.Uri
import cl.smfi.AppContainer
import cl.smfi.BuildConfig
import cl.smfi.data.api.FIELD_CAPTURE
import cl.smfi.data.api.FIELD_CITATION
import cl.smfi.data.api.InspectionRequest
import cl.smfi.data.db.CatalogSpeciesEntity
import cl.smfi.data.repository.FieldPhoto
import cl.smfi.data.repository.LocalSession
import cl.smfi.ui.InspectionFormState
import cl.smfi.ui.inspectionPlaces
import cl.smfi.ui.speciesPhotoFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.security.MessageDigest
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import kotlin.math.sin

private val day = DateTimeFormatter.ofPattern("dd/MM/uuuu")
private val clock = DateTimeFormatter.ofPattern("HH:mm")

internal data class DemoVisit(
    val place: String, val placeType: String, val rut: String, val unit: String, val measure: String, val tool: String,
    val daysAgo: Long, val time: String, val species: List<String>, val note: String,
    val vessel: String = "", val registration: String = "", val caughtAt: String = "", val quantity: String = "", val weightKg: String = "",
)

internal val demoSignature: String = listOf(
    (0..36).map { i -> 90 + i * 21 to 520 + (170 * sin(i * 0.62) * (1 - i / 48.0)).toInt() },
    listOf(160 to 760, 420 to 742, 700 to 731, 860 to 724),
).joinToString("|") { stroke -> stroke.joinToString(";") { (x, y) -> "$x,$y" } }

internal val demoClosedVisits = listOf(
    DemoVisit("Caleta Cavancha", "Caleta", "33.333.333-3", "Embarcación artesanal Doña Rosa", "AOL", "Ictiómetro", 1, "08:40",
        listOf("Trachurus murphyi", "Scomber japonicus"), "Ejemplares sobre la talla mínima. Documentación de origen al día.",
        "Doña Rosa", "DEMO-01", "05:40", "120", "85.5"),
    DemoVisit("Los Verdes", "Caleta", "44.444.444-4", "Bote Don Lucho", "Veda", "Balanza", 1, "11:15",
        listOf("Cilus gilberti", "Isacia conceptionis"), "Se pesa la descarga completa y se registran las especies.",
        "Don Lucho", "DEMO-02", "06:15", "18", "64"),
    DemoVisit("Chanavayita", "Caleta", "55.555.555-5", "Lancha Estrella del Norte", "AOL", "Inspección visual", 2, "09:30",
        listOf("Engraulis ringens", "Sardinops sagax"), "Descarga con guía de despacho. Sin observaciones.",
        "Estrella del Norte", "DEMO-03", "04:50", "40", "900"),
)

internal val demoOpenVisits = listOf(
    DemoVisit("Pisagua", "Caleta", "", "Bote San Pedro", "", "Pie de metro", 0, "", listOf("Genypterus chilensis"), ""),
    DemoVisit("", "", "66.666.666-6", "Embarcación Mar Azul", "", "", 0, "", listOf("Seriola lalandi"), ""),
)

internal fun DemoVisit.request(
    documentId: String, folio: String, moment: LocalDateTime, username: String, speciesIds: List<Long>, closed: Boolean,
): InspectionRequest {
    val known = inspectionPlaces.firstOrNull { it.name == place }
    return InspectionRequest(
        documentId = documentId, folio = folio, comuna = known?.commune.orEmpty(), rut = rut, lugar = place, placeType = placeType,
        cr = true, adminMeasure = measure, unit = unit, tool = tool, eventDate = day.format(moment), eventTime = clock.format(moment),
        observations = note.ifBlank { null }, signature = demoSignature.takeIf { closed }, speciesIds = speciesIds,
        inspectors = listOf(username.trim().lowercase()),
        latitude = known?.let { "%.6f".format(Locale.ROOT, it.latitude) }, longitude = known?.let { "%.6f".format(Locale.ROOT, it.longitude) },
    )
}

internal fun demoCapture(visit: DemoVisit, inspection: InspectionRequest, speciesId: Long): JsonObject = buildJsonObject {
    put("vesselName", visit.vessel)
    put("registrationNumber", visit.registration)
    put("landingPlace", inspection.lugar)
    inspection.latitude?.let { put("latitude", it) }
    inspection.longitude?.let { put("longitude", it) }
    put("speciesId", speciesId.toString())
    put("eventDate", inspection.eventDate)
    put("eventTime", visit.caughtAt)
    put("quantity", visit.quantity)
    put("weightKg", visit.weightKg)
    put("observations", "Captura revisada en la inspección del mismo día.")
    put("sourceType", "INSPECCION")
    put("sourceDocumentId", checkNotNull(inspection.documentId))
}

private data class DemoOffender(
    val name: String, val rut: String, val address: String, val phone: String, val description: String, val hearingTime: String,
)

private val demoOffenders = listOf(
    DemoOffender("Persona Ficticia Uno", "88.888.888-8", "Calle Ficticia 123, Iquique", "+56 9 0000 0001",
        "Extracción de jurel bajo la talla mínima de extracción.", "10:00"),
    DemoOffender("Persona Ficticia Dos", "99.999.999-9", "Calle Ficticia 456, Iquique", "+56 9 0000 0002",
        "Desembarque de corvina sin acreditar su origen legal.", "11:30"),
)

internal fun demoCitation(index: Int, inspection: InspectionRequest, today: LocalDate, officer: String): JsonObject {
    val offender = demoOffenders[index % demoOffenders.size]
    return buildJsonObject {
        put("inspectionId", checkNotNull(inspection.documentId))
        put("offender", buildJsonObject {
            put("name", offender.name)
            put("rut", offender.rut)
            put("address", offender.address)
            put("phone", offender.phone)
        })
        put("court", "Juzgado de Policía Local de Iquique")
        put("issuedDate", day.format(today))
        put("officerName", officer)
        put("hearingDate", day.format(today.plusDays(14L + index)))
        put("hearingTime", offender.hearingTime)
        put("eventDate", inspection.eventDate)
        put("eventTime", inspection.eventTime)
        put("place", inspection.lugar)
        inspection.latitude?.let { put("latitude", it) }
        inspection.longitude?.let { put("longitude", it) }
        put("description", offender.description)
        put("law", "LGPA")
        put("notificationMethod", "PERSONAL")
    }
}

internal object DemoData {
    const val available = true

    fun fill(form: InspectionFormState, now: LocalDateTime = LocalDateTime.now()): InspectionFormState = form.copy(
        placeType = form.placeType.ifBlank { "Caleta" },
        eventDate = form.eventDate.ifBlank { day.format(now) },
        eventTime = form.eventTime.ifBlank { clock.format(now) },
        rut = form.rut.ifBlank { "33.333.333-3" },
        unit = form.unit.ifBlank { "Embarcación artesanal Doña Rosa" },
        adminMeasure = form.adminMeasure.ifBlank { "AOL" },
        cr = form.cr || !form.pr,
        tool = form.tool.ifBlank { "Ictiómetro" },
        cometidoNumber = form.cometidoNumber.ifBlank { "CMT-0142" },
        observations = form.observations.ifBlank { "Fiscalización de rutina. Se revisan tallas y documentación de origen." },
        signature = form.signature.ifBlank { demoSignature },
    )

    suspend fun seed(context: Context, container: AppContainer, session: LocalSession, online: Boolean): String = withContext(Dispatchers.IO) {
        require(session.role == "FISCALIZADOR") { "Usa la cuenta de fiscalizador de pruebas." }
        val photos = context.assets.list("especies").orEmpty().toSet()
        val species = container.catalogRepository.getActiveSpecies().filter { speciesPhotoFile(it.scientificName) in photos }
        require(species.size >= 3) { "Faltan especies en el teléfono. Importa las especies en el servidor y abre la app con conexión." }
        fun pick(names: List<String>, offset: Int) = names.mapNotNull { name -> species.firstOrNull { it.scientificName.equals(name, true) } }
            .ifEmpty { listOf(species[offset % species.size]) }
        val token = session.token.takeIf { online }
        val today = LocalDate.now()
        val sent = demoClosedVisits.mapIndexed { index, visit ->
            val draft = container.folioRepository.createDraft(session.userId, session.deviceId, token)
            val chosen = pick(visit.species, index)
            val moment = today.minusDays(visit.daysAgo).atTime(LocalTime.parse(visit.time))
            val request = visit.request(draft.documentId, draft.folio, moment, session.username, chosen.map { it.id }, closed = true)
            chosen.forEach { attach(context, container, draft.id, it, moment) }
            container.inspectionRepository.queueClose(session.userId, draft.id, request, session.username)
            Triple(visit, request, chosen)
        }
        demoOpenVisits.forEachIndexed { index, visit ->
            val draft = container.folioRepository.createDraft(session.userId, session.deviceId, token)
            val chosen = pick(visit.species, index + demoClosedVisits.size)
            val moment = LocalDateTime.now().minusMinutes(25L + 50L * index)
            container.inspectionRepository.saveDraft(draft.id,
                visit.request(draft.documentId, draft.folio, moment, session.username, chosen.map { it.id }, closed = false))
            if (index == demoOpenVisits.lastIndex) attach(context, container, draft.id, chosen.first(), moment)
        }
        sent.forEach { (visit, request, chosen) ->
            val report = container.fieldReports.create(session, FIELD_CAPTURE, online)
            container.fieldReports.save(session, report, demoCapture(visit, request, chosen.first().id), "", close = true,
                newPhotos = chosen.map { copy(context, it) })
        }
        sent.take(2).forEachIndexed { index, (_, request) ->
            val report = container.fieldReports.create(session, FIELD_CITATION, online)
            container.fieldReports.autosave(session, report.documentId,
                demoCitation(index, request, today, session.fullName.ifBlank { session.username }))
        }
        if (online) coroutineScope {
            container.syncRepository.syncAll(session.userId, session.deviceId, session.token, BuildConfig.VERSION_NAME, this)
        }
        "Listo: ${sent.size} inspecciones cerradas, ${demoOpenVisits.size} sin terminar, ${sent.size} capturas con fotos y " +
            "2 citaciones que solo esperan la firma." + if (online) "" else " Se enviarán cuando vuelva la conexión."
    }

    private suspend fun attach(context: Context, container: AppContainer, draftId: Long, species: CatalogSpeciesEntity, moment: LocalDateTime) {
        val photo = copy(context, species)
        container.inspectionRepository.addLocalEvidence(draftId, UUID.randomUUID().toString(), photo.fileName, photo.contentType,
            photo.size, photo.sha256, moment.atZone(ZoneId.systemDefault()).toInstant().toString(), photo.uri)
    }

    private fun copy(context: Context, species: CatalogSpeciesEntity): FieldPhoto {
        val bytes = context.assets.open("especies/${speciesPhotoFile(species.scientificName)}").use { it.readBytes() }
        val file = File(File(context.filesDir, "evidencias").apply { mkdirs() }, "evidence_${UUID.randomUUID()}.jpg")
        file.writeBytes(bytes)
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        return FieldPhoto(file.name, bytes.size, hash, Uri.fromFile(file).toString())
    }
}
