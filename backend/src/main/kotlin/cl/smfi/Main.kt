package cl.smfi

import cl.smfi.auth.AuthContext
import cl.smfi.catalog.SpeciesImport
import cl.smfi.catalog.importSpecies
import cl.smfi.entity.Role
import cl.smfi.entity.Session
import cl.smfi.error.ApiException
import cl.smfi.error.ErrorCode
import cl.smfi.repository.UserRepository
import cl.smfi.routes.ErrorResponse
import cl.smfi.routes.auditEventRoutes
import cl.smfi.routes.authRoutes
import cl.smfi.routes.catalogRoutes
import cl.smfi.routes.catalogMutationRoutes
import cl.smfi.routes.captureRoutes
import cl.smfi.routes.citationRoutes
import cl.smfi.routes.closureRoutes
import cl.smfi.routes.cometidoRoutes
import cl.smfi.routes.landingRoutes
import cl.smfi.routes.folioRoutes
import cl.smfi.routes.inspectionRoutes
import cl.smfi.routes.ocrRoutes
import cl.smfi.routes.speciesRoutes
import cl.smfi.routes.syncRoutes
import cl.smfi.routes.toResponse
import cl.smfi.security.PasswordHasher
import cl.smfi.security.Time
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.serialization.json.Json

fun main(args: Array<String>) {
    when (args.firstOrNull()) {
        "create-user" -> createUserCommand(args.drop(1))
        "verify-audit" -> verifyAuditCommand()
        "importar-especies" -> importSpeciesCommand(args.drop(1))
        else -> {
            val module = AppModule.fromEnvironment()
            embeddedServer(Netty, port = module.config.port, host = "0.0.0.0") { module(module) }
                .start(wait = true)
        }
    }
}

fun Application.module(module: AppModule) {
    install(ContentNegotiation) {
        json(Json { ignoreUnknownKeys = true; encodeDefaults = true })
    }
    install(CallLogging)
    install(StatusPages) {
        exception<ApiException> { call, cause ->
            call.respond(cause.status, cause.toResponse())
        }
        exception<io.ktor.server.plugins.BadRequestException> { call, _ ->
            call.respond(
                HttpStatusCode.BadRequest,
                ErrorResponse(ErrorCode.VALIDATION_ERROR, "La petición no es válida: revise el cuerpo y los parámetros."),
            )
        }
        exception<Throwable> { call, cause ->
            call.application.environment.log.error("Error no controlado", cause)
            call.respond(
                HttpStatusCode.InternalServerError,
                ErrorResponse("INTERNAL_ERROR", "Error interno del servidor"),
            )
        }
    }

    module.audit.flushOutbox()

    routing {
        get("/health") {
            call.respond(HttpStatusCode.OK, mapOf("status" to "UP", "version" to "2.0.0"))
        }
        authRoutes(module.auth)
        speciesRoutes(module.auth, module.species)
        closureRoutes(module.auth, module.closures)
        inspectionRoutes(module.auth, module.inspections)
        folioRoutes(module.auth, module.folios)
        catalogRoutes(module.auth, module.catalogs)
        catalogMutationRoutes(module.auth, module.catalogMutations)
        syncRoutes(module.auth, module.sync, module.syncEvidence)
        auditEventRoutes(module.auth, module.auditEvents)
        cometidoRoutes(module.auth, module.cometidos)
        landingRoutes(module.auth, module.landings)
        captureRoutes(module.auth, module.captures)
        citationRoutes(module.auth, module.citations)
        ocrRoutes(module.auth, module.ocr, module.institutionalOcr)
    }
}


private fun createUserCommand(args: List<String>) {
    if (args.size < 3) {
        println("Uso: create-user <usuario> <nombre completo> <FISCALIZADOR|CERTIFICADOR|ADMINISTRADOR>")
        println("La contraseña se lee de SMFI_NEW_USER_PASSWORD (mínimo 12 caracteres).")
        return
    }
    val username = args.first()
    val roleName = args.last()
    val fullName = args.drop(1).dropLast(1).joinToString(" ").trim().removeSurrounding("'").removeSurrounding("\"")
    if (fullName.isEmpty()) error("Falta el nombre completo de la cuenta")
    val password = System.getenv("SMFI_NEW_USER_PASSWORD")
        ?: error("Falta SMFI_NEW_USER_PASSWORD con la contraseña de la cuenta nueva")
    if (password.length < 12) error("La contraseña debe tener al menos 12 caracteres")
    val role = runCatching { Role.parse(roleName) }.getOrElse {
        error("Rol inválido: $roleName (use FISCALIZADOR, CERTIFICADOR o ADMINISTRADOR)")
    }

    val module = AppModule.fromEnvironment()
    val users = UserRepository(module.dataSource)
    if (users.findByUsername(username) != null) {
        error("La cuenta '$username' ya existe")
    }
    val created = users.create(username, fullName, PasswordHasher().hash(password), role, Time.now())
    module.audit.append(
        created.username, created.role.name, "USER_CREATED", module = "CUENTAS",
        objectRef = "alta por consola", deviceId = "consola", appVersion = "2.0.0", timestamp = Time.now(),
    )
    println("Cuenta creada: ${created.username} (${created.role})")
}

private fun importSpeciesCommand(args: List<String>) {
    val username = args.firstOrNull() ?: run {
        println("Uso: importar-especies <usuario administrador>")
        return
    }
    val module = AppModule.fromEnvironment()
    val user = UserRepository(module.dataSource).findByUsername(username) ?: error("La cuenta '$username' no existe")
    if (user.role != Role.ADMINISTRADOR || !user.enabled) error("La cuenta '$username' debe ser un administrador habilitado")
    val now = Time.now()
    val session = Session(userId = user.id, tokenHash = "", deviceId = "consola", appVersion = "2.0.0",
        createdAt = now, expiresAt = now, absoluteExpiresAt = now, lastRenewedAt = now)
    val csv = checkNotNull(SpeciesImport::class.java.getResource("/catalog/especies-tarapaca.csv")).readText()
    val result = importSpecies(module.species, AuthContext(user, session), csv)
    println("Especies creadas: ${result.created.size}")
    if (result.existing.isNotEmpty()) println("Ya existían: ${result.existing.joinToString()}")
}

private fun verifyAuditCommand() {
    val module = AppModule.fromEnvironment()
    val ok = module.audit.verifyChain()
    println("Cadena de auditoría: ${if (ok) "íntegra" else "ALTERADA"} (${module.audit.count()} eventos)")
    if (!ok) error("La cadena de auditoría no es válida")
}
