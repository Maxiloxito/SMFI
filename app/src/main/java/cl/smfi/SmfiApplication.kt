package cl.smfi

import android.app.Application
import android.content.Context
import cl.smfi.auth.LockManager
import cl.smfi.data.api.ApiClient
import cl.smfi.data.api.AuthApi
import cl.smfi.data.api.CatalogApi
import cl.smfi.data.api.InspectionApi
import cl.smfi.data.api.RealInspectionApi
import cl.smfi.data.api.RealCatalogApi
import cl.smfi.data.api.RealFolioApi
import cl.smfi.data.api.RealAuditApi
import cl.smfi.data.api.RealSyncApi
import cl.smfi.data.api.SyncApi
import cl.smfi.data.crypto.Argon2idCodeHasher
import cl.smfi.data.crypto.KeystoreCipher
import cl.smfi.data.db.SmfiDatabase
import cl.smfi.data.repository.AuthRepository
import cl.smfi.data.repository.CatalogRepository
import cl.smfi.data.repository.FolioRepository
import cl.smfi.data.repository.FieldReportRepository
import cl.smfi.data.repository.InspectionRepository
import cl.smfi.data.repository.SyncRepository
import cl.smfi.data.export.CitationExports
import cl.smfi.data.export.ExportFormat
import cl.smfi.data.export.ExportRepository
import cl.smfi.data.ocr.OcrRepository
import java.util.UUID

class SmfiApplication : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
    }
}

class AppContainer(context: Context) {
    val startedAt: java.time.Instant = java.time.Instant.now()
    val database: SmfiDatabase = SmfiDatabase.build(context)
    val cipher = KeystoreCipher()
    val apiClient = ApiClient()
    val authApi = AuthApi()
    val inspectionApi: InspectionApi = RealInspectionApi(apiClient)
    val catalogApi: CatalogApi = RealCatalogApi(apiClient)
    val syncApi: SyncApi = RealSyncApi(apiClient)
    val auditApi = RealAuditApi(apiClient)
    val repository = AuthRepository(
        api = authApi,
        database = database,
        cipher = cipher,
        hasher = Argon2idCodeHasher(),
        deviceId = DeviceId.of(context),
    )
    val catalogRepository = CatalogRepository(database, catalogApi)
    val inspectionRepository = InspectionRepository(database, inspectionApi, apiClient, cipher = cipher)
    val folioRepository = FolioRepository(database, RealFolioApi(apiClient), inspectionRepository)
    val fieldReports = FieldReportRepository(database, apiClient, cipher, folioRepository, inspectionRepository, catalogs = catalogRepository)
    internal val citationExports by lazy { CitationExports(context.applicationContext as SmfiApplication) }
    internal val ocr = OcrRepository(context.applicationContext, this)
    val syncRepository = SyncRepository(
        database = database,
        api = syncApi,
        inspectionRepository = inspectionRepository,
        context = context,
        auditApi = auditApi,
        syncCatalogs = { userId, deviceId ->
            repository.currentSession()?.takeIf { it.userId == userId && it.deviceId == deviceId && !it.locked }
                ?.let { catalogRepository.retryChanges(it) }
        },
        syncExports = { userId, deviceId ->
            repository.currentSession()?.takeIf { it.userId == userId && it.deviceId == deviceId && !it.locked }
                ?.let { session ->
                    citationExports.prepare(session)
                    if (session.role in setOf("FISCALIZADOR", "ADMINISTRADOR")) {
                        val exports = ExportRepository(context.applicationContext as SmfiApplication)
                        ocr.reconnect(session) { work, format, id -> exports.prepareOcr(session, work, ExportFormat.valueOf(format), id) }
                    }
                }
        },
    )
    val lockManager = LockManager()
}

object DeviceId {
    private const val PREFS = "smfi_device"
    private const val KEY = "device_id"

    fun of(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.getString(KEY, null)?.let { return it }
        val generated = UUID.randomUUID().toString()
        prefs.edit().putString(KEY, generated).apply()
        return generated
    }
}
