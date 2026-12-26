package dev.bluehouse.enablevolte

/** The two saved VoLTE values of a SIM before the app changed them; -1 means never set. */
data class VolteOptInBackup(
    val optIn: Int,
    val enhanced4gMode: Int,
) {
    fun encode(): String = "$optIn,$enhanced4gMode"

    companion object {
        fun decode(raw: String?): VolteOptInBackup? {
            val parts = raw?.split(',')?.map { it.toIntOrNull() ?: return null } ?: return null
            return if (parts.size == 2) VolteOptInBackup(parts[0], parts[1]) else null
        }
    }
}

/** Reads and writes the values [PersistentVolte] needs; implemented on top of the phone service. */
interface VolteOptInStore {
    var backup: VolteOptInBackup?

    fun readOptIn(): Int

    fun readEnhanced4gMode(): Int

    /** Writes the opt-in through the IMS stack, so it takes effect at once. */
    fun applyOptIn(value: Int)

    /** Turns the "4G calling" user setting on. */
    fun enableEnhanced4gMode()

    /** Writes the saved values only. */
    fun writeOptIn(value: Int)

    fun writeEnhanced4gMode(value: Int)
}

/**
 * VoLTE that survives a reboot without Shizuku.
 *
 * Android keeps a per-SIM "VoIMS opt-in" in its subscription database and checks it before
 * `carrier_volte_available_bool` (ImsManager.isVolteEnabledByPlatform). Unlike a carrier config
 * override it is not lost on reboot. It covers VoLTE only.
 */
class PersistentVolte(
    private val store: VolteOptInStore,
) {
    val isEnabled: Boolean get() = store.readOptIn() == ON

    fun enable() {
        if (store.backup == null) {
            store.backup = VolteOptInBackup(store.readOptIn(), store.readEnhanced4gMode())
        }
        write(ON)
        // With the opt-in on, Android uses the user setting as is, and "never set" counts as off.
        runCatching { store.enableEnhanced4gMode() }
        if (store.readEnhanced4gMode() != ON) store.writeEnhanced4gMode(ON)
        check(isEnabled && store.readEnhanced4gMode() == ON) { "Android did not keep the VoLTE opt-in" }
    }

    /** Turns the opt-in off and puts back what was there before. */
    fun disable() {
        val backup = store.backup
        write(OFF)
        if (backup != null) {
            if (backup.optIn != ON) store.writeOptIn(backup.optIn)
            store.writeEnhanced4gMode(backup.enhanced4gMode)
        }
        check(!isEnabled) { "Android did not clear the VoLTE opt-in" }
        store.backup = null
    }

    private fun write(value: Int) {
        // The IMS service may be busy and report an error after the value was already saved.
        val failure = runCatching { store.applyOptIn(value) }.exceptionOrNull()
        if (store.readOptIn() == value) return
        store.writeOptIn(value)
        if (store.readOptIn() != value) throw failure ?: IllegalStateException("Android rejected the VoLTE opt-in")
    }

    private companion object {
        const val ON = 1
        const val OFF = 0
    }
}
