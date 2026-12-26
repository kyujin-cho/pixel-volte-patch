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

/** Outcome of the latest re-apply check, over all subscriptions. */
enum class ReapplyState {
    NOTHING_TO_DO,

    /** Shizuku, the SIM or the phone process is not ready, or a re-apply was just started. */
    WAITING,
    IN_PLACE,

    /** The overrides never stick and the attempts of this boot are used up. */
    GAVE_UP,
}

/** Reads which keys are overridden from `dumpsys carrier_config`. */
object OverrideDump {
    private val PHONE = Regex("""^Phone Id = (\d+)$""")
    private val ENTRY = Regex("""^([A-Za-z0-9_.\-]+) = .*$""")

    /** Keys of the `mOverrideConfigs` section, per phone (SIM slot) index. */
    fun overriddenKeys(dump: String): Map<Int, Set<String>> {
        val keys = LinkedHashMap<Int, MutableSet<String>>()
        var phone: Int? = null
        var inSection = false
        for (raw in dump.lineSequence()) {
            val line = raw.trim()
            val phoneMatch = PHONE.matchEntire(line)
            when {
                phoneMatch != null -> {
                    phone = phoneMatch.groupValues[1].toInt()
                    inSection = false
                }
                line == "mOverrideConfigs :" -> inSection = true
                line.isEmpty() -> inSection = false
                inSection && phone != null ->
                    ENTRY.matchEntire(line)?.let { keys.getOrPut(phone) { linkedSetOf() }.add(it.groupValues[1]) }
            }
        }
        return keys
    }
}

/**
 * The SIM a stored set was made for, as `carrierId:mccmnc`. Only the network code is compared: the
 * carrier id is resolved late during boot and can change with a carrier list update.
 */
object SimIdentity {
    private fun network(identity: String): String? = identity.substringAfter(':').takeIf { it.length >= 5 && it.all(Char::isDigit) }

    fun mayApply(
        recorded: String,
        current: String,
    ): Boolean {
        val a = network(recorded) ?: return true
        val b = network(current) ?: return true
        return a == b
    }
}

/**
 * Bounds automatic re-applies of one subscription, so an override the platform never reports
 * back (it would mismatch forever) cannot re-apply in a loop on every config change broadcast.
 * The caller drops the state once a check finds the overrides in place, so only re-applies that
 * do not stick count against [MAX_ATTEMPTS_PER_BOOT].
 */
object ReapplyGuard {
    const val MIN_INTERVAL_MS = 10_000L
    const val MAX_ATTEMPTS_PER_BOOT = 8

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

    /**
     * How long to wait before a refused re-apply may be tried again, or null when nothing is
     * gained by waiting (allowed right now, or the attempts of this boot are used up).
     */
    fun retryDelayMs(
        previous: State?,
        bootCount: Int,
        now: Long,
    ): Long? {
        if (previous == null || mayReapply(previous, bootCount, now)) return null
        if (previous.attempts >= MAX_ATTEMPTS_PER_BOOT) return null
        return MIN_INTERVAL_MS - (now - previous.lastAttemptAt)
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
