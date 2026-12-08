package dev.bluehouse.enablevolte.diagnostics

/**
 * Texts of the payload of a `JAVA_CRASH` report. The payload always says where its stack trace
 * came from, and when there is none, why, so a report never silently lacks an explanation.
 */
internal object JavaCrashPayload {
    const val SOURCE_CRASH_FILE = "Trace source: crash file (written by the app's uncaught exception handler)"
    const val SOURCE_CRASH_LOG = "Trace source: logcat crash buffer"
    const val NO_TRACE = "No stack trace is available for this crash."

    /** Put before the content of the matched crash file. */
    fun crashFileHeader(): String = "$SOURCE_CRASH_FILE\n\n"

    fun fromCrashLog(
        details: ExitDetails,
        log: String,
    ): String =
        buildString {
            append("$SOURCE_CRASH_LOG (pid ${details.pid})\n")
            append("No crash file from the app's uncaught exception handler matched this exit; ")
            append("these are the crash log entries the system kept for the process.\n\n")
            append(log)
        }

    /**
     * Explains that neither source had a trace and lists what the exit record has. [updatedAt]
     * is set when the app was updated after the exit.
     */
    fun missing(
        details: ExitDetails,
        updatedAt: Long?,
    ): String =
        buildString {
            append("$NO_TRACE\n")
            append("- No crash file from the app's uncaught exception handler matched this exit ")
            append("(same pid, or within ${ExitReportProcessor.MATCH_WINDOW_MS / 1000} s).\n")
            append("- The logcat crash buffer had no entries for the process ")
            append("(the buffer is cleared on reboot and wraps over time).\n")
            if (updatedAt != null) {
                append("- The app was updated after this crash (at ${ReportEnvironment.formatTimestamp(updatedAt)}). ")
                append("The crashed process ran an earlier install, which may not have recorded stack traces ")
                append("(Pixel IMS records them since 1.5.0b2).\n")
            }
            append("\nExit record:\n")
            append("Time: ${details.timestamp} (${ReportEnvironment.formatTimestamp(details.timestamp)})\n")
            append("Pid: ${details.pid}\n")
            append("Process: ${details.processName ?: "unknown"}\n")
            append("Description: ${details.description ?: "none"}\n")
            append("Importance: ${details.importance?.toString() ?: "unknown"}\n")
            details.status?.let { append("Status: $it\n") }
        }
}
