package cl.smfi.routes

import cl.smfi.error.payloadTooLarge
import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import java.io.ByteArrayOutputStream

internal suspend fun ApplicationCall.readJsonBody(limit: Int, message: String): String {
    val declared = request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
    if (declared != null && declared > limit) throw payloadTooLarge(message, limit)
    return readBodyWithLimit(receiveChannel(), limit, message).toString(Charsets.UTF_8)
}

internal suspend fun readBodyWithLimit(channel: ByteReadChannel, limit: Int, message: String): ByteArray {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    var total = 0
    while (true) {
        val read = channel.readAvailable(buffer, 0, minOf(buffer.size, limit + 1 - total))
        if (read == -1) break
        total += read
        if (total > limit) throw payloadTooLarge(message, limit)
        out.write(buffer, 0, read)
    }
    return out.toByteArray()
}
