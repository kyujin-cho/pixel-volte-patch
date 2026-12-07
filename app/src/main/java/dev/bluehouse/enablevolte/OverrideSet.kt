package dev.bluehouse.enablevolte

import java.net.URLDecoder
import java.net.URLEncoder

/**
 * The carrier config overrides the user made for one subscription, kept so they can be applied
 * again after the phone process forgets them (reboot, phone process restart).
 *
 * Values are the types a carrier config override can hold here: Boolean, Int, Long, Double,
 * String and their arrays. Pure Kotlin, so it is unit tested on the JVM.
 */
object OverrideSet {
    private const val SEPARATOR = '\t'
    private const val ITEM_SEPARATOR = ','

    private fun isSupported(value: Any?): Boolean =
        value is Boolean || value is Int || value is Long || value is Double || value is String ||
            value is BooleanArray || value is IntArray || value is LongArray || value is DoubleArray ||
            (value is Array<*> && value.all { it is String })

    /** Returns [stored] with [changes] applied on top; unsupported values are dropped. */
    fun merge(
        stored: Map<String, Any>,
        changes: Map<String, Any?>,
    ): Map<String, Any> {
        val merged = LinkedHashMap(stored)
        for ((key, value) in changes) {
            if (value != null && isSupported(value)) {
                merged[key] = value
            }
        }
        return merged
    }

    /**
     * Takes a failed change back out of [current]: each key of [changes] that still holds the
     * failed value goes back to its [previous] value, or is removed if it had none. Keys a later
     * change has written again are kept.
     */
    fun revert(
        current: Map<String, Any>,
        previous: Map<String, Any>?,
        changes: Map<String, Any?>,
    ): Map<String, Any> {
        val reverted = LinkedHashMap(current)
        for ((key, value) in changes) {
            if (!valuesEqual(reverted[key], value)) continue
            val before = previous?.get(key)
            if (before != null) reverted[key] = before else reverted.remove(key)
        }
        return reverted
    }

    fun valuesEqual(
        a: Any?,
        b: Any?,
    ): Boolean =
        when {
            a is BooleanArray && b is BooleanArray -> a.contentEquals(b)
            a is IntArray && b is IntArray -> a.contentEquals(b)
            a is LongArray && b is LongArray -> a.contentEquals(b)
            a is DoubleArray && b is DoubleArray -> a.contentEquals(b)
            a is Array<*> && b is Array<*> -> a.contentEquals(b)
            else -> a == b
        }

    /** Keys of [stored] whose live value (read through [live]) differs from the stored one. */
    fun mismatchedKeys(
        stored: Map<String, Any>,
        live: (String) -> Any?,
    ): List<String> = stored.filter { (key, value) -> !valuesEqual(value, live(key)) }.keys.toList()

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun dec(s: String): String = URLDecoder.decode(s, "UTF-8")

    private fun items(raw: String): List<String> = if (raw.isEmpty()) emptyList() else raw.split(ITEM_SEPARATOR)

    /** One line per key: `type<TAB>key<TAB>value`, every string URL-encoded. */
    fun encode(values: Map<String, Any>): String =
        buildString {
            for ((key, value) in values) {
                val (type, raw) =
                    when (value) {
                        is Boolean -> "b" to value.toString()
                        is Int -> "i" to value.toString()
                        is Long -> "l" to value.toString()
                        is Double -> "d" to value.toString()
                        is String -> "s" to enc(value)
                        is BooleanArray -> "ba" to value.joinToString(ITEM_SEPARATOR.toString())
                        is IntArray -> "ia" to value.joinToString(ITEM_SEPARATOR.toString())
                        is LongArray -> "la" to value.joinToString(ITEM_SEPARATOR.toString())
                        is DoubleArray -> "da" to value.joinToString(ITEM_SEPARATOR.toString())
                        // Count-prefixed: without it [] and [""] would both encode as nothing.
                        is Array<*> -> "sa" to "${value.size}:" + value.joinToString(ITEM_SEPARATOR.toString()) { enc(it as String) }
                        else -> continue
                    }
                append(type)
                    .append(SEPARATOR)
                    .append(enc(key))
                    .append(SEPARATOR)
                    .append(raw)
                    .append('\n')
            }
        }

    // URL-encoded items never contain ':' or ',', so the count and the items split unambiguously.
    private fun decodeStringArray(raw: String): Array<String> {
        val colon = raw.indexOf(':')
        require(colon > 0) { "missing string array count" }
        val count = raw.substring(0, colon).toInt()
        val body = raw.substring(colon + 1)
        val items = if (count == 0) emptyList() else body.split(ITEM_SEPARATOR)
        require(count >= 0 && items.size == count && (count > 0 || body.isEmpty())) { "string array count mismatch" }
        return items.map { dec(it) }.toTypedArray()
    }

    /** Parses [encode]'s output; malformed lines are skipped. */
    fun decode(text: String): Map<String, Any> {
        val values = LinkedHashMap<String, Any>()
        for (line in text.lineSequence()) {
            val parts = line.split(SEPARATOR)
            if (parts.size != 3) continue
            val (type, rawKey, raw) = parts
            try {
                val value: Any =
                    when (type) {
                        "b" -> raw.toBooleanStrict()
                        "i" -> raw.toInt()
                        "l" -> raw.toLong()
                        "d" -> raw.toDouble()
                        "s" -> dec(raw)
                        "ba" -> items(raw).map { it.toBooleanStrict() }.toBooleanArray()
                        "ia" -> items(raw).map { it.toInt() }.toIntArray()
                        "la" -> items(raw).map { it.toLong() }.toLongArray()
                        "da" -> items(raw).map { it.toDouble() }.toDoubleArray()
                        "sa" -> decodeStringArray(raw)
                        else -> continue
                    }
                values[dec(rawKey)] = value
            } catch (_: IllegalArgumentException) {
                // Bad number, boolean or URL escape (NumberFormatException is one too).
            }
        }
        return values
    }
}

/**
 * Bounds automatic re-applies of one subscription, so an override the platform never reports
 * back (it would mismatch forever) cannot re-apply in a loop on every config change broadcast.
 * The caller drops the state once a check finds the overrides in place, so only re-applies that
 * do not stick count against [MAX_ATTEMPTS_PER_BOOT].
 */
object ReapplyGuard {
    const val MIN_INTERVAL_MS = 30_000L
    const val MAX_ATTEMPTS_PER_BOOT = 3

    data class State(
        val bootCount: Int,
        val attempts: Int,
        val lastAttemptAt: Long,
    )

    /** Whether a re-apply may start now, given the [previous] attempt state (null: none yet). */
    fun mayReapply(
        previous: State?,
        bootCount: Int,
        now: Long,
    ): Boolean {
        if (previous == null || previous.bootCount != bootCount) return true
        if (previous.attempts >= MAX_ATTEMPTS_PER_BOOT) return false
        // Times are SystemClock.elapsedRealtime() within one boot; a stale state from another boot
        // has a smaller-or-larger value, so treat "now before the last attempt" as long ago.
        return now < previous.lastAttemptAt || now - previous.lastAttemptAt >= MIN_INTERVAL_MS
    }

    /** The state to save once a re-apply was started. */
    fun next(
        previous: State?,
        bootCount: Int,
        now: Long,
    ): State {
        val attempts = if (previous == null || previous.bootCount != bootCount) 0 else previous.attempts
        return State(bootCount, attempts + 1, now)
    }
}
