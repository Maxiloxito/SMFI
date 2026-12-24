package cl.smfi.ocr

import cl.smfi.auth.AuthContext
import cl.smfi.auth.requireRole
import cl.smfi.cometido.CometidoRules
import cl.smfi.entity.Role
import cl.smfi.error.ApiException
import cl.smfi.error.ErrorCode
import cl.smfi.error.badRequest
import cl.smfi.error.forbidden
import cl.smfi.inspection.InspectionService
import cl.smfi.repository.AuditRepository
import cl.smfi.security.Time
import cl.smfi.sync.fieldDocumentJson
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.Serializable
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.concurrent.ExecutionException
import java.util.concurrent.Flow
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

@Serializable
data class OcrCapabilities(val remoteAvailable: Boolean, val notice: String)

@Serializable
data class OcrRecognitionRequest(val consent: Boolean = false, val contentType: String, val contentBase64: String)

@Serializable
data class OcrRecognition(val rawText: String, val lowConfidence: List<OcrSegment> = emptyList())

class InstitutionalOcr(
    configuredUrl: String?,
    private val bearerToken: String?,
    private val trustedProxyAddress: String?,
    private val inspections: InspectionService,
    private val audit: AuditRepository,
    private val clock: () -> Instant,
) {
    private val endpoint = configuredUrl?.let { url ->
        val uri = URI.create(url)
        require(uri.scheme.equals("https", ignoreCase = true) && uri.host != null && uri.userInfo == null &&
            uri.fragment == null && uri.rawQuery == null) { "SMFI_OCR_SERVICE_URL debe ser una URL HTTPS institucional." }
        uri
    }

    private val client = endpoint?.let {
        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build()
    }

    init {
        require(bearerToken == null || bearerToken.isNotEmpty() && bearerToken.all { it in '!'..'~' }) {
            "SMFI_OCR_SERVICE_TOKEN no tiene un formato de credencial válido."
        }
    }

    fun capabilities(caller: AuthContext): OcrCapabilities {
        caller.requireRole(Role.FISCALIZADOR, Role.ADMINISTRADOR)
        return OcrCapabilities(endpoint != null, "La imagen se enviará por HTTPS al servicio de transcripción configurado.")
    }

    internal fun authorizeRequest(caller: AuthContext, scheme: String, remoteAddress: String, forwardedProto: List<String>?) {
        caller.requireRole(Role.FISCALIZADOR, Role.ADMINISTRADOR)
        if (endpoint == null) throw ApiException(HttpStatusCode.ServiceUnavailable, "OCR_REMOTE_UNAVAILABLE", "El servicio institucional no está configurado.")
        if (scheme != "https" && (remoteAddress != trustedProxyAddress || forwardedProto != listOf("https"))) {
            throw forbidden("OCR_HTTPS_REQUIRED", "El OCR remoto requiere una conexión HTTPS.")
        }
    }

    internal fun recognize(caller: AuthContext, request: OcrRecognitionRequest): OcrRecognition {
        if (!request.consent) throw badRequest("OCR_CONSENT_REQUIRED", "Confirme el envío al servicio institucional.")
        if (request.contentType != "image/jpeg" || request.contentBase64.length > CometidoRules.MAX_EVIDENCE_BASE64_CHARS) {
            throw badRequest(ErrorCode.VALIDATION_ERROR, "Envíe una imagen JPEG de hasta 500 KiB.")
        }
        val bytes = try {
            Base64.getDecoder().decode(request.contentBase64)
        } catch (_: IllegalArgumentException) {
            throw badRequest(ErrorCode.VALIDATION_ERROR, "La imagen no está codificada en base64 válido.")
        }
        if (bytes.size > CometidoRules.MAX_EVIDENCE_BYTES || !inspections.matchesImageMagic(bytes, request.contentType)) {
            throw badRequest(ErrorCode.VALIDATION_ERROR, "Envíe una imagen JPEG de hasta 500 KiB.")
        }

        val httpRequest = HttpRequest.newBuilder(checkNotNull(endpoint))
            .header("Content-Type", request.contentType)
            .header("Accept", "application/json")
            .apply { bearerToken?.let { header("Authorization", "Bearer $it") } }
            .POST(HttpRequest.BodyPublishers.ofByteArray(bytes)).build()
        val pending = checkNotNull(client).sendAsync(httpRequest) { BoundedBody() }
        val result = try {
            val response = pending.get(15, TimeUnit.SECONDS)
            if (response.statusCode() != 200) throw upstreamFailure()
            val recognition = fieldDocumentJson.decodeFromString<OcrRecognition>(response.body())
            if (recognition.lowConfidence.any { it.text.isBlank() || (it.confidence != null && it.confidence !in 0.0..1.0) }) {
                throw upstreamFailure()
            }
            recognition
        } catch (_: TimeoutException) {
            pending.cancel(true)
            throw ApiException(HttpStatusCode.GatewayTimeout, "OCR_REMOTE_TIMEOUT", "El servicio institucional tardó demasiado.")
        } catch (_: ExecutionException) {
            throw upstreamFailure()
        } catch (_: IllegalArgumentException) {
            throw upstreamFailure()
        } catch (error: InterruptedException) {
            pending.cancel(true)
            Thread.currentThread().interrupt()
            throw upstreamFailure()
        }
        audit.append(caller.user.username, caller.user.role.name, "OCR_REMOTE_RECOGNIZED", module = OcrService.TYPE,
            deviceId = caller.session.deviceId, appVersion = caller.session.appVersion, timestamp = Time.format(clock()))
        return result
    }

    private fun upstreamFailure() = ApiException(HttpStatusCode.BadGateway, "OCR_REMOTE_FAILED", "El servicio institucional no devolvió una transcripción válida.")

    private class BoundedBody(
        private val decoder: HttpResponse.BodySubscriber<String> = HttpResponse.BodySubscribers.ofString(Charsets.UTF_8),
    ) : HttpResponse.BodySubscriber<String> by decoder {
        private lateinit var subscription: Flow.Subscription
        private var received = 0L

        override fun onSubscribe(subscription: Flow.Subscription) {
            this.subscription = subscription
            decoder.onSubscribe(subscription)
        }

        override fun onNext(item: List<ByteBuffer>) {
            received += item.sumOf { it.remaining().toLong() }
            if (received > 64 * 1024) {
                subscription.cancel()
                decoder.onError(IOException("Respuesta de OCR demasiado grande."))
            } else {
                decoder.onNext(item)
            }
        }
    }
}
