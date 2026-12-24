package cl.smfi.ui

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import cl.smfi.DeviceId
import cl.smfi.SmfiApplication
import cl.smfi.auth.SessionPolicy
import cl.smfi.data.api.InspectionRequest
import cl.smfi.data.api.InspectionResponse
import cl.smfi.data.api.ArchiveInspectionRequest
import cl.smfi.data.repository.InspectionFilters
import cl.smfi.data.repository.InspectionInboxItem
import cl.smfi.data.repository.InspectionLocalEdit
import cl.smfi.data.repository.inspectionChanges
import cl.smfi.data.repository.toRequest
import cl.smfi.data.db.CatalogSpeciesEntity
import cl.smfi.data.db.InspectionDraftEntity
import cl.smfi.data.db.InspectionEvidenceLocalEntity
import cl.smfi.data.db.SyncQueueEntity
import cl.smfi.data.repository.SyncRepository
import cl.smfi.data.repository.toInboxItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import cl.smfi.data.api.FIELD_COMETIDO
import cl.smfi.data.api.FIELD_LANDING
import cl.smfi.data.api.FIELD_CAPTURE
import cl.smfi.data.api.isFieldReport
import cl.smfi.data.repository.inspectionInbox
import cl.smfi.data.export.ExportDownload
import cl.smfi.data.export.ExportFormat
import cl.smfi.data.export.ExportRepository

data class InspectionUiState(
    val drafts: List<InspectionDraftEntity> = emptyList(),
    val inbox: List<InspectionInboxItem> = emptyList(),
    val pendingInbox: List<InspectionInboxItem> = emptyList(),
    val filters: InspectionFilters = InspectionFilters(),
    val hasMore: Boolean = false,
    val searching: Boolean = false,
    val searchError: String? = null,
    val selectedItem: InspectionInboxItem? = null,
    val serverDetail: InspectionResponse? = null,
    val detailRequest: InspectionRequest? = null,
    val localHistory: List<InspectionLocalEdit> = emptyList(),
    val newDraft: Boolean = false,
    val failedOperation: SyncQueueEntity? = null,
    val evidenceToReplace: InspectionEvidenceLocalEntity? = null,
    val folioBalance: Int = 0,
    val closePending: Boolean = false,
    val selectedDraft: InspectionDraftEntity? = null,
    val evidences: List<InspectionEvidenceLocalEntity> = emptyList(),
    val species: List<CatalogSpeciesEntity> = emptyList(),
    val isLoading: Boolean = false,
    val error: String? = null,
    val notice: String? = null,
    val syncState: SyncRepository.SyncState = SyncRepository.SyncState.Idle,
    val catalogStale: Boolean = false,
    val catalogLastUpdated: String? = null,
    val catalogRefreshing: Boolean = false,
    val catalogError: String? = null,
    val catalogPlaces: List<String> = emptyList(),
    val catalogUnits: List<String> = emptyList(),
)

class InspectionViewModel(
    application: Application,
    private val userId: Long,
) : AndroidViewModel(application) {

    private val container = (application as SmfiApplication).container
    private val inspectionRepository = container.inspectionRepository
    private val fieldReports = container.fieldReports
    private val folioRepository = container.folioRepository
    private val catalogRepository = container.catalogRepository
    private val syncRepository = container.syncRepository
    private val authRepository = container.repository
    private val connectivity = AndroidConnectivity(application)
    private val deviceId = DeviceId.of(application)
    private var searchJob: Job? = null
    private var page = 0
    private var searchGeneration = 0
    private var remoteItems: List<InspectionInboxItem>? = null
    private var online = false
    private var detailJob: Job? = null

    private val _state = MutableStateFlow(InspectionUiState())
    val state: StateFlow<InspectionUiState> = _state
    internal val listExport = MutableStateFlow<ExportDownload?>(null)

    init {
        viewModelScope.launch {
            folioRepository.observeBalance(userId, deviceId).collect { balance ->
                _state.update { it.copy(folioBalance = balance) }
            }
        }
        viewModelScope.launch {
            refreshSpeciesFromRoom()
            if (_state.value.catalogStale && connectivity.isOnline()) refreshCatalogs(full = false)
        }
        viewModelScope.launch {
            container.database.catalogMetadataDao().observe().collect {
                if (currentSession() != null) refreshSpeciesFromRoom()
            }
        }
        viewModelScope.launch {
            syncRepository.syncState.collect { syncState ->
                val owner = when (syncState) {
                    is SyncRepository.SyncState.Syncing -> syncState.userId
                    is SyncRepository.SyncState.Completed -> syncState.userId
                    is SyncRepository.SyncState.Error -> syncState.userId
                    SyncRepository.SyncState.Idle -> userId
                }
                if (owner == userId) {
                    _state.update { it.copy(syncState = syncState) }
                    if (syncState is SyncRepository.SyncState.Completed && currentSession() != null) {
                        readDrafts()
                        _state.value.selectedDraft?.let { readEvidences(it.id) }
                        val detail = _state.value.selectedItem
                        if (syncState.hadWork && detail != null && _state.value.selectedDraft == null) openDetail(detail)
                    }
                }
            }
        }
    }

    private suspend fun currentSession() = authRepository.currentSession()?.takeIf {
        it.userId == userId && it.deviceId == deviceId && !it.locked &&
            SessionPolicy.canUnlockOffline(it.expiresAt, it.absoluteExpiresAt, java.time.Instant.now())
    }

    private suspend fun ownedDraft(draftId: Long) =
        inspectionRepository.findDraftById(draftId)?.takeIf { it.userId == userId && it.deviceId == deviceId }

    fun loadDrafts() {
        viewModelScope.launch {
            try {
                if (currentSession() == null) {
                    _state.update { it.copy(drafts = emptyList(), selectedDraft = null, evidences = emptyList()) }
                } else {
                    readDrafts()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportFailure("No se pudieron cargar los borradores.", e)
            }
        }
    }

    private suspend fun readDrafts() {
        val drafts = inspectionRepository.getAllDrafts(userId).filter { it.deviceId == deviceId }
        val pending = inspectionInbox(inspectionRepository.pendingInbox(userId, deviceId),
            fieldRows(null).filter { it.local }, InspectionFilters())
        _state.update { state ->
            state.copy(drafts = drafts, pendingInbox = pending, selectedDraft = drafts.firstOrNull { it.id == state.selectedDraft?.id })
        }
        readInbox()
    }

    private suspend fun readInbox() {
        val filters = _state.value.filters
        val generation = searchGeneration
        val inspections = inspectionRepository.inbox(userId, deviceId, filters, remoteItems)
        val reports = inspectionInbox(emptyList(), fieldRows(filters.documentType), filters)
        val inbox = inspectionInbox(inspections, reports, filters, serverFiltered = true)
        _state.update { if (searchGeneration == generation) it.copy(inbox = inbox) else it }
    }

    private suspend fun fieldRows(type: String?): List<InspectionInboxItem> =
        listOf(FIELD_COMETIDO, FIELD_LANDING, FIELD_CAPTURE).filter { type == null || it == type }
            .flatMap { fieldReports.visible(userId, deviceId, it).map { report -> report.toInboxItem() } }

    fun setOnline(available: Boolean) {
        online = available
        search(_state.value.filters)
    }

    fun search(filters: InspectionFilters, audit: Boolean = true) {
        val normalized = try { filters.normalized() } catch (_: IllegalArgumentException) {
            _state.update { it.copy(searchError = "Revisa el rango de fechas.") }
            return
        } catch (_: java.time.DateTimeException) {
            _state.update { it.copy(searchError = "Ingresa fechas válidas en formato DD/MM/AAAA o AAAA-MM-DD.") }
            return
        }
        searchGeneration++
        searchJob?.cancel()
        remoteItems = null
        page = 0
        _state.update { it.copy(filters = normalized, hasMore = false, searchError = null) }
        fetchPage(audit)
    }

    fun loadMore() {
        if (_state.value.hasMore && !_state.value.searching) fetchPage(audit = false)
    }

    private fun fetchPage(audit: Boolean) {
        val filters = _state.value.filters
        val generation = searchGeneration
        _state.update { it.copy(searching = true) }
        searchJob = viewModelScope.launch {
            try {
                val session = currentSession() ?: return@launch
                var serverAudited = false
                if (online && filters.status != "ARCHIVADO" && (filters.documentType == null || !isFieldReport(filters.documentType))) {
                    try {
                        val result = inspectionRepository.inboxPage(userId, session.token, filters, page + 1)
                        remoteItems = (remoteItems.orEmpty() + result.items.map { it.toInboxItem() }).distinctBy { it.documentId }
                        page = result.page
                        serverAudited = true
                        _state.update {
                            it.copy(hasMore = result.items.isNotEmpty() && page.toLong() * result.pageSize < result.total)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        remoteItems = null
                        _state.update { it.copy(hasMore = false, searchError = "No se pudo consultar al servidor. Se muestran las copias guardadas.") }
                    }
                }
                readInbox()
                if (online && audit) {
                    val types = listOf(FIELD_COMETIDO, FIELD_LANDING, FIELD_CAPTURE)
                        .filter { (filters.documentType == null || it == filters.documentType) && (it != FIELD_CAPTURE || session.role == "FISCALIZADOR") }
                    for (type in types) {
                        try {
                            fieldReports.refresh(userId, type, session.token)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            _state.update { it.copy(searchError = "No se pudieron actualizar todos los documentos. Se muestran las copias guardadas.") }
                        }
                    }
                    readInbox()
                }
                if (audit && !serverAudited) {
                    val details = buildJsonObject {
                        put("criteria", Json.encodeToJsonElement(InspectionFilters.serializer(), filters))
                        put("results", _state.value.inbox.size)
                    }
                    inspectionRepository.auditInspection(userId, deviceId, "INSPECTION_SEARCHED", null, details.toString())
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportFailure("No se pudieron cargar las inspecciones guardadas.", e)
            } finally {
                if (searchGeneration == generation) _state.update { it.copy(searching = false) }
            }
        }
    }

    private suspend fun refreshSpeciesFromRoom() {
        try {
            val species = catalogRepository.getActiveSpecies()
            val stale = catalogRepository.isCatalogStale("ESPECIES") ||
                catalogRepository.isCatalogStale("VEDAS") ||
                catalogRepository.isCatalogStale("UNIDADES_TERRITORIALES") ||
                catalogRepository.isCatalogStale("PUERTOS")
            val updated = catalogRepository.getSpeciesCatalogUpdatedAt()
            val locations = catalogRepository.getLocations()
            _state.update { it.copy(species = species, catalogStale = stale, catalogLastUpdated = updated,
                catalogPlaces = locations.filter { location -> location.level != "UNIDAD" }.map { location -> location.name },
                catalogUnits = locations.filter { location -> location.level == "UNIDAD" }.map { location -> location.name }) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("SMFI", "Lectura de catálogos: ${e.javaClass.simpleName}")
            _state.update { it.copy(catalogError = "No se pudo leer el catálogo local.") }
        }
    }

    internal fun observeInspectionVedas(eventDate: String, eventTime: String, place: String, speciesIds: List<Long>) =
        container.database.catalogMetadataDao().observe().map {
            try {
                catalogRepository.inspectionVedas(eventDate, eventTime, place, speciesIds)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("SMFI", "Lectura de vedas locales: ${e.javaClass.simpleName}")
                _state.update { it.copy(catalogError = "No se pudo leer el catálogo local.") }
                emptyList()
            }
        }

    fun refreshCatalogs(full: Boolean = true) {
        if (_state.value.catalogRefreshing) return
        _state.update { it.copy(catalogRefreshing = true, catalogError = null, notice = null) }
        viewModelScope.launch {
            try {
                val session = currentSession()
                if (session == null) {
                    _state.update { it.copy(catalogError = "Tu sesión ya no está disponible.") }
                    return@launch
                }
                when {
                    !full -> catalogRepository.refreshForSession(session)
                    session.role == "ADMINISTRADOR" && connectivity.isOnline() -> {
                        catalogRepository.refreshForSession(session, force = true)
                        _state.update { it.copy(notice = "Catálogos actualizados.") }
                    }
                    else -> _state.update { it.copy(notice = "Se volvió a leer la copia local.") }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("SMFI", "Descarga de catálogos: ${e.javaClass.simpleName}")
                _state.update { it.copy(catalogError = "No se pudieron actualizar los catálogos. Revisa la conexión y vuelve a intentar.") }
            } finally {
                _state.update { it.copy(catalogRefreshing = false) }
            }
            refreshSpeciesFromRoom()
        }
    }

    fun createNewDraft() = launchChange("No se pudo crear el borrador.") {
        val session = checkNotNull(currentSession()?.takeIf { it.role == "FISCALIZADOR" })
        val draft = folioRepository.createDraft(userId, deviceId, session.token.takeIf { online })
        readDrafts()
        _state.update { it.copy(newDraft = true) }
        selectDraft(draft)
        if (online) viewModelScope.launch { folioRepository.replenish(userId, deviceId, session.token) }
    }

    internal fun exportList(format: ExportFormat) = launchChange("No se pudo generar el archivo de la lista.") {
        val session = checkNotNull(currentSession())
        val filters = _state.value.filters
        var partial = !online
        val remote = if (online && filters.status != "ARCHIVADO" && (filters.documentType == null || !isFieldReport(filters.documentType))) {
            try {
                val all = mutableListOf<InspectionInboxItem>()
                var number = 1
                while (number <= 100) {
                    val result = inspectionRepository.inboxPage(userId, session.token, filters, number)
                    all += result.items.map { it.toInboxItem() }
                    if (result.items.isEmpty() || number.toLong() * result.pageSize >= result.total) break
                    number++
                }
                all.distinctBy { it.documentId }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                partial = true
                null
            }
        } else null
        val inspections = inspectionRepository.inbox(userId, deviceId, filters, remote)
        val rows = inspectionInbox(inspections, inspectionInbox(emptyList(), fieldRows(filters.documentType), filters), filters, serverFiltered = true)
        val species = _state.value.species.associate { it.id to it.commonName }
        val file = ExportRepository(getApplication()).exportTable(session, inboxExport(filters, rows, species), format, partial)
        listExport.value = file
    }

    fun dismissListExport() { listExport.value = null }

    fun openDetail(item: InspectionInboxItem) {
        detailJob?.cancel()
        _state.update { it.copy(selectedItem = item, serverDetail = null, detailRequest = null, localHistory = emptyList(), failedOperation = null, error = null, notice = null) }
        detailJob = viewModelScope.launch {
            try {
                val session = currentSession() ?: return@launch
                var audited = false
                val local = inspectionRepository.findDraftByDocumentId(item.documentId, userId)?.takeIf { it.deviceId == deviceId }
                var server = inspectionRepository.cachedInspection(userId, item.documentId)
                showDetail(item, local, server)
                if (online && (item.serverId != null || local?.serverVersion != null)) {
                    try {
                        server = inspectionRepository.refreshInspection(userId, session.token, item)
                        audited = true
                        showDetail(item, local, server)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        _state.update { it.copy(notice = "No se pudo actualizar el detalle desde el servidor.") }
                    }
                }
                if (!audited) inspectionRepository.auditInspection(
                    userId, deviceId, "INSPECTION_VIEWED", item.documentId, buildJsonObject { put("folio", item.folio) }.toString(),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportFailure("No se pudo abrir la inspección.", e)
            }
        }
    }

    private suspend fun showDetail(item: InspectionInboxItem, local: InspectionDraftEntity?, server: InspectionResponse?) {
        val operations = inspectionRepository.outstandingOperations(userId, deviceId, item.documentId)
        val useLocal = local != null && (operations.isNotEmpty() || server == null || local.serverVersion == null ||
                local.serverVersion > server.version || local.lastSyncError != null ||
                local.status !in setOf("SINCRONIZADO", "CERRADA"))
        val request = if (useLocal) {
            inspectionJson.decodeFromString<InspectionRequest>(checkNotNull(local).payloadJson)
        } else server?.toRequest()
        val history = inspectionRepository.localHistory(userId, item.documentId, server)
        val evidences = local?.let { inspectionRepository.getLocalEvidences(it.id) }.orEmpty()
        val failed = syncRepository.failedOperation(userId, deviceId, item.documentId)
        val updatedItem = when {
            useLocal -> checkNotNull(local).toInboxItem(checkNotNull(request), server?.toInboxItem(), operations.isNotEmpty())
            server != null -> server.toInboxItem().copy(draftId = local?.id)
            else -> item
        }
        _state.update {
            if (it.selectedItem?.documentId == item.documentId) it.copy(
                selectedItem = updatedItem, serverDetail = server, detailRequest = request, localHistory = history, evidences = evidences,
                failedOperation = failed, closePending = operations.any { op -> op.action == "CLOSE" },
            ) else it
        }
    }

    fun closeDetail() {
        detailJob?.cancel()
        _state.update { it.copy(selectedItem = null, serverDetail = null, detailRequest = null, localHistory = emptyList(),
            failedOperation = null, evidenceToReplace = null, evidences = emptyList(), error = null) }
    }

    fun editDetail() = launchChange("No se pudo abrir la edición.") {
        check(currentSession()?.role == "FISCALIZADOR")
        val item = checkNotNull(_state.value.selectedItem)
        check(item.status != "ANULADO")
        val remote = _state.value.serverDetail
        val draft = if (remote != null && _state.value.failedOperation == null) inspectionRepository.prepareEdit(userId, deviceId, remote)
            else checkNotNull(inspectionRepository.findDraftByDocumentId(item.documentId, userId)?.takeIf { it.deviceId == deviceId })
        selectDraft(draft)
    }

    fun continueDraft(documentId: String) = launchChange("No se pudo abrir el borrador.") {
        check(currentSession()?.role == "FISCALIZADOR")
        val draft = inspectionRepository.findDraftByDocumentId(documentId, userId)?.takeIf { it.deviceId == deviceId }
        if (draft == null) _state.update { it.copy(error = "No se encontró el borrador en este equipo.") } else selectDraft(draft)
    }

    fun leaveForm() {
        if (_state.value.newDraft) {
            _state.value.selectedDraft?.let { deleteDraft(it.id) }
        } else selectDraft(null)
    }

    fun autosave(draftId: Long, request: InspectionRequest) {
        viewModelScope.launch {
            try {
                val draft = ownedDraft(draftId) ?: return@launch
                inspectionRepository.autosaveDraft(draftId, request.copy(documentId = draft.documentId, folio = draft.folio))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("SMFI", "Autoguardado: ${e.javaClass.simpleName}")
            }
        }
    }

    fun saveEdit(draftId: Long, request: InspectionRequest) = launchChange("No se pudieron guardar los cambios.") {
        val session = checkNotNull(currentSession()?.takeIf { it.role == "FISCALIZADOR" })
        val updated = inspectionRepository.saveInspectionEdit(userId, deviceId, draftId, request, session.username)
        readDrafts()
        selectDraft(null)
        _state.value.selectedItem?.let { showDetail(it, updated, _state.value.serverDetail) }
        _state.update { it.copy(notice = "Cambios guardados. Listo para sincronizar.") }
        if (online) syncAfterSave()
    }

    fun correctEdit(draftId: Long, request: InspectionRequest) = launchChange("No se pudo corregir el envío.") {
        val session = checkNotNull(currentSession()?.takeIf { it.role == "FISCALIZADOR" })
        val item = checkNotNull(_state.value.selectedItem)
        val draft = checkNotNull(ownedDraft(draftId))
        val failed = checkNotNull(_state.value.failedOperation?.takeIf { it.documentId == draft.documentId })
        val server = if (online && failed.action != "CREATE") inspectionRepository.refreshInspection(userId, session.token, item)
            else _state.value.serverDetail?.takeIf { it.version >= (failed.serverVersion ?: 0) }
        val base = inspectionRepository.editBase(userId, draft.documentId, failed.operationId)
        val updated = syncRepository.correctOperation(
            userId, deviceId, failed.operationId, request, server?.toRequest(), server?.version, base, server?.status, session.username,
        )
        readDrafts()
        selectDraft(null)
        showDetail(item, updated, server)
        _state.update { it.copy(notice = "Corrección guardada para sincronizar.") }
        if (online) syncAfterSave()
    }

    fun reviewDetail() = changeServerDetail { token, id -> inspectionRepository.reviewInspectionOnline(token, id) }

    fun archiveDetail(reason: String) = changeServerDetail { token, id ->
        inspectionRepository.archiveInspectionOnline(token, id, ArchiveInspectionRequest(reason.trim(), confirm = true))
    }

    private fun changeServerDetail(action: suspend (String, Long) -> InspectionResponse) =
        launchChange("No se pudo actualizar la inspección en el servidor.") {
            val session = checkNotNull(currentSession()?.takeIf { it.role == "ADMINISTRADOR" && online })
            val item = checkNotNull(_state.value.selectedItem)
            val server = action(session.token, checkNotNull(item.serverId))
            inspectionRepository.cache(userId, server)
            showDetail(item, null, server)
            search(_state.value.filters, audit = false)
        }

    private fun syncAfterSave() {
        viewModelScope.launch {
            val session = currentSession() ?: return@launch
            syncRepository.syncAll(userId, deviceId, session.token, "2.0.0", viewModelScope, trigger = "GUARDADO")
        }
    }

    fun updateDraft(draftId: Long, request: InspectionRequest, markReady: Boolean = false, isClose: Boolean = false) =
        launchChange("No se pudo guardar la inspección. Revisa los datos e inténtalo de nuevo.") {
            val session = checkNotNull(currentSession()?.takeIf { it.role == "FISCALIZADOR" })
            val draft = checkNotNull(ownedDraft(draftId))
            if (draft.status == "CERRADA") {
                _state.update { it.copy(error = "La inspección ya está cerrada.") }
                return@launchChange
            }
            val payload = request.copy(documentId = draft.documentId, folio = draft.folio)
            val notice = when {
                isClose -> {
                    inspectionRepository.queueClose(userId, draftId, payload, session.username)
                    "Cierre en cola."
                }
                markReady && draft.serverVersion != null -> {
                    inspectionRepository.saveDraftAndEnqueue(
                        userId, deviceId, draft.documentId, payload, "UPDATE", draft.serverVersion,
                    )
                    "Listo para sincronizar."
                }
                markReady -> {
                    if (!inspectionRepository.markReadyAndEnqueueCreate(draftId, payload)) {
                        _state.update { it.copy(error = "No se pudo marcar como lista para sincronizar.") }
                        return@launchChange
                    }
                    "Listo para sincronizar."
                }
                else -> {
                    if (!inspectionRepository.saveDraft(draftId, payload)) {
                        _state.update { it.copy(error = "No se pudo guardar. Espera a que termine el envío.") }
                        return@launchChange
                    }
                    "Borrador guardado."
                }
            }
            readDrafts()
            _state.update { it.copy(selectedDraft = null, evidences = emptyList(), notice = notice, newDraft = false) }
            _state.value.selectedItem?.let { item ->
                showDetail(item, inspectionRepository.findDraftById(draftId), _state.value.serverDetail)
            }
            if (online && (markReady || isClose)) syncAfterSave()
        }

    fun deleteDraft(draftId: Long) = launchChange("No se pudo eliminar el borrador.") {
        check(currentSession()?.role == "FISCALIZADOR")
        checkNotNull(ownedDraft(draftId))
        val selected = _state.value.selectedDraft?.id == draftId
        inspectionRepository.deleteDraft(draftId)
        readDrafts()
        _state.update {
            if (selected) {
                it.copy(selectedDraft = null, evidences = emptyList(), selectedItem = null, newDraft = false, notice = "Borrador eliminado.")
            } else {
                it.copy(notice = "Borrador eliminado.")
            }
        }
    }

    fun selectDraft(draft: InspectionDraftEntity?) {
        if (draft != null && (draft.userId != userId || draft.deviceId != deviceId)) return
        _state.update { it.copy(selectedDraft = draft, evidences = emptyList(), error = null) }
        if (draft != null) {
            viewModelScope.launch {
                try {
                    if (currentSession() != null) readEvidences(draft.id)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    reportFailure("No se pudieron leer las fotos de la inspección.", e)
                }
            }
        }
    }

    private suspend fun readEvidences(draftId: Long) {
        val evidences = inspectionRepository.getLocalEvidences(draftId)
        _state.update { if (it.selectedDraft?.id == draftId) it.copy(evidences = evidences) else it }
    }

    fun checkEvidence(evidence: InspectionEvidenceLocalEntity) = launchChange("No se pudo verificar la foto. Revisa la conexión y vuelve a intentar.") {
        val session = checkNotNull(currentSession()?.takeIf { it.role == "FISCALIZADOR" && online })
        val draft = checkNotNull(ownedDraft(evidence.draftId))
        val applied = syncRepository.recoverEvidenceReceipt(userId, deviceId, draft.id, evidence.id, session.token)
        if (applied) {
            _state.value.selectedItem?.let { showDetail(it, draft, _state.value.serverDetail) }
            _state.update { it.copy(notice = "El servidor ya recibió la foto.") }
            syncAfterSave()
        } else if (_state.value.serverDetail?.status == "SINCRONIZADO") {
            _state.update { it.copy(error = "La inspección ya está cerrada en el servidor.") }
        } else _state.update { it.copy(evidenceToReplace = evidence) }
    }

    fun dismissEvidenceReplacement() { _state.update { it.copy(evidenceToReplace = null) } }

    fun addLocalEvidence(
        draftId: Long,
        evidenceId: String,
        fileName: String,
        contentType: String,
        sizeBytes: Int,
        sha256: String,
        capturedAt: String,
        contentUri: String,
        replaces: Long? = null,
    ) = launchChange("No se pudo guardar la foto.") {
        check(currentSession()?.role == "FISCALIZADOR")
        val draft = checkNotNull(ownedDraft(draftId))
        if (draft.status == "ANULADO" || draft.status == "CERRADA" && replaces == null) return@launchChange
        if (sizeBytes !in 1..SyncRepository.MAX_EVIDENCE_BYTES ||
            replaces == null && inspectionRepository.getLocalEvidences(draftId).size >= 5
        ) {
            _state.update { it.copy(error = "Se permiten hasta 5 fotos de 500 KiB cada una.") }
            return@launchChange
        }
        inspectionRepository.addLocalEvidence(draftId, evidenceId, fileName, contentType, sizeBytes, sha256, capturedAt, contentUri, replaces)
        if (replaces == null) readEvidences(draftId)
        else {
            _state.value.selectedItem?.let { showDetail(it, draft, _state.value.serverDetail) }
            if (online) syncAfterSave()
        }
        _state.update { it.copy(notice = "Foto guardada.", evidenceToReplace = null) }
    }

    fun syncAll(manual: Boolean = true) = launchChange("No se pudo sincronizar. Revisa la conexión y vuelve a intentar.") {
        val session = checkNotNull(currentSession())
        syncRepository.syncAll(userId, deviceId, session.token, "2.0.0", viewModelScope)
        val result = syncRepository.syncState.value
        if (manual && result is SyncRepository.SyncState.Completed && !result.hadWork) {
            _state.update { it.copy(notice = "No hay envíos pendientes.") }
        }
        readDrafts()
        _state.value.selectedDraft?.let { readEvidences(it.id) }
    }

    private fun launchChange(message: String, change: suspend () -> Unit) {
        if (_state.value.isLoading) return
        _state.update { it.copy(isLoading = true, error = null, notice = null) }
        viewModelScope.launch {
            try {
                change()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportFailure(if (e is IllegalArgumentException || e is IllegalStateException) e.message ?: message else message, e)
            } finally {
                _state.update { it.copy(isLoading = false) }
            }
        }
    }

    private fun reportFailure(message: String, exception: Exception) {
        Log.w("SMFI", "$message (${exception.javaClass.simpleName})")
        _state.update { it.copy(error = message) }
    }
}

data class InspectionFormState(
    val comuna: String = "",
    val rut: String = "",
    val lugar: String = "",
    val placeType: String = "",
    val cr: Boolean = false,
    val pr: Boolean = false,
    val adminMeasure: String = "",
    val unit: String = "",
    val tool: String = "",
    val eventDate: String = "",
    val eventTime: String = "",
    val observations: String = "",
    val signature: String = "",
    val cometidoNumber: String = "",
    val speciesIds: List<Long> = emptyList(),
    val inspectors: List<String> = emptyList(),
    val folio: String = "",
    val folioStatus: String = "",
    val documentId: String = "",
    val operationId: String = "",
    val version: Int = 1,
    val status: String = "BORRADOR",
    val reason: String = "",
    val errors: Map<String, String> = emptyMap(),
    val latitude: String = "",
    val longitude: String = "",
) {
    fun toRequest(): InspectionRequest = InspectionRequest(
        documentId = documentId,
        documentType = "INSPECCION",
        folio = folio,
        comuna = comuna,
        rut = rut,
        lugar = lugar,
        placeType = placeType,
        cr = cr,
        pr = pr,
        adminMeasure = adminMeasure,
        unit = unit,
        tool = tool,
        eventDate = eventDate,
        eventTime = eventTime,
        observations = observations.ifBlank { null },
        signature = signature.ifBlank { null },
        cometidoNumber = cometidoNumber.ifBlank { null },
        speciesIds = speciesIds,
        inspectors = inspectors,
        reason = reason.ifBlank { null },
        latitude = latitude.ifBlank { null },
        longitude = longitude.ifBlank { null },
    )

    fun isValid(): Boolean {
        val errs = mutableMapOf<String, String>()
        if (comuna.isBlank()) errs["comuna"] = "Obligatorio"
        if (rut.isBlank()) errs["rut"] = "Obligatorio"
        if (lugar.isBlank()) errs["lugar"] = "Obligatorio"
        if (placeType.isBlank()) errs["placeType"] = "Obligatorio"
        if (adminMeasure.isBlank()) errs["adminMeasure"] = "Obligatorio"
        if (unit.isBlank()) errs["unit"] = "Obligatorio"
        if (tool.isBlank()) errs["tool"] = "Obligatorio"
        if (eventDate.isBlank()) errs["eventDate"] = "Obligatorio"
        if (eventTime.isBlank()) errs["eventTime"] = "Obligatorio"
        if (speciesIds.isEmpty()) errs["speciesIds"] = "Al menos una especie"
        if (inspectors.isEmpty()) errs["inspectors"] = "Al menos un fiscalizador"
        return errs.isEmpty()
    }
}

fun InspectionDraftEntity.toFormState(): InspectionFormState {
    val request = inspectionJson.decodeFromString<InspectionRequest>(payloadJson)
    return InspectionFormState(
        comuna = request.comuna,
        rut = request.rut,
        lugar = request.lugar,
        placeType = request.placeType,
        cr = request.cr,
        pr = request.pr,
        adminMeasure = request.adminMeasure,
        unit = request.unit,
        tool = request.tool,
        eventDate = request.eventDate,
        eventTime = request.eventTime,
        observations = request.observations ?: "",
        signature = request.signature ?: "",
        cometidoNumber = request.cometidoNumber ?: "",
        speciesIds = request.speciesIds,
        inspectors = request.inspectors,
        folio = folio,
        folioStatus = folioStatus,
        documentId = documentId,
        operationId = operationId,
        version = version,
        status = status,
        reason = request.reason.orEmpty(),
        latitude = request.latitude.orEmpty(),
        longitude = request.longitude.orEmpty(),
    )
}

private val inspectionJson = Json { ignoreUnknownKeys = true }
