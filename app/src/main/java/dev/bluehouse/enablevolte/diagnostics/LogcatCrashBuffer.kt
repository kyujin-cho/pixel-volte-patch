package dev.bluehouse.enablevolte.diagnostics

import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Where [ExitReportProcessor] looks for the stack trace of a Java crash whose crash file is
 * missing. Returns the log text of process [pid] around the exit at [timestamp], or null.
 */
fun interface CrashLogSource {
    fun read(
        pid: Int,
        timestamp: Long,
    ): String?

    companion object {
        /** Never finds anything (API < 30, tests). */
        val NONE = CrashLogSource { _, _ -> null }
    }
}

/**
 * Reads the logcat **crash** buffer for one previous process of the app.
 *
 * `RuntimeInit`'s pre-handler logs `FATAL EXCEPTION` with the stack trace to the crash buffer
 * from inside the crashing process before any default handler runs, so the entry exists even when
 * [JavaCrashRecorder] did not write a file. An app reads its own uid's entries without
 * `READ_LOGS`. The buffer is in memory: it is lost on reboot and wraps eventually.
 *
 * The command is bounded by [timeoutMillis] and [maxBytes] (the head is kept: the exception comes
 * first). Any failure returns null.
 */
class LogcatCrashBuffer(
    private val timeoutMillis: Long = DEFAULT_TIMEOUT_MS,
    private val maxBytes: Int = DEFAULT_MAX_BYTES,
    private val start: (List<String>) -> Process = { ProcessBuilder(it).redirectErrorStream(true).start() },
) : CrashLogSource {
    override fun read(
        pid: Int,
        timestamp: Long,
    ): String? =
        try {
            run(command(pid, timestamp))
        } catch (_: Exception) {
            null
        }

    private fun run(command: List<String>): String? {
        val process = start(command)
        try {
            process.outputStream.close()
            val output = ByteArrayOutputStream()
            val truncated = AtomicBoolean(false)
            val reader =
                thread(name = "crash-log-reader", isDaemon = true) {
                    try {
                        process.inputStream.use { input ->
                            val chunk = ByteArray(READ_CHUNK)
                            while (true) {
                                val read = input.read(chunk)
                                if (read < 0) break
                                synchronized(output) {
                                    val room = maxBytes - output.size()
                                    if (read > room) {
                                        output.write(chunk, 0, room)
                                        truncated.set(true)
                                        // Enough: stop logcat instead of draining the rest.
                                        process.destroy()
                                        return@thread
                                    }
                                    output.write(chunk, 0, read)
                                }
                            }
                        }
                    } catch (_: Exception) {
                        // The stream is closed when the process is killed.
                    }
                }
            val finished = process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)
            if (!finished) process.destroyForcibly()
            reader.join(READER_JOIN_MS)
            val text = synchronized(output) { String(output.toByteArray(), Charsets.UTF_8) }
            // A non-zero exit with output is usually logcat's own error message, not log entries.
            if (finished && !truncated.get() && process.exitValue() != 0) return null
            return clean(text, truncated.get() || !finished)
        } finally {
            process.destroy()
        }
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 5_000L
        const val DEFAULT_MAX_BYTES = 256 * 1024
        private const val READ_CHUNK = 16 * 1024
        private const val READER_JOIN_MS = 1_000L

        /** How far before the exit entries are read, so an earlier process with the same pid is not. */
        const val LOOKBACK_MS = 60_000L

        /** `logcat -d -b crash -v threadtime --pid=<pid> -T <exit - LOOKBACK_MS as epoch seconds>`. */
        fun command(
            pid: Int,
            timestamp: Long,
        ): List<String> {
            val since = (timestamp - LOOKBACK_MS).coerceAtLeast(0)
            val epoch = String.format(Locale.US, "%d.%03d", since / 1000, since % 1000)
            return listOf("logcat", "-d", "-b", "crash", "-v", "threadtime", "--pid=$pid", "-T", epoch)
        }

        /**
         * Drops logcat's `--------- beginning of crash` separators; returns null when no log entry
         * is left. [cut] appends a marker saying the output was incomplete.
         */
        fun clean(
            text: String,
            cut: Boolean,
        ): String? {
            val lines = text.lines().filter { it.isNotBlank() && !it.startsWith("--------- ") }
            if (lines.isEmpty()) return null
            val body = lines.joinToString("\n", postfix = "\n")
            return if (cut) "$body--- cut by Pixel IMS: crash log exceeded the size or time limit ---\n" else body
        }
    }
}
