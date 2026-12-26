package dev.bluehouse.enablevolte

import android.content.Context
import android.util.Log
import androidx.compose.runtime.mutableIntStateOf
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** A short, on-device history of the automatic re-apply, shown on the home page. */
object ReapplyLog {
    private const val TAG = "ReapplyLog"
    private const val MAX_LINES = 120

    /** Bumped after each new line, so an open page can reload. */
    val revision = mutableIntStateOf(0)

    private var lastMessage: String? = null

    private fun file(context: Context) = File(context.filesDir, "reapply-log.txt")

    /** Adds [message], unless it only repeats the previous one. */
    @Synchronized
    fun add(
        context: Context,
        message: String,
    ) {
        Log.i(TAG, message)
        if (message == lastMessage) return
        lastMessage = message
        try {
            val time = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date())
            val file = file(context)
            val lines = (if (file.exists()) file.readLines() else emptyList()) + "$time $message"
            file.writeText(lines.takeLast(MAX_LINES).joinToString("\n", postfix = "\n"))
        } catch (e: Exception) {
            Log.w(TAG, "Failed to write the re-apply log", e)
        }
        android.os.Handler(android.os.Looper.getMainLooper()).post { revision.intValue++ }
    }

    @Synchronized
    fun read(context: Context): List<String> =
        try {
            file(context).takeIf { it.exists() }?.readLines().orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
}
