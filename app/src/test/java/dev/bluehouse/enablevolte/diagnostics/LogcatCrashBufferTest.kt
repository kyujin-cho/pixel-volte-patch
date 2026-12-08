package dev.bluehouse.enablevolte.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit

class LogcatCrashBufferTest {
    /** A finished process that printed [output] and exited with [exitCode]. */
    private class FakeProcess(
        output: String,
        private val exitCode: Int = 0,
    ) : Process() {
        private val input = ByteArrayInputStream(output.toByteArray())

        override fun getOutputStream(): OutputStream = OutputStream.nullOutputStream()

        override fun getInputStream(): InputStream = input

        override fun getErrorStream(): InputStream = InputStream.nullInputStream()

        override fun waitFor(): Int = exitCode

        override fun waitFor(
            timeout: Long,
            unit: TimeUnit,
        ): Boolean = true

        override fun exitValue(): Int = exitCode

        override fun destroy() {}
    }

    private val fatal =
        """
        --------- beginning of crash
        12-08 20:44:11.755 11657 11717 E AndroidRuntime: FATAL EXCEPTION: main
        12-08 20:44:11.755 11657 11717 E AndroidRuntime: java.lang.IllegalStateException: boom
        """.trimIndent() + "\n"

    @Test
    fun `command reads the crash buffer of one pid since shortly before the exit`() {
        assertEquals(
            listOf("logcat", "-d", "-b", "crash", "-v", "threadtime", "--pid=42", "-T", "1796730191.755"),
            LogcatCrashBuffer.command(42, 1_796_730_251_755L),
        )
    }

    @Test
    fun `entries are returned without the buffer separator`() {
        var command: List<String>? = null
        val reader =
            LogcatCrashBuffer(start = {
                command = it
                FakeProcess(fatal)
            })
        val text = reader.read(11657, 1_796_730_251_763L)!!
        assertTrue(text.startsWith("12-08 20:44:11.755 11657 11717 E AndroidRuntime: FATAL EXCEPTION: main\n"))
        assertTrue(text.endsWith("IllegalStateException: boom\n"))
        assertEquals("--pid=11657", command!![6])
    }

    @Test
    fun `no entries, an error exit or a failing start give null`() {
        assertNull(LogcatCrashBuffer(start = { FakeProcess("--------- beginning of crash\n") }).read(1, 1_000_000))
        assertNull(LogcatCrashBuffer(start = { FakeProcess("logcat: unknown option\n", exitCode = 1) }).read(1, 1_000_000))
        assertNull(LogcatCrashBuffer(start = { throw IOException("no logcat") }).read(1, 1_000_000))
    }

    @Test
    fun `output beyond the size limit is cut with a marker`() {
        val long = (1..500).joinToString("\n") { "12-08 20:44:11.755 1 1 E AndroidRuntime: \tat frame$it" }
        val text = LogcatCrashBuffer(maxBytes = 1024, start = { FakeProcess(long) }).read(1, 1_000_000)!!
        assertTrue(text.startsWith("12-08 20:44:11.755 1 1 E AndroidRuntime: \tat frame1\n"))
        assertTrue(text.endsWith("exceeded the size or time limit ---\n"))
        assertTrue(text.length < 1200)
    }
}
