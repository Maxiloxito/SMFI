package cl.smfi.routes

import cl.smfi.auth.AuthService
import cl.smfi.entity.Role
import io.ktor.http.HttpStatusCode
import io.ktor.http.HttpHeaders
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.response.header
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route

fun Route.authRoutes(service: AuthService) {
    route("/api/v1") {

        post("/auth/login") {
            val body = call.receive<LoginRequest>()
            val issued = service.login(body.username, body.password, body.deviceId, body.appVersion, body.rememberMe)
            call.response.header(HttpHeaders.CacheControl, "private, no-store")
            call.respond(HttpStatusCode.OK, issued.toResponse(body.rememberMe))
        }

        post("/auth/serna-pass") {
            val token = call.bearerToken()
            val body = call.receive<SernaPassLoginRequest>()
            val issued = service.unlockWithSernaPass(token, body.username, body.code, body.deviceId)
            call.response.header(HttpHeaders.CacheControl, "private, no-store")
            call.respond(HttpStatusCode.OK, issued.toResponse(issued.session.rememberMe))
        }

        post("/auth/renew") {
            val context = call.authContext(service)
            val issued = service.renew(context)
            call.respond(
                HttpStatusCode.OK,
                RenewResponse(issued.session.expiresAt, issued.session.absoluteExpiresAt, issued.renewed),
            )
        }

        post("/auth/logout") {
            val context = call.authContext(service)
            service.logout(context, "LOGOUT")
            call.respond(HttpStatusCode.OK, OkResponse("Sesión cerrada. Los pendientes quedan ligados a su cuenta."))
        }

        get("/auth/me") {
            val context = call.authContext(service)
            call.respond(HttpStatusCode.OK, context.user.toResponse())
        }

        get("/auth/audit") {
            val context = call.authContext(service)
            val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 100
            call.respond(HttpStatusCode.OK, service.auditTrail(context, limit).map { it.toResponse() })
        }

        auditRoutes(service)

        post("/auth/password") {
            val context = call.authContext(service)
            val body = call.receive<PasswordChangeRequest>()
            val issued = service.changePassword(context, body.currentPassword, body.newPassword)
            call.respond(HttpStatusCode.OK, issued.toResponse(context.session.rememberMe))
        }

        route("/security/serna-pass") {
            post {
                val context = call.authContext(service)
                val body = call.receive<SernaPassRequest>()
                service.createSernaPass(context, body.password, body.code, body.confirmation)
                call.respond(HttpStatusCode.Created, OkResponse("Serna Pass creado. Ya puedes usarlo para tus próximos accesos."))
            }

            put {
                val context = call.authContext(service)
                val body = call.receive<SernaPassRequest>()
                val issued = service.changeSernaPass(context, body.password, body.code, body.confirmation)
                call.respond(HttpStatusCode.OK, issued.toResponse(context.session.rememberMe))
            }

            delete {
                val context = call.authContext(service)
                val body = call.receive<SernaPassDisableRequest>()
                service.disableSernaPass(context, body.password)
                call.respond(
                    HttpStatusCode.OK,
                    OkResponse(
                        "Tu Serna Pass fue deshabilitado. No podrás usarlo para iniciar sesión o desbloquear sin conexión. " +
                            "Podrás reactivarlo creando un nuevo código; el anterior no es reutilizable por 24 horas.",
                    ),
                )
            }
        }

        route("/admin/users") {
            get {
                val context = call.authContext(service)
                call.respond(HttpStatusCode.OK, service.listUsers(context).map { it.toResponse() })
            }

            post {
                val context = call.authContext(service)
                val body = call.receive<CreateUserRequest>()
                val role = runCatching { Role.parse(body.role) }.getOrElse {
                    throw cl.smfi.error.badRequest(
                        cl.smfi.error.ErrorCode.VALIDATION_ERROR,
                        "Rol inválido: use FISCALIZADOR, CERTIFICADOR o ADMINISTRADOR.",
                    )
                }
                val created = service.createUser(context, body.username, body.fullName, body.password, role)
                call.respond(HttpStatusCode.Created, created.toResponse())
            }

            patch("/{id}/enabled") {
                val context = call.authContext(service)
                val id = call.parameters["id"]?.toLongOrNull()
                    ?: throw cl.smfi.error.badRequest(cl.smfi.error.ErrorCode.VALIDATION_ERROR, "Identificador de cuenta inválido.")
                val body = call.receive<SetEnabledRequest>()
                call.respond(HttpStatusCode.OK, service.setUserEnabled(context, id, body.enabled).toResponse())
            }
        }
    }
}
