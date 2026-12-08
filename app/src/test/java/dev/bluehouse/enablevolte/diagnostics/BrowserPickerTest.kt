package dev.bluehouse.enablevolte.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BrowserPickerTest {
    @Test
    fun usesDefaultBrowser() {
        assertEquals("com.android.chrome", BrowserPicker.pick("com.android.chrome", listOf("org.mozilla.firefox", "com.android.chrome")))
    }

    @Test
    fun resolverDefaultFallsBackToFirstCandidate() {
        assertEquals("org.mozilla.firefox", BrowserPicker.pick("android", listOf("org.mozilla.firefox", "com.android.chrome")))
    }

    @Test
    fun githubAppDefaultIsSkipped() {
        assertEquals("com.android.chrome", BrowserPicker.pick("com.github.android", listOf("com.github.android", "com.android.chrome")))
    }

    @Test
    fun githubAppOnlyGivesNull() {
        assertNull(BrowserPicker.pick("com.github.android", listOf("com.github.android")))
    }

    @Test
    fun noCandidatesGivesNull() {
        assertNull(BrowserPicker.pick(null, emptyList()))
        assertNull(BrowserPicker.pick("android", emptyList()))
    }
}
