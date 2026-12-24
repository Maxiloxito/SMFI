package cl.smfi.error

import io.ktor.http.HttpStatusCode

class ApiException(
    val status: HttpStatusCode,
    val code: String,
    override val message: String,
    val details: Map<String, Any?> = emptyMap(),
) : RuntimeException(message)

object ErrorCode {
    const val VALIDATION_ERROR = "VALIDATION_ERROR"
    const val INVALID_CREDENTIALS = "INVALID_CREDENTIALS"
    const val ACCOUNT_DISABLED = "ACCOUNT_DISABLED"
    const val ACCOUNT_LOCKED = "ACCOUNT_LOCKED"
    const val UNAUTHENTICATED = "UNAUTHENTICATED"
    const val SESSION_EXPIRED = "SESSION_EXPIRED"
    const val SESSION_REVOKED = "SESSION_REVOKED"
    const val FORBIDDEN_ROLE = "FORBIDDEN_ROLE"
    const val REAUTH_FAILED = "REAUTH_FAILED"
    const val USERNAME_TAKEN = "USERNAME_TAKEN"
    const val USER_NOT_FOUND = "USER_NOT_FOUND"
    const val USER_DISABLED = "USER_DISABLED"
    const val SERNA_PASS_MISSING = "SERNA_PASS_MISSING"
    const val SERNA_PASS_INVALID = "SERNA_PASS_INVALID"
    const val SERNA_PASS_DISABLED = "SERNA_PASS_DISABLED"
    const val SERNA_PASS_LOCKED = "SERNA_PASS_LOCKED"
    const val SERNA_PASS_WEAK = "SERNA_PASS_WEAK"
    const val SERNA_PASS_MISMATCH = "SERNA_PASS_MISMATCH"
    const val SERNA_PASS_REUSE = "SERNA_PASS_REUSE"
    const val SERNA_PASS_REUSE_BLOCKED = "SERNA_PASS_REUSE_BLOCKED"
    const val INVALID_BINOMIAL = "INVALID_BINOMIAL"
    const val SPECIES_DUPLICATE = "SPECIES_DUPLICATE"
    const val SPECIES_NOT_FOUND = "SPECIES_NOT_FOUND"
    const val SPECIES_ARCHIVED = "SPECIES_ARCHIVED"
    const val ARCHIVE_BLOCKED = "ARCHIVE_BLOCKED"
    const val CONFIRMATION_REQUIRED = "CONFIRMATION_REQUIRED"
    const val BAN_NOT_FOUND = "BAN_NOT_FOUND"
    const val BAN_OVERLAP = "BAN_OVERLAP"
    const val BAN_ARCHIVED = "BAN_ARCHIVED"
    const val INVALID_AREA = "INVALID_AREA"
    const val REQUIRED_FILTER = "REQUIRED_FILTER"
    const val CATALOG_NOT_FOUND = "CATALOG_NOT_FOUND"
    const val STALE_VERSION = "STALE_VERSION"
    const val INSPECTION_NOT_FOUND = "INSPECTION_NOT_FOUND"
    const val INSPECTION_DUPLICATE = "INSPECTION_DUPLICATE"
    const val INSPECTION_NOT_EDITABLE = "INSPECTION_NOT_EDITABLE"
    const val INSPECTION_ARCHIVED = "INSPECTION_ARCHIVED"
    const val REASON_REQUIRED = "REASON_REQUIRED"
    const val REVIEW_NOT_PENDING = "REVIEW_NOT_PENDING"
    const val INVALID_RUT = "INVALID_RUT"
    const val INVALID_FOLIO = "INVALID_FOLIO"
    const val FOLIO_TAKEN = "FOLIO_TAKEN"
    const val EVIDENCE_NOT_FOUND = "EVIDENCE_NOT_FOUND"
    const val EVIDENCE_LIMIT = "EVIDENCE_LIMIT"
    const val EVIDENCE_TOO_LARGE = "EVIDENCE_TOO_LARGE"
    const val EVIDENCE_INVALID_TYPE = "EVIDENCE_INVALID_TYPE"
    const val INVALID_DOCUMENT_TYPE = "INVALID_DOCUMENT_TYPE"
    const val INVALID_IDEMPOTENCY_KEY = "INVALID_IDEMPOTENCY_KEY"
    const val IDEMPOTENCY_KEY_REUSED = "IDEMPOTENCY_KEY_REUSED"
    const val FOLIO_RANGE_TOO_LARGE = "FOLIO_RANGE_TOO_LARGE"
    const val PAYLOAD_TOO_LARGE = "PAYLOAD_TOO_LARGE"
}

fun unauthorized(code: String, message: String, details: Map<String, Any?> = emptyMap()): ApiException =
    ApiException(HttpStatusCode.Unauthorized, code, message, details)

fun badRequest(code: String, message: String, details: Map<String, Any?> = emptyMap()): ApiException =
    ApiException(HttpStatusCode.BadRequest, code, message, details)

fun conflict(code: String, message: String, details: Map<String, Any?> = emptyMap()): ApiException =
    ApiException(HttpStatusCode.Conflict, code, message, details)

fun forbidden(code: String, message: String): ApiException =
    ApiException(HttpStatusCode.Forbidden, code, message)

fun notFound(code: String, message: String): ApiException =
    ApiException(HttpStatusCode.NotFound, code, message)

fun payloadTooLarge(message: String, maxBytes: Int): ApiException =
    ApiException(HttpStatusCode.PayloadTooLarge, ErrorCode.PAYLOAD_TOO_LARGE, message, mapOf("maxBytes" to maxBytes))
