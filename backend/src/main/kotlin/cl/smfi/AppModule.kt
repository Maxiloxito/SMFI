package cl.smfi

import cl.smfi.auth.AuthService
import cl.smfi.catalog.CatalogMutationService
import cl.smfi.catalog.CatalogService
import cl.smfi.catalog.ClosureService
import cl.smfi.catalog.SpeciesService
import cl.smfi.capture.CaptureService
import cl.smfi.citation.CitationCipher
import cl.smfi.citation.CitationService
import cl.smfi.cometido.CometidoService
import cl.smfi.config.AppConfig
import cl.smfi.db.Database
import cl.smfi.folio.FolioService
import cl.smfi.inspection.InspectionService
import cl.smfi.landing.LandingService
import cl.smfi.ocr.InstitutionalOcr
import cl.smfi.ocr.OcrService
import cl.smfi.repository.AuditRepository
import cl.smfi.repository.CatalogRepository
import cl.smfi.repository.ClosureRepository
import cl.smfi.repository.CometidoRepository
import cl.smfi.repository.FolioRepository
import cl.smfi.repository.InspectionRepository
import cl.smfi.repository.SernaPassRepository
import cl.smfi.repository.SessionRepository
import cl.smfi.repository.SpeciesRepository
import cl.smfi.repository.UserRepository
import cl.smfi.security.PasswordHasher
import cl.smfi.sync.AuditEventsService
import cl.smfi.sync.SyncEvidenceService
import cl.smfi.sync.SyncService
import javax.sql.DataSource

class AppModule(
    val config: AppConfig,
    val dataSource: DataSource,
    clock: () -> java.time.Instant = java.time.Instant::now,
) {

    val users = UserRepository(dataSource)
    val sessions = SessionRepository(dataSource)
    val sernaPass = SernaPassRepository(dataSource)
    val audit = AuditRepository(dataSource)
    val hasher = PasswordHasher()

    private val citationCipher = CitationCipher.fromSecrets(config.citationEncryptionKey, config.dbPassword)
    val auth = AuthService(config, users, sessions, sernaPass, audit, hasher, citationCipher, clock)

    private val speciesRepository = SpeciesRepository(dataSource)
    private val closureRepository = ClosureRepository(dataSource)

    val species = SpeciesService(speciesRepository, audit, clock)
    val closures = ClosureService(closureRepository, speciesRepository, audit, clock)
    val catalogs = CatalogService(CatalogRepository(dataSource), speciesRepository, closureRepository, audit, clock)
    val catalogMutations = CatalogMutationService(dataSource, species, closures, audit, clock)

    private val inspectionRepository = InspectionRepository(dataSource)

    val inspections = InspectionService(dataSource, inspectionRepository, speciesRepository, users, audit, clock)

    private val cometidoRepository = CometidoRepository(dataSource)

    private val folioRepository = FolioRepository(dataSource)
    val folios = FolioService(folioRepository, audit, clock)

    val cometidos = CometidoService(dataSource, cometidoRepository, users, audit, clock)

    val landings = LandingService(dataSource, audit, clock)
    val captures = CaptureService(dataSource, audit, clock)
    val citations = CitationService(dataSource, audit, clock, citationCipher)
    val ocr = OcrService(dataSource, audit, clock, citationCipher)
    val institutionalOcr = InstitutionalOcr(config.ocrServiceUrl, config.ocrServiceToken, config.ocrTrustedProxyAddress, inspections, audit, clock)
    val sync = SyncService(dataSource, inspections, audit, clock, cometidos, landings, captures, citations, ocr)
    val syncEvidence = SyncEvidenceService(dataSource, inspections, audit, clock, cometidos, landings, captures, citations, ocr)
    val auditEvents = AuditEventsService(dataSource, audit, clock)

    companion object {
        fun fromEnvironment(): AppModule {
            val config = AppConfig.fromEnv()
            val dataSource = Database.dataSource(config)
            Database.migrate(config)
            return AppModule(config, dataSource)
        }
    }
}
