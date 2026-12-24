package cl.smfi

import cl.smfi.entity.Role
import cl.smfi.security.Time
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ClosureCatalogTest {

    @Test
    fun `crea la veda normalizando fechas a utc y areas del maestro territorial`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = adminToken()
        val speciesId = createSpecies(token, "Merluza común", "Merluccius gayi")

        val created = createBan(
            token,
            speciesId,
            startsAt = "2026-03-01",
            endsAt = "2026-06-30T23:59:59-03:00",
            areas = listOf("CL-TA", "mz-norte"),
            comment = "Veda reproductiva",
        )
        assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
        val body = created.bodyAsText()
        assertTrue(body.contains("\"startsAt\":\"2026-03-01T00:00:00.000Z\""), "la fecha sin hora se interpreta 00:00 UTC")
        assertTrue(body.contains("\"endsAt\":\"2026-07-01T02:59:59.000Z\""), "el desplazamiento se normaliza a UTC")
        assertTrue(body.contains("\"status\":\"PROGRAMADA\""), "la veda futura queda programada")
        assertTrue(body.contains("\"code\":\"CL-TA\""))
        assertTrue(body.contains("\"code\":\"MZ-NORTE\""), "las áreas se normalizan a mayúsculas")
        assertTrue(body.contains("Macrozona Norte"), "el área lleva el nombre oficial del maestro")
        assertEquals("1", created.jsonField("catalogVersion"))
        assertTrue(body.contains("\"action\":\"CREATED\""))
        assertTrue(env.app.audit.forUser("admin").any { it.action == "BAN_CREATED" })
    }

    @Test
    fun `rechaza fechas incoherentes o invalidas y areas vacias`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = adminToken()
        val speciesId = createSpecies(token, "Merluza común", "Merluccius gayi")

        val inverted = createBan(token, speciesId, "2026-06-30T00:00:00Z", "2026-03-01T00:00:00Z", listOf("CL-TA"))
        assertEquals(HttpStatusCode.BadRequest, inverted.status)
        assertTrue(inverted.bodyAsText().contains("fin debe ser mayor o igual"))

        val malformed = createBan(token, speciesId, "30-03-2026", "2026-06-30T00:00:00Z", listOf("CL-TA"))
        assertEquals(HttpStatusCode.BadRequest, malformed.status)
        assertTrue(malformed.bodyAsText().contains("ISO-8601"))

        val noArea = createBan(token, speciesId, "2026-03-01T00:00:00Z", "2026-06-30T00:00:00Z", emptyList())
        assertEquals(HttpStatusCode.BadRequest, noArea.status)
        assertTrue(noArea.bodyAsText().contains("al menos un área"))
    }

    @Test
    fun `rechaza areas que no existen en el maestro y sugiere alternativas`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = adminToken()
        val speciesId = createSpecies(token, "Merluza común", "Merluccius gayi")

        val invalid = createBan(token, speciesId, "2026-03-01T00:00:00Z", "2026-06-30T00:00:00Z", listOf("CL-TA", "XX-99"))
        assertEquals(HttpStatusCode.BadRequest, invalid.status)
        val body = invalid.bodyAsText()
        assertTrue(body.contains("INVALID_AREA"))
        assertTrue(body.contains("XX-99"), "el detalle nombra el área inválida")
        assertTrue(body.contains("sugerencias"), "el sistema sugiere una selección válida")
    }

    @Test
    fun `bloquea el solape de la misma especie en la misma area`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = adminToken()
        val speciesId = createSpecies(token, "Merluza común", "Merluccius gayi")
        val first = createBan(token, speciesId, "2026-03-01T00:00:00Z", "2026-06-30T00:00:00Z", listOf("CL-TA"))
        assertEquals(HttpStatusCode.Created, first.status)
        val firstId = first.jsonField("id")!!

        val overlapping = createBan(token, speciesId, "2026-06-01T00:00:00Z", "2026-08-01T00:00:00Z", listOf("CL-TA"))
        assertEquals(HttpStatusCode.Conflict, overlapping.status)
        val body = overlapping.bodyAsText()
        assertTrue(body.contains("BAN_OVERLAP"))
        assertTrue(body.contains("\"conflictId\":\"$firstId\""), "muestra el detalle de la veda vigente")
        assertTrue(env.app.audit.forUser("admin").any { it.action == "BAN_CREATE_BLOCKED" })

        val otherArea = createBan(token, speciesId, "2026-06-01T00:00:00Z", "2026-08-01T00:00:00Z", listOf("MZ-NORTE"))
        assertEquals(HttpStatusCode.Created, otherArea.status)

        val otherRange = createBan(token, speciesId, "2026-09-01T00:00:00Z", "2026-10-01T00:00:00Z", listOf("CL-TA"))
        assertEquals(HttpStatusCode.Created, otherRange.status)
    }

    @Test
    fun `la consulta exige al menos un filtro o mostrar todas las activas`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = adminToken()
        val speciesId = createSpecies(token, "Merluza común", "Merluccius gayi")
        createBan(token, speciesId, "2026-01-01T00:00:00Z", "2026-12-31T23:59:59Z", listOf("CL-TA"))
        createBan(token, speciesId, "2027-01-01T00:00:00Z", "2027-03-01T00:00:00Z", listOf("MZ-SUR"))

        val withoutFilters = client.get("/api/v1/bans") { adminHeader(token) }
        assertEquals(HttpStatusCode.BadRequest, withoutFilters.status)
        assertTrue(withoutFilters.bodyAsText().contains("REQUIRED_FILTER"))

        val allActive = client.get("/api/v1/bans?allActive=true") { adminHeader(token) }
        assertEquals(HttpStatusCode.OK, allActive.status)
        assertEquals("1", allActive.jsonField("total"), "solo la veda vigente")
        assertTrue(allActive.bodyAsText().contains("\"status\":\"ACTIVA\""))

        val scheduled = client.get("/api/v1/bans?status=Programada&sort=startsAt&direction=desc") { adminHeader(token) }
        assertEquals("1", scheduled.jsonField("total"))
        assertTrue(scheduled.bodyAsText().contains("\"status\":\"PROGRAMADA\""))

        val byArea = client.get("/api/v1/bans?area=MZ-SUR") { adminHeader(token) }
        assertEquals("1", byArea.jsonField("total"))

        val byRange = client.get("/api/v1/bans?from=2026-12-01T00:00:00Z&to=2027-02-01T00:00:00Z") { adminHeader(token) }
        assertEquals("2", byRange.jsonField("total"), "el rango toca ambas vedas")

        val invalidStatus = client.get("/api/v1/bans?status=Vigente") { adminHeader(token) }
        assertEquals(HttpStatusCode.BadRequest, invalidStatus.status)

        val invalidSort = client.get("/api/v1/bans?allActive=true&sort=password") { adminHeader(token) }
        assertEquals(HttpStatusCode.BadRequest, invalidSort.status)

        val audit = env.app.audit.forUser("admin").first { it.action == "BANS_SEARCHED" }
        assertTrue(audit.objectRef!!.contains("resultados="))
        assertTrue(audit.module == "CATALOGOS")
    }

    @Test
    fun `el detalle muestra areas normalizadas y el historial sellado`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = adminToken()
        val speciesId = createSpecies(token, "Merluza común", "Merluccius gayi")
        val id = createBan(token, speciesId, "2026-03-01T00:00:00Z", "2026-06-30T00:00:00Z", listOf("CL-TA", "MZ-NORTE")).jsonField("id")!!

        val detail = client.get("/api/v1/bans/$id") { adminHeader(token) }
        assertEquals(HttpStatusCode.OK, detail.status)
        val body = detail.bodyAsText()
        assertTrue(body.contains("Merluccius gayi"), "incluye la especie vinculada")
        assertTrue(body.contains("Macrozona Norte"))
        assertTrue(body.contains("\"action\":\"CREATED\""))
        assertTrue(body.contains("\"changedBy\":\"admin\""))

        val missing = client.get("/api/v1/bans/9999") { adminHeader(token) }
        assertEquals(HttpStatusCode.NotFound, missing.status)
        assertTrue(missing.bodyAsText().contains("BAN_NOT_FOUND"))
    }

    @Test
    fun `actualiza con diff versionado y sin solaparse consigo misma`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = adminToken()
        val speciesId = createSpecies(token, "Merluza común", "Merluccius gayi")
        val id = createBan(token, speciesId, "2026-01-01T00:00:00Z", "2026-06-30T00:00:00Z", listOf("CL-TA")).jsonField("id")!!

        val withoutConfirm = client.put("/api/v1/bans/$id") {
            adminHeader(token)
            contentType(ContentType.Application.Json)
            setBody(banBody(speciesId, "2026-01-01T06:00:00Z", "2026-06-30T00:00:00Z", listOf("CL-TA")))
        }
        assertEquals(HttpStatusCode.BadRequest, withoutConfirm.status)
        assertTrue(withoutConfirm.bodyAsText().contains("CONFIRMATION_REQUIRED"))

        val sameRange = client.put("/api/v1/bans/$id") {
            adminHeader(token)
            contentType(ContentType.Application.Json)
            setBody(banBody(speciesId, "2026-01-01T00:00:00Z", "2026-06-30T00:00:00Z", listOf("CL-TA"), "Comentario nuevo", confirm = true))
        }
        assertEquals(HttpStatusCode.OK, sameRange.status, sameRange.bodyAsText())
        assertTrue(sameRange.bodyAsText().contains("comentario: — → Comentario nuevo"))

        val updated = client.put("/api/v1/bans/$id") {
            adminHeader(token)
            contentType(ContentType.Application.Json)
            setBody(banBody(speciesId, "2026-01-01T06:00:00Z", "2026-07-31T00:00:00Z", listOf("CL-TA", "MZ-NORTE"), "Ampliada", confirm = true))
        }
        assertEquals(HttpStatusCode.OK, updated.status)
        val body = updated.bodyAsText()
        assertEquals("3", updated.jsonField("version"))
        assertTrue(body.contains("inicio: 2026-01-01T00:00:00.000Z → 2026-01-01T06:00:00.000Z"))
        assertTrue(body.contains("áreas: CL-TA → CL-TA,MZ-NORTE"))
        assertTrue(body.contains("previousSnapshot"))
        assertTrue(env.app.audit.forUser("admin").any { it.action == "BAN_UPDATED" })

        val other = createBan(token, speciesId, "2026-09-01T00:00:00Z", "2026-10-01T00:00:00Z", listOf("CL-TA")).jsonField("id")!!
        createBan(token, speciesId, "2026-11-01T00:00:00Z", "2026-12-01T00:00:00Z", listOf("CL-TA"))
        val conflict = client.put("/api/v1/bans/$other") {
            adminHeader(token)
            contentType(ContentType.Application.Json)
            setBody(banBody(speciesId, "2026-09-15T00:00:00Z", "2026-12-01T00:00:00Z", listOf("CL-TA"), confirm = true))
        }
        assertEquals(HttpStatusCode.Conflict, conflict.status)
        assertTrue(conflict.bodyAsText().contains("BAN_OVERLAP"))
    }

    @Test
    fun `archiva con motivo obligatorio y la deja fuera de las activas`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = adminToken()
        val speciesId = createSpecies(token, "Merluza común", "Merluccius gayi")
        val id = createBan(token, speciesId, "2026-01-01T00:00:00Z", "2026-12-31T23:59:59Z", listOf("CL-TA")).jsonField("id")!!

        val noReason = client.postJson("/api/v1/bans/$id/archive", """{"reason":"","confirm":true}""", token)
        assertEquals(HttpStatusCode.BadRequest, noReason.status)

        val noConfirm = client.postJson("/api/v1/bans/$id/archive", """{"reason":"derogada","confirm":false}""", token)
        assertEquals(HttpStatusCode.BadRequest, noConfirm.status)
        assertTrue(noConfirm.bodyAsText().contains("CONFIRMATION_REQUIRED"))

        val archived = client.postJson("/api/v1/bans/$id/archive", """{"reason":"derogada por resolución","confirm":true}""", token)
        assertEquals(HttpStatusCode.OK, archived.status)
        assertTrue(archived.bodyAsText().contains("\"status\":\"ARCHIVADA\""))
        assertTrue(archived.bodyAsText().contains("\"archived\":true"))
        assertTrue(archived.bodyAsText().contains("\"archiveReason\":\"derogada por resolución\""))

        val active = client.get("/api/v1/bans?allActive=true") { adminHeader(token) }
        assertEquals("0", active.jsonField("total"), "sale de la lista activa")

        val archivedList = client.get("/api/v1/bans?status=Archivada") { adminHeader(token) }
        assertEquals("1", archivedList.jsonField("total"))
        assertTrue(archivedList.bodyAsText().contains("derogada por resolución"), "queda en histórico de solo lectura")

        val again = client.postJson("/api/v1/bans/$id/archive", """{"reason":"otra vez","confirm":true}""", token)
        assertEquals(HttpStatusCode.Conflict, again.status)
        assertTrue(again.bodyAsText().contains("BAN_ARCHIVED"))

        assertTrue(env.app.audit.forUser("admin").any { it.action == "BAN_ARCHIVED" })
    }

    @Test
    fun `el fiscalizador consulta vedas pero no las administra`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val admin = adminToken()
        val speciesId = createSpecies(admin, "Merluza común", "Merluccius gayi")
        val id = createBan(admin, speciesId, "2026-01-01T00:00:00Z", "2026-12-31T00:00:00Z", listOf("CL-TA")).jsonField("id")!!

        env.app.users.create("fiscal7", "Fiscal Siete", env.app.hasher.hash("ClaveFiscal2026"), Role.FISCALIZADOR, Time.format(env.now))
        val fiscal = client.postJson("/api/v1/auth/login", loginBody("fiscal7", "ClaveFiscal2026")).jsonField("token")!!

        assertEquals(HttpStatusCode.OK, client.get("/api/v1/bans?allActive=true") { adminHeader(fiscal) }.status)
        assertEquals(HttpStatusCode.OK, client.get("/api/v1/bans/$id") { adminHeader(fiscal) }.status)

        val created = client.postJson("/api/v1/bans", banBody(speciesId, "2028-01-01T00:00:00Z", "2028-02-01T00:00:00Z", listOf("CL-TA")), fiscal)
        assertEquals(HttpStatusCode.Forbidden, created.status)
        assertTrue(created.bodyAsText().contains("FORBIDDEN_ROLE"))

        val updated = client.put("/api/v1/bans/$id") {
            adminHeader(fiscal)
            contentType(ContentType.Application.Json)
            setBody(banBody(speciesId, "2026-02-01T00:00:00Z", "2026-12-31T00:00:00Z", listOf("CL-TA"), confirm = true))
        }
        assertEquals(HttpStatusCode.Forbidden, updated.status)

        val archived = client.postJson("/api/v1/bans/$id/archive", """{"reason":"x","confirm":true}""", fiscal)
        assertEquals(HttpStatusCode.Forbidden, archived.status)

        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/bans?allActive=true").status)
    }

    @Test
    fun `la veda vigente bloquea el archivado de la especie por la ruta real`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = adminToken()
        val speciesId = createSpecies(token, "Merluza común", "Merluccius gayi")
        createBan(token, speciesId, "2026-01-01T00:00:00Z", "2026-12-31T23:59:59Z", listOf("CL-TA"))

        val blocked = client.postJson("/api/v1/species/$speciesId/archive", """{"reason":"duplicada","confirm":true}""", token)
        assertEquals(HttpStatusCode.Conflict, blocked.status)
        val body = blocked.bodyAsText()
        assertTrue(body.contains("ARCHIVE_BLOCKED"))
        assertTrue(body.contains("veda"), "el detalle nombra la dependencia")

        env.advance(java.time.Duration.ofDays(400))
        val freshToken = adminToken()
        val archived = client.postJson("/api/v1/species/$speciesId/archive", """{"reason":"fuera de uso","confirm":true}""", freshToken)
        assertEquals(HttpStatusCode.OK, archived.status, archived.bodyAsText())
    }

    @Test
    fun `los catalogos exponen sello de version y descarga incremental`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = adminToken()
        val speciesId = createSpecies(token, "Merluza común", "Merluccius gayi")
        val banId = createBan(token, speciesId, "2026-03-01T00:00:00Z", "2026-06-30T00:00:00Z", listOf("CL-TA")).jsonField("id")!!

        val catalogs = client.get("/api/v1/catalogs") { adminHeader(token) }
        assertEquals(HttpStatusCode.OK, catalogs.status)
        val listing = catalogs.bodyAsText()
        assertTrue(listing.contains("\"name\":\"ESPECIES\""))
        assertTrue(listing.contains("\"name\":\"VEDAS\""))
        assertTrue(listing.contains("\"name\":\"UNIDADES_TERRITORIALES\""))
        assertTrue(listing.contains("conservationCategories"), "las listas predefinidas viajan con el catálogo")

        val full = client.get("/api/v1/catalogs/VEDAS") { adminHeader(token) }
        assertEquals(HttpStatusCode.OK, full.status)
        assertEquals("true", full.jsonField("full"))
        assertTrue(full.bodyAsText().contains("\"id\":$banId"))

        val delta = client.get("/api/v1/catalogs/VEDAS?since=2026-01-01T00:00:00Z") { adminHeader(token) }
        assertEquals("false", delta.jsonField("full"))
        assertTrue(delta.bodyAsText().contains("\"id\":$banId"), "lo creado después del sello viaja en el incremental")

        val nothingNew = client.get("/api/v1/catalogs/VEDAS?since=2026-02-01T00:00:00Z") { adminHeader(token) }
        assertTrue(!nothingNew.bodyAsText().contains("\"id\":$banId"), "sin cambios posteriores no se reenvía")

        val areas = client.get("/api/v1/catalogs/UNIDADES_TERRITORIALES") { adminHeader(token) }
        assertTrue(areas.bodyAsText().contains("CL-TA"))
        assertTrue(areas.bodyAsText().contains("\"name\":\"Tarapacá\""))
        assertTrue(areas.bodyAsText().contains("Macrozona Norte"))

        val ports = client.get("/api/v1/catalogs/PUERTOS") { adminHeader(token) }
        assertEquals(HttpStatusCode.OK, ports.status)
        assertTrue(ports.bodyAsText().contains("Caleta Cavancha"))
        assertTrue(ports.bodyAsText().contains("\"parentCode\":\"CL-TA\""))
        val portsDelta = client.get("/api/v1/catalogs/PUERTOS?since=2026-01-01T00:00:00Z&sinceVersion=1") { adminHeader(token) }
        assertEquals("false", portsDelta.jsonField("full"))
        assertTrue(!portsDelta.bodyAsText().contains("Caleta Cavancha"))
        assertTrue(!areas.bodyAsText().contains("Caleta Cavancha"))

        val unknown = client.get("/api/v1/catalogs/CATALOGO_DESCONOCIDO") { adminHeader(token) }
        assertEquals(HttpStatusCode.NotFound, unknown.status)
        assertTrue(unknown.bodyAsText().contains("CATALOG_NOT_FOUND"))

        val invalidSince = client.get("/api/v1/catalogs/VEDAS?since=ayer") { adminHeader(token) }
        assertEquals(HttpStatusCode.BadRequest, invalidSince.status)

        env.app.users.create("cert5", "Certificador Cinco", env.app.hasher.hash("ClaveCertificador2026"), Role.CERTIFICADOR, Time.format(env.now))
        val certificador = client.postJson("/api/v1/auth/login", loginBody("cert5", "ClaveCertificador2026")).jsonField("token")!!
        assertEquals(HttpStatusCode.OK, client.get("/api/v1/catalogs/ESPECIES") { adminHeader(certificador) }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/v1/catalogs/ESPECIES?force=true") { adminHeader(certificador) }.status)
        assertEquals(HttpStatusCode.OK, client.get("/api/v1/catalogs/ESPECIES?force=true") { adminHeader(token) }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/catalogs").status)

        assertTrue(env.app.audit.forUser("admin").any { it.action == "CATALOG_DOWNLOADED" })
    }

    @Test
    fun `el catalogo de especies tiene sello desde una base nueva`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = adminToken()

        val catalogs = client.get("/api/v1/catalogs") { adminHeader(token) }
        assertEquals(HttpStatusCode.OK, catalogs.status)
        val listing = catalogs.bodyAsText()
        assertTrue(listing.contains("\"name\":\"ESPECIES\""), "el catálogo de especies se lista desde una base nueva")
        assertTrue(listing.contains("\"name\":\"ESPECIES\",\"version\":0"), "nace en la versión 0")

        val full = client.get("/api/v1/catalogs/ESPECIES") { adminHeader(token) }
        assertEquals(HttpStatusCode.OK, full.status)
        assertEquals("0", full.jsonField("version"))
    }

    @Test
    fun `sin confirmacion no crea la veda`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = adminToken()
        val speciesId = createSpecies(token, "Merluza común", "Merluccius gayi")

        val noConfirm = client.postJson(
            "/api/v1/bans",
            banBody(speciesId, "2026-03-01T00:00:00Z", "2026-06-30T00:00:00Z", listOf("CL-TA")),
            token,
        )
        assertEquals(HttpStatusCode.BadRequest, noConfirm.status)
        assertTrue(noConfirm.bodyAsText().contains("CONFIRMATION_REQUIRED"), "RQ-21 pt.6 exige confirmación previa")

        val confirmed = createBan(token, speciesId, "2026-03-01T00:00:00Z", "2026-06-30T00:00:00Z", listOf("CL-TA"))
        assertEquals(HttpStatusCode.Created, confirmed.status, confirmed.bodyAsText())
    }

    @Test
    fun `rechaza un motivo de archivado de veda que supera la columna`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = adminToken()
        val speciesId = createSpecies(token, "Merluza común", "Merluccius gayi")
        val id = createBan(token, speciesId, "2026-01-01T00:00:00Z", "2026-12-31T00:00:00Z", listOf("CL-TA")).jsonField("id")!!

        val longReason = "x".repeat(600)
        val response = client.postJson("/api/v1/bans/$id/archive", """{"reason":"$longReason","confirm":true}""", token)
        assertEquals(HttpStatusCode.BadRequest, response.status, "un motivo de 600 caracteres se rechaza como 400, no 500 (H10)")
        assertTrue(response.bodyAsText().contains("VALIDATION_ERROR"))
        assertTrue(response.bodyAsText().contains("500"))
    }

    @Test
    fun `la edicion con inicio futuro queda programada y conserva la vigencia anterior`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = adminToken()
        val speciesId = createSpecies(token, "Merluza común", "Merluccius gayi")
        val id = createBan(token, speciesId, "2026-01-01T00:00:00.000Z", "2026-03-31T00:00:00.000Z", listOf("CL-TA")).jsonField("id")!!

        val scheduled = client.put("/api/v1/bans/$id") {
            adminHeader(token)
            contentType(ContentType.Application.Json)
            setBody(banBody(speciesId, "2026-06-01T00:00:00.000Z", "2026-12-31T00:00:00.000Z", listOf("CL-TA"), "Programada", confirm = true))
        }
        assertEquals(HttpStatusCode.OK, scheduled.status, scheduled.bodyAsText())
        val scheduledBody = scheduled.bodyAsText()
        assertTrue(scheduledBody.contains("\"endsAt\":\"2026-03-31T00:00:00.000Z\""), "la ventana vigente no cambia")
        assertTrue(scheduledBody.contains("\"pending\":{\"startsAt\":\"2026-06-01T00:00:00.000Z\""), "la programada queda expuesta")
        assertTrue(scheduledBody.contains("\"inForce\":false"), "todavía no rige")
        assertTrue(env.app.audit.forUser("admin").any { it.action == "BAN_UPDATE_SCHEDULED" }, "audita la programación")
        assertTrue(
            env.app.audit.forUser("admin").any { it.action == "BAN_UPDATE_SCHEDULED" && it.objectRef?.contains("v1→v2") == true },
            "la auditoría registra la versión nueva",
        )

        env.advance(java.time.Duration.ofDays(150))
        val before = client.get("/api/v1/bans/$id") { adminHeader(adminToken()) }
        assertEquals(HttpStatusCode.OK, before.status)
        assertTrue(before.bodyAsText().contains("\"endsAt\":\"2026-03-31T00:00:00.000Z\""))
        assertTrue(before.bodyAsText().contains("\"status\":\"EXPIRADA\""), "la ventana anterior ya terminó")

        env.advance(java.time.Duration.ofHours(12))
        val at = client.get("/api/v1/bans/$id") { adminHeader(adminToken()) }
        val atBody = at.bodyAsText()
        assertTrue(atBody.contains("\"startsAt\":\"2026-06-01T00:00:00.000Z\""))
        assertTrue(atBody.contains("\"endsAt\":\"2026-12-31T00:00:00.000Z\""))
        assertTrue(atBody.contains("\"status\":\"ACTIVA\""), "desde la fecha efectiva rige la nueva ventana")
        assertEquals("2", at.jsonField("version"), "la versión efectiva es la programada")
        assertTrue(atBody.contains("\"inForce\":true"))

        env.advance(java.time.Duration.ofDays(300))
        val after = client.get("/api/v1/bans/$id") { adminHeader(adminToken()) }
        assertTrue(after.bodyAsText().contains("\"status\":\"EXPIRADA\""))
    }

    @Test
    fun `una edicion programada se solapa con la ventana programada de otra veda`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = adminToken()
        val speciesId = createSpecies(token, "Merluza común", "Merluccius gayi")
        val first = createBan(token, speciesId, "2026-01-01T00:00:00.000Z", "2026-02-28T00:00:00.000Z", listOf("CL-TA")).jsonField("id")!!
        val second = createBan(token, speciesId, "2026-01-01T00:00:00.000Z", "2026-01-15T00:00:00.000Z", listOf("MZ-NORTE")).jsonField("id")!!

        val programmed = client.put("/api/v1/bans/$second") {
            adminHeader(token)
            contentType(ContentType.Application.Json)
            setBody(banBody(speciesId, "2026-09-01T00:00:00.000Z", "2026-10-31T00:00:00.000Z", listOf("CL-TA"), confirm = true))
        }
        assertEquals(HttpStatusCode.OK, programmed.status, programmed.bodyAsText())

        val conflict = client.put("/api/v1/bans/$first") {
            adminHeader(token)
            contentType(ContentType.Application.Json)
            setBody(banBody(speciesId, "2026-09-15T00:00:00.000Z", "2026-11-15T00:00:00.000Z", listOf("CL-TA"), confirm = true))
        }
        assertEquals(HttpStatusCode.Conflict, conflict.status)
        assertTrue(conflict.bodyAsText().contains("BAN_OVERLAP"))
        assertTrue(conflict.bodyAsText().contains("\"conflictId\":\"$second\""), "informa la veda en conflicto")
    }

    @Test
    fun `una edicion inmediata reemplaza la ventana programada anterior`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = adminToken()
        val speciesId = createSpecies(token, "Merluza común", "Merluccius gayi")
        val id = createBan(token, speciesId, "2026-01-01T00:00:00.000Z", "2026-03-31T00:00:00.000Z", listOf("CL-TA")).jsonField("id")!!

        client.put("/api/v1/bans/$id") {
            adminHeader(token)
            contentType(ContentType.Application.Json)
            setBody(banBody(speciesId, "2026-06-01T00:00:00.000Z", "2026-12-31T00:00:00.000Z", listOf("CL-TA"), confirm = true))
        }

        val immediate = client.put("/api/v1/bans/$id") {
            adminHeader(token)
            contentType(ContentType.Application.Json)
            setBody(banBody(speciesId, "2026-01-01T06:00:00.000Z", "2026-04-30T00:00:00.000Z", listOf("CL-TA"), confirm = true))
        }
        assertEquals(HttpStatusCode.OK, immediate.status, immediate.bodyAsText())
        val body = immediate.bodyAsText()
        assertTrue(body.contains("\"endsAt\":\"2026-04-30T00:00:00.000Z\""))
        val pending = Json.parseToJsonElement(body).jsonObject["pending"]
        assertTrue(pending.toString() == "null", "la programada anterior se descarta (pending=$pending)")
        assertEquals("3", immediate.jsonField("version"))
        assertTrue(env.app.audit.forUser("admin").any { it.action == "BAN_UPDATED" })
    }

    @Test
    fun `reprogramar con una programada ya vigente conserva la ventana en vigor`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = adminToken()
        val speciesId = createSpecies(token, "Merluza común", "Merluccius gayi")
        val id = createBan(token, speciesId, "2026-01-01T00:00:00.000Z", "2026-03-31T00:00:00.000Z", listOf("CL-TA")).jsonField("id")!!

        client.put("/api/v1/bans/$id") {
            adminHeader(token)
            contentType(ContentType.Application.Json)
            setBody(banBody(speciesId, "2026-06-01T00:00:00.000Z", "2026-12-31T00:00:00.000Z", listOf("CL-TA"), "Primera programación", confirm = true))
        }

        env.advance(java.time.Duration.ofDays(200))
        val second = client.put("/api/v1/bans/$id") {
            adminHeader(adminToken())
            contentType(ContentType.Application.Json)
            setBody(banBody(speciesId, "2027-01-01T00:00:00.000Z", "2027-06-30T00:00:00.000Z", listOf("CL-TA"), "Segunda programación", confirm = true))
        }
        assertEquals(HttpStatusCode.OK, second.status, second.bodyAsText())
        val body = second.bodyAsText()
        assertTrue(body.contains("\"startsAt\":\"2026-06-01T00:00:00.000Z\""), "sigue rigiendo la programada anterior")
        assertTrue(body.contains("\"endsAt\":\"2026-12-31T00:00:00.000Z\""))
        assertEquals("3", second.jsonField("version"), "la versión avanza sobre la programada anterior, sin retroceder")
        assertTrue(body.contains("\"pending\":{\"startsAt\":\"2027-01-01T00:00:00.000Z\""), "la nueva queda programada")
    }

    @Test
    fun `no bloquea cuando la ventana de la fila cruza pero las areas no coinciden`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = adminToken()
        val speciesId = createSpecies(token, "Merluza común", "Merluccius gayi")
        val id = createBan(token, speciesId, "2026-01-01T00:00:00.000Z", "2026-12-31T00:00:00.000Z", listOf("CL-TA")).jsonField("id")!!
        val scheduled = client.put("/api/v1/bans/$id") {
            adminHeader(token)
            contentType(ContentType.Application.Json)
            setBody(banBody(speciesId, "2026-06-01T00:00:00.000Z", "2026-06-30T00:00:00.000Z", listOf("MZ-NORTE"), confirm = true))
        }
        assertEquals(HttpStatusCode.OK, scheduled.status, scheduled.bodyAsText())

        val created = createBan(token, speciesId, "2026-02-01T00:00:00.000Z", "2026-02-10T00:00:00.000Z", listOf("MZ-NORTE"))
        assertTrue(!created.bodyAsText().contains("BAN_OVERLAP"), "no debe bloquear: ${created.bodyAsText().take(200)}")
    }

    @Test
    fun `la ventana superada por una programada vigente no bloquea nuevas vedas`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = adminToken()
        val speciesId = createSpecies(token, "Merluza común", "Merluccius gayi")
        val id = createBan(token, speciesId, "2026-01-01T00:00:00.000Z", "2026-12-31T00:00:00.000Z", listOf("CL-TA")).jsonField("id")!!
        client.put("/api/v1/bans/$id") {
            adminHeader(token)
            contentType(ContentType.Application.Json)
            setBody(banBody(speciesId, "2026-06-01T00:00:00.000Z", "2026-06-30T00:00:00.000Z", listOf("MZ-NORTE"), confirm = true))
        }

        env.advance(java.time.Duration.ofDays(185))
        val created = createBan(adminToken(), speciesId, "2026-07-01T00:00:00.000Z", "2026-07-10T00:00:00.000Z", listOf("CL-TA"))
        assertTrue(!created.bodyAsText().contains("BAN_OVERLAP"), "no debe bloquear: ${created.bodyAsText().take(200)}")
    }

    @Test
    fun `la busqueda por area usa las areas de la ventana vigente`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = adminToken()
        val speciesId = createSpecies(token, "Merluza común", "Merluccius gayi")
        val id = createBan(token, speciesId, "2026-11-01T00:00:00.000Z", "2026-12-31T00:00:00.000Z", listOf("CL-TA")).jsonField("id")!!
        client.put("/api/v1/bans/$id") {
            adminHeader(token)
            contentType(ContentType.Application.Json)
            setBody(banBody(speciesId, "2026-06-01T00:00:00.000Z", "2026-12-31T00:00:00.000Z", listOf("MZ-NORTE"), confirm = true))
        }

        env.advance(java.time.Duration.ofDays(185))
        val freshToken = adminToken()
        val byPending = client.get("/api/v1/bans?allActive=true&area=MZ-NORTE") { adminHeader(freshToken) }
        assertEquals("1", byPending.jsonField("total"), "el área de la ventana vigente encuentra la veda")

        val byStale = client.get("/api/v1/bans?allActive=true&area=CL-TA") { adminHeader(freshToken) }
        assertEquals("0", byStale.jsonField("total"), "el área de la ventana superada ya no la encuentra")

        val other = createBan(freshToken, speciesId, "2026-07-01T00:00:00.000Z", "2026-07-31T00:00:00.000Z", listOf("CL-TA")).jsonField("id")!!
        val sorted = client.get("/api/v1/bans?status=Activa&sort=startsAt&direction=asc") { adminHeader(freshToken) }
        val items = Json.parseToJsonElement(sorted.bodyAsText()).jsonObject["items"].toString()
        assertTrue(items.indexOf(id) < items.indexOf(other), "ordena por el inicio efectivo: $items")
    }

    @Test
    fun `archivar descarta la veda programada`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = adminToken()
        val speciesId = createSpecies(token, "Merluza común", "Merluccius gayi")
        val id = createBan(token, speciesId, "2026-01-01T00:00:00.000Z", "2026-03-31T00:00:00.000Z", listOf("CL-TA")).jsonField("id")!!
        client.put("/api/v1/bans/$id") {
            adminHeader(token)
            contentType(ContentType.Application.Json)
            setBody(banBody(speciesId, "2026-06-01T00:00:00.000Z", "2026-12-31T00:00:00.000Z", listOf("CL-TA"), confirm = true))
        }

        val archived = client.postJson("/api/v1/bans/$id/archive", """{"reason":"derogada por resolución","confirm":true}""", token)
        assertEquals(HttpStatusCode.OK, archived.status, archived.bodyAsText())
        val pending = Json.parseToJsonElement(archived.bodyAsText()).jsonObject["pending"]
        assertTrue(pending.toString() == "null", "el archivo descarta la programada (pending=$pending)")

        env.advance(java.time.Duration.ofDays(200))
        val later = client.get("/api/v1/bans/$id") { adminHeader(adminToken()) }
        val laterJson = Json.parseToJsonElement(later.bodyAsText()).jsonObject
        assertEquals("ARCHIVADA", laterJson["status"]!!.jsonPrimitive.content)
        assertEquals("2026-03-31T00:00:00.000Z", laterJson["endsAt"]!!.jsonPrimitive.content, "conserva su ventana, no la programada")
        assertTrue(laterJson["pending"].toString() == "null", "la programada no revive la veda")
    }

    @Test
    fun `la descarga incremental entrega la activacion de una veda programada`() = testApplication {
        val env = TestEnvironment()
        application { module(env.app) }
        val token = adminToken()
        val speciesId = createSpecies(token, "Merluza común", "Merluccius gayi")
        val id = createBan(token, speciesId, "2026-01-01T00:00:00.000Z", "2026-03-31T00:00:00.000Z", listOf("CL-TA")).jsonField("id")!!
        client.put("/api/v1/bans/$id") {
            adminHeader(token)
            contentType(ContentType.Application.Json)
            setBody(banBody(speciesId, "2026-06-01T00:00:00.000Z", "2026-12-31T00:00:00.000Z", listOf("CL-TA"), confirm = true))
        }

        env.advance(java.time.Duration.ofDays(152))
        val delta = client.get("/api/v1/catalogs/VEDAS?since=2026-01-01T13:00:00.000Z") { adminHeader(adminToken()) }
        assertEquals(HttpStatusCode.OK, delta.status, delta.bodyAsText())
        val bans = Json.parseToJsonElement(delta.bodyAsText()).jsonObject["bans"].toString()
        assertTrue(bans.contains("\"id\":$id") || bans.contains("\"id\":\"$id\""), "la veda entra en el delta al activarse: $bans")
    }


    private suspend fun ApplicationTestBuilder.adminToken(): String =
        client.postJson("/api/v1/auth/login", loginBody("admin", TestEnvironment.ADMIN_PASSWORD)).jsonField("token")!!

    private suspend fun ApplicationTestBuilder.createSpecies(
        token: String,
        commonName: String,
        scientificName: String,
    ): Long {
        val response = client.postJson(
            "/api/v1/species",
            """{"commonName":"$commonName","scientificName":"$scientificName","conservationCategory":"Vulnerable"}""",
            token,
        )
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
        return response.jsonField("id")!!.toLong()
    }

    private suspend fun ApplicationTestBuilder.createBan(
        token: String,
        speciesId: Long,
        startsAt: String,
        endsAt: String,
        areas: List<String>,
        comment: String? = null,
    ): HttpResponse = client.postJson("/api/v1/bans", banBody(speciesId, startsAt, endsAt, areas, comment, confirm = true), token)

    private fun banBody(
        speciesId: Long,
        startsAt: String,
        endsAt: String,
        areas: List<String>,
        comment: String? = null,
        confirm: Boolean = false,
    ): String = buildString {
        append("""{"speciesId":$speciesId""")
        append(""","startsAt":"$startsAt"""")
        append(""","endsAt":"$endsAt"""")
        append(""","areaCodes":[""").append(areas.joinToString(",") { "\"$it\"" }).append("]")
        append(""","comment":""").append(comment?.let { "\"$it\"" } ?: "null")
        append(""","confirm":$confirm}""")
    }

    private fun io.ktor.client.request.HttpRequestBuilder.adminHeader(token: String) {
        header(HttpHeaders.Authorization, "Bearer $token")
    }
}
