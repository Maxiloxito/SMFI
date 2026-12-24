package cl.smfi

import android.content.Context
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import cl.smfi.auth.LockManager
import cl.smfi.data.api.ApiClient
import cl.smfi.data.api.AuthApi
import cl.smfi.data.api.RealInspectionApi
import cl.smfi.data.api.RealSyncApi
import cl.smfi.data.crypto.CodeHasher
import cl.smfi.data.crypto.KeystoreCipher
import cl.smfi.data.db.PendingRevocationEntity
import cl.smfi.data.db.SmfiDatabase
import cl.smfi.data.repository.AuthRepository
import cl.smfi.data.repository.InspectionRepository
import cl.smfi.data.repository.SyncRepository
import cl.smfi.ui.AuthViewModel
import cl.smfi.ui.Connectivity
import cl.smfi.ui.Screen
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetSocketAddress
import java.time.Instant
import javax.crypto.spec.SecretKeySpec

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class AuthSessionLifecycleTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val database = Room.inMemoryDatabaseBuilder(context, SmfiDatabase::class.java).build()
    private val cipher = KeystoreCipher(lazyOf(SecretKeySpec(ByteArray(32), "AES")))
    private val hasher = object : CodeHasher {
        override fun hash(code: String) = "hash"
        override fun verify(encoded: String, code: String) = error("El flujo no desbloquea con Serna Pass")
    }
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val baseUrl = "http://127.0.0.1:${server.address.port}"
    private val repository = AuthRepository(AuthApi(baseUrl), database, cipher, hasher, "device-A")
    private val lockManager = LockManager()
    private lateinit var viewModel: AuthViewModel

    @Before
    fun start() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        server.start()
        val api = ApiClient(baseUrl)
        val inspections = InspectionRepository(database, RealInspectionApi(api), api)
        val sync = SyncRepository(database, RealSyncApi(api), inspections, context = context)
        viewModel = AuthViewModel(repository, lockManager, object : Connectivity {
            override fun isOnline() = true
        }, sync, "2.0.0")
    }

    @After
    fun close() {
        viewModel.viewModelScope.cancel()
        database.close()
        server.stop(0)
        Dispatchers.resetMain()
    }

    @Test
    fun laSesionActivaSeCierraAlVencerAunqueHayaInteraccion() = runBlocking {
        val expiry = Instant.now().plusSeconds(2)
        server.createContext("/api/v1/auth/login") { it.respond(200, sessionResponse("initial", expiry)) }
        viewModel.login("fiscal", "contraseña de prueba", rememberMe = false)
        withTimeout(5_000) { viewModel.state.first { it.screen == Screen.Home } }
        while (!Instant.now().isAfter(expiry)) delay(20)

        viewModel.onUserInteraction()
        assertFalse(lockManager.isLocked())
        viewModel.refreshLock()

        assertEquals(Screen.Login, viewModel.state.value.screen)
        assertNull(viewModel.state.value.session)
    }

    @Test
    fun unaRevocacionYaExpiradaNoBloqueaLasSiguientes() = runBlocking {
        server.createContext("/api/v1/auth/logout") {
            when (it.requestHeaders.getFirst("Authorization")) {
                "Bearer expired" -> it.respond(401, """{"code":"SESSION_EXPIRED","message":"Vencida"}""")
                "Bearer active" -> it.respond(200, "{}")
                else -> it.respond(500, "{}")
            }
        }
        for (token in listOf("expired", "active")) {
            database.pendingRevocationDao().insert(PendingRevocationEntity(
                tokenEncrypted = cipher.encrypt(token), deviceId = "device-A", createdAt = Instant.now().toString(),
            ))
        }

        repository.flushPendingRevocations()

        assertEquals(0, repository.pendingRevocationCount())
    }

    @Test
    fun laRotacionPublicaElTokenNuevoEnLaPantalla() = runBlocking {
        val expiry = Instant.now().plusSeconds(3_600)
        server.createContext("/api/v1/auth/login") { it.respond(200, sessionResponse("initial", expiry)) }
        server.createContext("/api/v1/security/serna-pass") { it.respond(200, sessionResponse("rotated", expiry)) }
        viewModel.login("fiscal", "contraseña de prueba", rememberMe = false)
        withTimeout(5_000) { viewModel.state.first { it.screen == Screen.Home } }
        viewModel.openSecurity()

        viewModel.changeSernaPass("contraseña de prueba", "48291", "48291")
        val security = withTimeout(5_000) { viewModel.state.first { it.screen == Screen.Security && it.sernaPassEnabled } }

        assertEquals("rotated", security.session?.token)
    }

    private fun sessionResponse(token: String, expiry: Instant) =
        """{"token":"$token","expiresAt":"$expiry","absoluteExpiresAt":"$expiry","user":{"id":1,"username":"fiscal","fullName":"Fiscal","role":"FISCALIZADOR"}}"""

    private fun HttpExchange.respond(status: Int, body: String) {
        requestBody.use { it.readBytes() }
        responseHeaders.set("Content-Type", "application/json")
        val bytes = body.toByteArray()
        sendResponseHeaders(status, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }
}
