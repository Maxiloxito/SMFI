package cl.smfi

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import cl.smfi.auth.BiometricOutcome
import cl.smfi.data.api.AuthApi
import cl.smfi.data.crypto.CodeHasher
import cl.smfi.data.crypto.KeystoreCipher
import cl.smfi.data.db.LocalSessionEntity
import cl.smfi.data.db.SmfiDatabase
import cl.smfi.data.repository.AuthRepository
import cl.smfi.data.repository.AuthState
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class AuthBiometricRepositoryTest {
    private val now = Instant.parse("2026-11-24T12:00:00Z")
    private val cipher = KeystoreCipher(lazyOf(SecretKeySpec(ByteArray(32), "AES")))
    private val database = Room.inMemoryDatabaseBuilder(
        ApplicationProvider.getApplicationContext<Context>(), SmfiDatabase::class.java,
    ).build()
    private val unusedHasher = object : CodeHasher {
        override fun hash(code: String) = error("El desbloqueo biométrico no debe leer Serna Pass")
        override fun verify(encoded: String, code: String) = error("El desbloqueo biométrico no debe verificar Serna Pass")
    }
    private val repository = AuthRepository(AuthApi(), database, cipher, unusedHasher, "device-A", clock = { now })

    @After
    fun close() {
        database.close()
    }

    @Test
    fun desbloqueaYAuditaUnaSesionVigenteSinRed() = runBlocking {
        seed(1)
        val result = repository.completeBiometric(repository.currentSession()!!, BiometricOutcome.MATCHED, online = false)
        assertTrue(result is AuthState.Authenticated)
        assertFalse(database.sessionDao().current()!!.locked)
        val log = database.auditLogDao().findByUser(1).single()
        assertEquals("BIOMETRIC_UNLOCK", log.eventType)
        assertEquals("device-A", log.deviceId)
        assertEquals(now.toString(), log.timestamp)
    }

    @Test
    fun conservaBloqueoSiLaSesionVencio() = runBlocking {
        seed(1, expiresAt = now.minusSeconds(1))
        val result = repository.completeBiometric(repository.currentSession()!!, BiometricOutcome.MATCHED, online = false)
        assertEquals("SESSION_EXPIRED", (result as AuthState.Rejected).code)
        assertTrue(database.sessionDao().current()!!.locked)
        assertEquals("BIOMETRIC_UNLOCK_FAILURE", database.auditLogDao().findByUser(1).single().eventType)
    }

    @Test
    fun unaCoincidenciaTardiaNoDesbloqueaOtraCuenta() = runBlocking {
        seed(1)
        val original = repository.currentSession()!!
        seed(2)
        val result = repository.completeBiometric(original, BiometricOutcome.MATCHED, online = false)
        assertTrue(result is AuthState.Rejected)
        assertTrue(database.sessionDao().current()!!.locked)
        assertEquals(2L, database.sessionDao().current()!!.userId)
        assertTrue(database.auditLogDao().findByUser(2).isEmpty())
        assertEquals("BIOMETRIC_UNLOCK_FAILURE", database.auditLogDao().findByUser(1).single().eventType)
    }

    @Test
    fun cancelarDejaBloqueadaLaSesionYRegistraElIntento() = runBlocking {
        seed(1)
        repository.completeBiometric(repository.currentSession()!!, BiometricOutcome.CANCELLED, online = false)
        assertTrue(database.sessionDao().current()!!.locked)
        val log = database.auditLogDao().findByUser(1).single()
        assertEquals("BIOMETRIC_UNLOCK_FAILURE", log.eventType)
        assertEquals("""{"resultado":"CANCELLED"}""", log.detailsJson)
    }

    private suspend fun seed(userId: Long, expiresAt: Instant = now.plusSeconds(60)) {
        database.sessionDao().upsert(LocalSessionEntity(
            tokenEncrypted = cipher.encrypt("test-token-$userId"), userId = userId,
            username = "usuario$userId", fullName = "Usuario $userId", role = "FISCALIZADOR", deviceId = "device-A",
            createdAt = now.minusSeconds(60).toString(), expiresAt = expiresAt.toString(),
            absoluteExpiresAt = now.plusSeconds(120).toString(), lastRenewedAt = now.minusSeconds(60).toString(),
            rememberMe = true, locked = true,
        ))
    }
}
