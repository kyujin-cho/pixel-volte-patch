package dev.bluehouse.enablevolte

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PersistentVolteTest {
    private class FakeStore(
        var optIn: Int = -1,
        var mode: Int = -1,
        val imsBusy: Boolean = false,
        val readOnly: Boolean = false,
    ) : VolteOptInStore {
        override var backup: VolteOptInBackup? = null

        override fun readOptIn() = optIn

        override fun readEnhanced4gMode() = mode

        override fun applyOptIn(value: Int) {
            if (imsBusy) throw IllegalStateException("busy")
            if (!readOnly) optIn = value
        }

        override fun enableEnhanced4gMode() {
            if (!imsBusy && !readOnly) mode = 1
        }

        override fun writeOptIn(value: Int) {
            if (!readOnly) optIn = value
        }

        override fun writeEnhanced4gMode(value: Int) {
            if (!readOnly) mode = value
        }
    }

    @Test
    fun turningOffRestoresTheOriginalValues() {
        val store = FakeStore(optIn = -1, mode = 0)
        val volte = PersistentVolte(store)
        volte.enable()
        assertTrue(volte.isEnabled)
        assertEquals(1, store.mode)
        // A second enable must not overwrite the backup with our own values.
        volte.enable()
        volte.disable()
        assertFalse(volte.isEnabled)
        assertEquals(-1, store.optIn)
        assertEquals(0, store.mode)
        assertNull(store.backup)
    }

    @Test
    fun savesTheValuesWhenTheImsServiceIsBusy() {
        val store = FakeStore(imsBusy = true)
        PersistentVolte(store).enable()
        assertEquals(1, store.optIn)
        assertEquals(1, store.mode)
    }

    @Test
    fun reportsARejectedWrite() {
        assertNotNull(runCatching { PersistentVolte(FakeStore(readOnly = true)).enable() }.exceptionOrNull())
    }

    @Test
    fun offAlwaysTurnsOffEvenWhenItWasOnBefore() {
        val store = FakeStore(optIn = 1, mode = 1)
        val volte = PersistentVolte(store)
        volte.enable()
        volte.disable()
        assertFalse(volte.isEnabled)
    }

    @Test
    fun backupRoundTrips() {
        val backup = VolteOptInBackup(-1, 1)
        assertEquals(backup, VolteOptInBackup.decode(backup.encode()))
        assertNull(VolteOptInBackup.decode("1"))
        assertNull(VolteOptInBackup.decode("a,b"))
        assertNull(VolteOptInBackup.decode(null))
    }
}
