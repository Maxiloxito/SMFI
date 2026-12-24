package cl.smfi.auth

class LockManager(
    private val inactivityMillis: Long = DEFAULT_INACTIVITY_MILLIS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private var lastInteraction: Long = clock()
    private var manualLock = false

    fun touch() {
        lastInteraction = clock()
    }

    fun lock() {
        manualLock = true
    }

    fun unlock() {
        manualLock = false
        touch()
    }

    fun isLocked(): Boolean = manualLock || idleMillis() >= inactivityMillis

    fun idleMillis(): Long = (clock() - lastInteraction).coerceAtLeast(0)

    fun remainingInactivityMillis(): Long = (inactivityMillis - idleMillis()).coerceAtLeast(0)

    companion object {
        const val DEFAULT_INACTIVITY_MILLIS = 5 * 60 * 1000L
    }
}
