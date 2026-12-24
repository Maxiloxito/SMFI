package cl.smfi.routes

import cl.smfi.auth.AuthService
import cl.smfi.error.notFound
import cl.smfi.landing.LandingService
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.route

fun Route.landingRoutes(auth: AuthService, service: LandingService) {
    route("/api/v1/landings") {
        get {
            val caller = call.authContext(auth)
            val limit = (call.request.queryParameters["limit"]?.toIntOrNull() ?: 50).coerceIn(1, 100)
            val offset = (call.request.queryParameters["offset"]?.toIntOrNull() ?: 0).coerceAtLeast(0)
            call.respond(service.list(caller, limit, offset))
        }
        get("/{documentId}") {
            val caller = call.authContext(auth)
            val detail = service.detail(caller, call.parameters["documentId"].orEmpty())
                ?: throw notFound("LANDING_NOT_FOUND", "El control de desembarque no existe.")
            call.respond(detail)
        }
    }
}
