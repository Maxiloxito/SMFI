package cl.smfi.catalog

import cl.smfi.auth.AuthContext
import cl.smfi.error.ErrorCode
import cl.smfi.error.conflict
import cl.smfi.repository.AuditRepository
import java.sql.Connection

internal data class CatalogWrite(val connection: Connection, val origin: String)

internal fun requireCatalogBase(actual: Int, expected: Int?) {
    if (expected != null && expected != actual) throw conflict(
        ErrorCode.STALE_VERSION, "El registro cambió. Vuelva a consultarlo antes de enviar el cambio.",
        mapOf("version" to actual),
    )
}

internal fun AuditRepository.recordCatalogWrite(
    write: CatalogWrite?, context: AuthContext, action: String, reference: String, timestamp: String,
    result: String = "SUCCESS",
) {
    if (write == null) {
        append(context.user.username, context.user.role.name, action, module = "CATALOGOS",
            objectRef = reference.take(100), result = result, deviceId = context.session.deviceId,
            appVersion = context.session.appVersion, timestamp = timestamp)
    } else if (result == "SUCCESS") {
        enqueue(write.connection, context.user.username, context.user.role.name, action, module = "CATALOGOS",
            objectRef = reference.take(100), origin = write.origin, deviceId = context.session.deviceId,
            appVersion = context.session.appVersion, timestamp = timestamp)
    }
}
