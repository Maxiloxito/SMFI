package cl.smfi

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import cl.smfi.data.api.ApiClient
import cl.smfi.data.api.EvidenceChunkRequest
import cl.smfi.data.api.EvidenceChunkResponse
import cl.smfi.data.api.EvidenceStatusResponse
import cl.smfi.data.api.FIELD_LANDING
import cl.smfi.data.api.FIELD_CAPTURE
import cl.smfi.data.api.FIELD_CITATION
import cl.smfi.data.api.FolioApi
import cl.smfi.data.api.FolioReconcileRequest
import cl.smfi.data.api.FolioReconcileResponse
import cl.smfi.data.api.RealInspectionApi
import cl.smfi.data.api.SyncApi
import cl.smfi.data.api.SyncBatchRequest
import cl.smfi.data.api.SyncBatchResponse
import cl.smfi.data.api.SyncOperation
import cl.smfi.data.api.SyncOperationResult
import cl.smfi.data.api.SyncStatus
import cl.smfi.data.db.LocalSessionEntity
import cl.smfi.data.db.ReservedFolioEntity
import cl.smfi.data.db.SmfiDatabase
import cl.smfi.data.repository.FieldReportRepository
import cl.smfi.data.repository.FolioRepository
import cl.smfi.data.repository.InspectionRepository
import cl.smfi.data.repository.LocalSession
import cl.smfi.data.repository.SyncRepository
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.time.Instant
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class FieldReportOfflineTest {
    @Test
    fun landingRetriesAfterRoomReopen() = verifyRoundTrip(
        FIELD_LANDING, "CDE-000035", "SINCRONIZADO", "observations", "Completar detalle", """{
            "vesselType":"ARTESANAL","eventDate":"2026-11-26","entryTime":"08:00","exitTime":"12:00",
            "vesselName":"Bote","representativeName":"Armador","landingPlace":"Caleta","operationType":"NORMAL",
            "unloadingStartDate":"2026-11-26","unloadingStartTime":"08:30","unloadingEndDate":"2026-11-26","unloadingEndTime":"10:00",
            "curNumber":"CUR-1","plant":"Planta","totalUnloaded":2,"signatureRefusal":true,"signatureInspector":"0,0;40,42",
            "summary":[{"speciesId":1,"samples":1,"boxes":2,"average":1,"subtotal":1,"factor":2}]
        }"""
    )

    @Test
    fun captureRetriesAfterRoomReopen() = verifyRoundTrip(
        FIELD_CAPTURE, "CAP-000035", "SINCRONIZADO", "observations", "", """{
            "vesselName":"Bote","registrationNumber":"AA101","landingPlace":"Caleta","eventDate":"2026-11-26","eventTime":"10:00",
            "speciesName":"Especie local","quantity":4,"weightKg":2.5
        }"""
    )

    @Test
    fun citationRetriesAfterRoomReopen() = verifyRoundTrip(
        FIELD_CITATION, "CIT-000035", "PENDIENTE", "description", "", """{
            "inspectionId":"345a9bd3-ef81-4515-9b77-f572ccb66dcc",
            "offender":{"name":"Persona de prueba","rut":"12.345.678-5","address":"Domicilio de prueba","phone":"+56912345678"},
            "court":"Juzgado","eventDate":"2026-11-26","eventTime":"10:00","issuedDate":"2026-11-26",
            "hearingDate":"2026-12-01","hearingTime":"09:00","place":"Caleta","law":"LGPA","notificationMethod":"PERSONAL",
            "description":"Descripción inicial","officerName":"Fiscal","officerSignature":"0,0;40,42"
        }"""
    )

    private fun verifyRoundTrip(type: String, folio: String, finalStatus: String, editField: String, reason: String, raw: String) = runBlocking<Unit> {
        val context: Context = ApplicationProvider.getApplicationContext()
        val name = "field-${UUID.randomUUID().toString().take(8)}.db"
        val apiClient = ApiClient()
        val now = Instant.parse("2026-11-26T12:00:00Z")
        val time = now.toString()
        val expiry = now.plusSeconds(3600).toString()
        val me = LocalSession("token", 1, "uno", "Uno", "FISCALIZADOR", "device", time, expiry, expiry, time, true, false)
        val stored = LocalSessionEntity(tokenEncrypted = "token", userId = 1, username = "uno", fullName = "Uno",
            role = "FISCALIZADOR", deviceId = "device", createdAt = time, expiresAt = expiry, absoluteExpiresAt = expiry,
            lastRenewedAt = time, rememberMe = true)
        val server = LosingSyncApi(time, folio)
        val folioApi = object : FolioApi {
            override suspend fun assign(token: String, deviceId: String, key: String) = error("offline")
            override suspend fun reserve(token: String, deviceId: String) = error("offline")
        }
        fun open() = Room.databaseBuilder(context, SmfiDatabase::class.java, name).build()
        fun inspections(db: SmfiDatabase) = InspectionRepository(db, RealInspectionApi(apiClient), apiClient, clock = { now })
        fun fields(db: SmfiDatabase, inspections: InspectionRepository) =
            FieldReportRepository(db, apiClient, null, FolioRepository(db, folioApi, inspections), inspections) { now }
        fun sync(db: SmfiDatabase, inspections: InspectionRepository) = SyncRepository(db, server, inspections, clock = { now }, context = context)
        val data = Json.decodeFromString<JsonObject>(raw)
        try {
            var db = open()
            val id = try {
                db.sessionDao().upsert(stored)
                db.reservedFolioDao().insert(listOf(ReservedFolioEntity(me.userId, me.deviceId, type, 35)))
                val inspections = inspections(db)
                val reports = fields(db, inspections)
                val blank = reports.create(me, type, online = false)
                val first = reports.save(me, blank, data, "", close = false, emptyList())
                assertEquals(folio, first.folio)
                assertTrue(reports.visible(2, me.deviceId, type).isEmpty())
                sync(db, inspections).syncAll(me.userId, me.deviceId, me.token, "test", this)
                val local = reports.detail(me, type, first.documentId)!!
                reports.save(me, local, JsonObject(data + (editField to JsonPrimitive("Texto actualizado"))),
                    reason, close = true, emptyList())
                first.documentId
            } finally {
                db.close()
            }
            db = open()
            try {
                val inspections = inspections(db)
                sync(db, inspections).syncAll(me.userId, me.deviceId, me.token, "test", this)
                val final = fields(db, inspections).visible(me.userId, me.deviceId, type).single()
                assertEquals(id, final.documentId)
                assertEquals(finalStatus, final.status)
                assertEquals(3, final.version)
                assertEquals(server.sent[0], server.sent[1])
                assertEquals(listOf("CREATE", "CREATE", "UPDATE", "CLOSE"), server.sent.map { it.action.name })
                assertEquals(listOf(0, 0, 1, 2), server.sent.map { it.baseVersion })
                assertEquals(3, server.receipts.size)
            } finally {
                db.close()
            }
        } finally {
            context.deleteDatabase(name)
            apiClient.close()
        }
    }

    private class LosingSyncApi(val time: String, val folio: String) : SyncApi {
        val sent = mutableListOf<SyncOperation>()
        val receipts = mutableMapOf<String, SyncOperationResult>()
        override suspend fun submitBatch(token: String, request: SyncBatchRequest): SyncBatchResponse {
            val operation = request.operations.single()
            sent += operation
            val prior = receipts[operation.operationId]
            if (prior != null) return SyncBatchResponse(listOf(prior.copy(status = SyncStatus.ALREADY_APPLIED)), time)
            val result = SyncOperationResult(operation.operationId, SyncStatus.APPLIED, receipts.size + 1,
                documentId = operation.documentId, folio = folio, folioStatus = "DEFINITIVO")
            receipts[operation.operationId] = result
            if (sent.size == 1) throw IOException("Respuesta perdida")
            return SyncBatchResponse(listOf(result), time)
        }
        override suspend fun reconcileFolio(token: String, request: FolioReconcileRequest): FolioReconcileResponse = error("folio reservado")
        override suspend fun getEvidenceStatus(token: String, documentId: String, evidenceId: String): EvidenceStatusResponse = error("sin fotos")
        override suspend fun uploadEvidenceChunk(token: String, request: EvidenceChunkRequest): EvidenceChunkResponse = error("sin fotos")
    }
}
