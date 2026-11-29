package dev.bluehouse.enablevolte

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.telephony.CarrierConfigManager
import android.telephony.SubscriptionInfo
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.compose.runtime.mutableIntStateOf
import org.lsposed.hiddenapibypass.HiddenApiBypass
import rikka.shizuku.Shizuku
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

// The user's setting; backed up like the other settings.
private const val REAPPLY_PREFS_NAME = "config_reapply"
private const val KEY_REAPPLY_ENABLED = "reapply_enabled"

// Per-boot attempt state; device-local, excluded from backup (see res/xml/*backup*_rules.xml).
private const val GUARD_PREFS_NAME = "config_reapply_guard"

/** Whether the app re-applies the stored overrides when the system has lost them. Default on. */
fun isReapplyEnabled(context: Context): Boolean =
    context
        .getSharedPreferences(REAPPLY_PREFS_NAME, Context.MODE_PRIVATE)
        .getBoolean(KEY_REAPPLY_ENABLED, true)

fun setReapplyEnabled(
    context: Context,
    enabled: Boolean,
) {
    context
        .getSharedPreferences(REAPPLY_PREFS_NAME, Context.MODE_PRIVATE)
        .edit()
        .putBoolean(KEY_REAPPLY_ENABLED, enabled)
        .apply()
    ConfigReapplier.onSettingChanged(context, enabled)
}

/**
 * Keeps the overrides the user made and applies them again when the platform has forgotten them.
 *
 * Recent Pixel builds reject `overrideConfig(persistent = true)` from anything but a system app
 * (shell and root included), so overrides only live as long as the phone process. This class
 * records every override the app writes (per subscription id, in `filesDir/overrides/`) and, when
 * Shizuku becomes available, after boot, after an app update and on every carrier config change,
 * compares them with the live config and re-applies the stored set if any value differs.
 *
 * - Loop guard: the live-value comparison (the broadcast our own re-apply causes finds everything
 *   in place, and a check after each re-apply confirms it), plus [ReapplyGuard] for values that
 *   never stick.
 * - A stored set is only applied to the SIM it was made for: `<subId>.id` keeps the carrier
 *   identity seen when it was recorded.
 * - A change that fails to apply is taken back out of the store.
 *
 * File and preference work runs on one background thread, in submission order; applying runs on
 * the main thread like every other change.
 */
object ConfigReapplier {
    private const val TAG = "ConfigReapplier"
    private const val OVERRIDES_DIR = "overrides"
    private const val KEY_GUARD_PREFIX = "guard_"
    private const val USER_SERVICE_WAIT_MS = 3_000L
    private const val USER_SERVICE_POLL_MS = 100L

    // Changes the user makes reach the platform one broker run at a time, so a config change
    // broadcast in between would see the later ones as "lost". Leave a subscription alone for
    // this long after the app wrote to it.
    private const val RECENT_WRITE_MS = 10_000L

    // overrideConfig returns before the phone process has merged the override (it does that on
    // its own handler), so the check after a re-apply waits a little.
    private const val VERIFY_DELAY_MS = 2_000L

    private val executor = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, TAG).apply { isDaemon = true } }
    private val mainHandler = Handler(Looper.getMainLooper())

    /** Bumped on the main thread after each background re-apply, so open pages can reload. */
    val revision = mutableIntStateOf(0)

    @Volatile
    private var installed = false

    // Confined to the executor thread.
    private var exemptionsAdded = false

    private val lastWriteAt = ConcurrentHashMap<Int, Long>()
    private val writeGenerations = ConcurrentHashMap<Int, AtomicLong>()

    private val nextToken = AtomicLong()

    /** What a recorded change replaced, kept until the change is known to have applied. */
    private class Undo(
        val subId: Int,
        val previous: Map<String, Any>?,
        val changes: Map<String, Any?>?,
    )

    private val pendingUndos = ConcurrentHashMap<Long, Undo>()

    private fun generation(subId: Int) = writeGenerations.getOrPut(subId) { AtomicLong() }

    /** Registers the Shizuku trigger. Call once from [android.app.Application.onCreate]. */
    fun install(context: Context) {
        if (installed) return
        installed = true
        val appContext = context.applicationContext
        executor.execute { updateReceiverState(appContext) }
        // Sticky: also fires right away when the binder is already there (app start).
        Shizuku.addBinderReceivedListenerSticky { requestReapply(appContext, "Shizuku binder received") }
    }

    fun onSettingChanged(
        context: Context,
        enabled: Boolean,
    ) {
        val appContext = context.applicationContext
        executor.execute { updateReceiverState(appContext) }
        if (enabled) {
            requestReapply(appContext, "setting enabled")
        }
    }

    // ---- Store ------------------------------------------------------------------------------

    private fun overridesDir(context: Context) = File(context.filesDir, OVERRIDES_DIR)

    private fun overridesFile(
        context: Context,
        subId: Int,
    ) = File(overridesDir(context), "$subId.txt")

    private fun identityFile(
        context: Context,
        subId: Int,
    ) = File(overridesDir(context), "$subId.id")

    private fun readStored(
        context: Context,
        subId: Int,
    ): Map<String, Any>? {
        val file = overridesFile(context, subId)
        return try {
            if (file.exists()) OverrideSet.decode(file.readText()) else null
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read stored overrides of subId $subId", e)
            null
        }
    }

    private fun writeAtomically(
        file: File,
        text: String,
    ) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(file)) {
            tmp.delete()
            throw java.io.IOException("Failed to replace $file")
        }
    }

    /** Saves [values] for [subId]; an empty set removes the subscription's files. */
    private fun saveStored(
        context: Context,
        subId: Int,
        values: Map<String, Any>,
    ) {
        if (values.isEmpty()) {
            overridesFile(context, subId).delete()
            identityFile(context, subId).delete()
        } else {
            writeAtomically(overridesFile(context, subId), OverrideSet.encode(values))
        }
    }

    private fun storedSubIds(context: Context): List<Int> =
        overridesDir(context)
            .listFiles { file -> file.name.endsWith(".txt") }
            ?.mapNotNull { it.name.removeSuffix(".txt").toIntOrNull() }
            .orEmpty()

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun identityOf(info: SubscriptionInfo): String = "${info.carrierId}:${info.mccString}${info.mncString}"

    private fun readIdentity(
        context: Context,
        subId: Int,
    ): String? =
        try {
            identityFile(context, subId).takeIf { it.exists() }?.readText()?.trim()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read the SIM identity of subId $subId", e)
            null
        }

    /** Best effort: the identity is also taken on first use by the re-apply check. */
    private fun recordIdentityIfMissing(
        context: Context,
        subId: Int,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        if (identityFile(context, subId).exists()) return
        try {
            ensureExemptions()
            if (!isShizukuPermissionGranted()) return
            val info = CarrierModer(context).subscriptions.firstOrNull { it.subscriptionId == subId } ?: return
            writeAtomically(identityFile(context, subId), identityOf(info))
        } catch (e: Exception) {
            Log.w(TAG, "Failed to record the SIM identity of subId $subId", e)
        } catch (e: LinkageError) {
            Log.w(TAG, "Failed to record the SIM identity of subId $subId", e)
        }
    }

    @Suppress("DEPRECATION")
    private fun bundleToMap(bundle: Bundle): Map<String, Any?> =
        bundle
            .keySet()
            .filter { !it.startsWith("moder_") }
            .associateWith { bundle.get(it) }

    /**
     * Records an override the app is writing for [subId]: [values] are merged into the stored
     * set, or the stored set is dropped when [values] is null (all overrides cleared). Returns a
     * token to pass to [onRecordedApplyFinished] once the outcome of the change is known.
     */
    fun record(
        context: Context,
        subId: Int,
        values: Bundle?,
    ): Long {
        val token = nextToken.incrementAndGet()
        if (subId < 0) return token
        lastWriteAt[subId] = SystemClock.elapsedRealtime()
        generation(subId).incrementAndGet()
        val appContext = context.applicationContext
        // Copied now: the broker adds its own arguments to the same Bundle.
        val changes = values?.let(::bundleToMap)
        executor.execute {
            try {
                val previous = readStored(appContext, subId)
                pendingUndos[token] = Undo(subId, previous, changes)
                if (changes == null) {
                    saveStored(appContext, subId, emptyMap())
                } else {
                    saveStored(appContext, subId, OverrideSet.merge(previous.orEmpty(), changes))
                    recordIdentityIfMissing(appContext, subId)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to record overrides of subId $subId", e)
            }
            updateReceiverState(appContext)
        }
        return token
    }

    /** The change recorded under [token] finished; on failure ([error] non-null) it is taken back out. */
    fun onRecordedApplyFinished(
        context: Context,
        token: Long,
        error: String?,
    ) {
        val appContext = context.applicationContext
        executor.execute {
            val undo = pendingUndos.remove(token) ?: return@execute
            if (error == null) return@execute
            try {
                revert(appContext, undo)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to take a failed change of subId ${undo.subId} out of the store", e)
            }
            updateReceiverState(appContext)
        }
    }

    private fun revert(
        context: Context,
        undo: Undo,
    ) {
        val current = readStored(context, undo.subId)
        if (undo.changes == null) {
            // A failed "clear all": the overrides are still live, so keep them, unless the user
            // has recorded something new since.
            if (current == null && undo.previous != null) {
                saveStored(context, undo.subId, undo.previous)
                Log.i(TAG, "Clearing subId ${undo.subId} failed, keeping its stored overrides")
            }
            return
        }
        val reverted = OverrideSet.revert(current.orEmpty(), undo.previous, undo.changes)
        saveStored(context, undo.subId, reverted)
        Log.i(TAG, "Took the failed change of subId ${undo.subId} out of the store: ${undo.changes.keys}")
    }

    /** The broadcast receiver is only enabled while there is something to re-apply. */
    private fun updateReceiverState(context: Context) {
        try {
            val wanted = isReapplyEnabled(context) && storedSubIds(context).isNotEmpty()
            val component = ComponentName(context, ConfigReapplyReceiver::class.java)
            val pm = context.packageManager
            val state =
                if (wanted) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            if (pm.getComponentEnabledSetting(component) != state) {
                pm.setComponentEnabledSetting(component, state, PackageManager.DONT_KILL_APP)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to update the receiver state", e)
        }
    }

    // ---- Guard ------------------------------------------------------------------------------

    private fun bootCount(context: Context): Int =
        try {
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)
        } catch (_: Exception) {
            0
        }

    private fun guardPrefs(context: Context) = context.getSharedPreferences(GUARD_PREFS_NAME, Context.MODE_PRIVATE)

    private fun readGuard(
        context: Context,
        subId: Int,
    ): ReapplyGuard.State? {
        val raw = guardPrefs(context).getString(KEY_GUARD_PREFIX + subId, null) ?: return null
        val parts = raw.split(',')
        if (parts.size != 3) return null
        return try {
            ReapplyGuard.State(parts[0].toInt(), parts[1].toInt(), parts[2].toLong())
        } catch (_: NumberFormatException) {
            null
        }
    }

    private fun writeGuard(
        context: Context,
        subId: Int,
        state: ReapplyGuard.State,
    ) {
        // commit(): the broadcast our own re-apply triggers may start a fresh process right away.
        guardPrefs(context)
            .edit()
            .putString(KEY_GUARD_PREFIX + subId, "${state.bootCount},${state.attempts},${state.lastAttemptAt}")
            .commit()
    }

    private fun clearGuard(
        context: Context,
        subId: Int,
    ) {
        val prefs = guardPrefs(context)
        if (prefs.contains(KEY_GUARD_PREFIX + subId)) {
            prefs.edit().remove(KEY_GUARD_PREFIX + subId).commit()
        }
    }

    // ---- Re-apply ---------------------------------------------------------------------------

    private fun ensureExemptions() {
        // This can run without HomeActivity ever starting (boot, broadcast), so the hidden
        // telephony APIs need their exemptions here too (once: only this thread sets them).
        if (!exemptionsAdded) {
            HiddenApiBypass.addHiddenApiExemptions("L")
            HiddenApiBypass.addHiddenApiExemptions("I")
            exemptionsAdded = true
        }
    }

    /** Counts the work of one request; [onDone] runs once the check and its re-applies are over. */
    private class Tracker(
        private val onDone: (() -> Unit)?,
    ) {
        private val remaining = AtomicInteger(1)
        private val done = AtomicBoolean(false)

        fun begin() {
            remaining.incrementAndGet()
        }

        fun end() {
            if (remaining.decrementAndGet() == 0 && done.compareAndSet(false, true)) {
                onDone?.invoke()
            }
        }
    }

    private class Candidate(
        val subId: Int,
        val moder: SubscriptionModer,
        val bundle: Bundle,
        val generation: Long,
        val mismatched: List<String>,
    )

    /**
     * Checks the stored overrides against the live config in the background and re-applies the
     * subscriptions that differ. [onDone] runs once the check and the re-applies it started have
     * finished (on the background or the main thread).
     */
    fun requestReapply(
        context: Context,
        reason: String,
        onDone: (() -> Unit)? = null,
    ) {
        val appContext = context.applicationContext
        val tracker = Tracker(onDone)
        executor.execute {
            try {
                reapplyNow(appContext, reason, tracker)
            } catch (e: Exception) {
                Log.w(TAG, "Re-apply check failed ($reason)", e)
            } catch (e: LinkageError) {
                Log.w(TAG, "Re-apply check is unavailable ($reason)", e)
            } finally {
                tracker.end()
            }
        }
    }

    private fun isBeingChanged(subId: Int): Boolean {
        val sinceWrite = lastWriteAt[subId]?.let { SystemClock.elapsedRealtime() - it }
        return ApplyResultTracker.isApplying(subId) || (sinceWrite != null && sinceWrite < RECENT_WRITE_MS)
    }

    private fun reapplyNow(
        context: Context,
        reason: String,
        tracker: Tracker,
    ) {
        if (!isReapplyEnabled(context)) return
        // overrideConfig does not exist before Android 10.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val subIds = storedSubIds(context)
        if (subIds.isEmpty()) return
        ensureExemptions()
        if (!isShizukuPermissionGranted()) {
            Log.i(TAG, "Shizuku is not available, not re-applying yet ($reason)")
            return
        }
        val active = CarrierModer(context).subscriptions.associateBy { it.subscriptionId }
        val candidates = mutableListOf<Candidate>()
        for (subId in subIds) {
            val info = active[subId]
            if (info == null) {
                Log.d(TAG, "subId $subId is not active, skipping ($reason)")
                continue
            }
            if (isBeingChanged(subId)) {
                Log.d(TAG, "subId $subId is being changed by the app, skipping ($reason)")
                continue
            }
            val stored = readStored(context, subId)
            if (stored.isNullOrEmpty()) continue

            val identity = identityOf(info)
            val recordedIdentity = readIdentity(context, subId)
            if (recordedIdentity == null) {
                writeAtomically(identityFile(context, subId), identity)
            } else if (recordedIdentity != identity) {
                Log.w(TAG, "subId $subId now belongs to another SIM ($recordedIdentity -> $identity), not re-applying")
                continue
            }

            val moder = SubscriptionModer(context, subId)
            val live = moder.configSnapshot() ?: continue

            @Suppress("DEPRECATION")
            val mismatched = OverrideSet.mismatchedKeys(stored) { live.get(it) }
            if (mismatched.isEmpty()) {
                Log.d(TAG, "Overrides of subId $subId are in place ($reason)")
                // The last re-apply (if any) stuck: later losses in this boot (phone process
                // restarts) get a fresh attempt budget.
                clearGuard(context, subId)
                continue
            }

            val bootCount = bootCount(context)
            val now = SystemClock.elapsedRealtime()
            val previous = readGuard(context, subId)
            if (!ReapplyGuard.mayReapply(previous, bootCount, now)) {
                Log.w(TAG, "Not re-applying subId $subId again yet; still differing: $mismatched")
                continue
            }
            writeGuard(context, subId, ReapplyGuard.next(previous, bootCount, now))
            val bundle = Bundle()
            stored.forEach { (key, value) -> putIntoBundle(bundle, key, value) }
            candidates.add(Candidate(subId, moder, bundle, generation(subId).get(), mismatched))
        }
        if (candidates.isEmpty()) return

        // Once for all subscriptions, so the broker can use the preferred path.
        waitForUserService()
        for (candidate in candidates) {
            tracker.begin()
            mainHandler.post { applyOnMain(context, candidate, reason, tracker) }
        }
    }

    private fun applyOnMain(
        context: Context,
        candidate: Candidate,
        reason: String,
        tracker: Tracker,
    ) {
        val subId = candidate.subId
        // The user may have changed this SIM while the check ran; their change wins, and the
        // check after it (next broadcast) sees the result.
        if (ApplyResultTracker.isApplying(subId) || generation(subId).get() != candidate.generation) {
            Log.i(TAG, "subId $subId changed while checking, not re-applying ($reason)")
            tracker.end()
            return
        }
        Log.i(TAG, "Re-applying ${candidate.bundle.size()} overrides of subId $subId ($reason); differing: ${candidate.mismatched}")
        try {
            candidate.moder.reapplyOverrides(candidate.bundle) { error ->
                if (error != null) {
                    Log.w(TAG, "Re-applying the overrides of subId $subId failed: $error")
                }
                revision.intValue++
                // Confirms the re-apply stuck (which resets the guard), even when no later
                // broadcast arrives.
                mainHandler.postDelayed({ requestReapply(context, "check after re-apply") }, VERIFY_DELAY_MS)
                tracker.end()
            }
            candidate.moder.restartIMSRegistration()
        } catch (e: Exception) {
            Log.w(TAG, "Re-applying the overrides of subId $subId failed", e)
            tracker.end()
        }
    }

    /** Gives the UserService a moment to connect, so the broker can use the preferred path. */
    private fun waitForUserService() {
        PrivilegedServiceClient.ensureBound()
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(USER_SERVICE_WAIT_MS)
        while (PrivilegedServiceClient.service == null && System.nanoTime() < deadline) {
            Thread.sleep(USER_SERVICE_POLL_MS)
        }
    }
}

/**
 * Starts a re-apply check after boot, an app update and every carrier config change. Disabled
 * (by [ConfigReapplier]) while there is nothing to re-apply, so other users' apps are not woken.
 */
class ConfigReapplyReceiver : BroadcastReceiver() {
    private companion object {
        // CARRIER_CONFIG_CHANGED is a foreground broadcast (10 s limit); stay well below it.
        const val MAX_HOLD_MS = 8_000L
    }

    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            CarrierConfigManager.ACTION_CARRIER_CONFIG_CHANGED,
            -> {
                // Held until the re-apply (not just the check) finished, so the process is not
                // cached and frozen halfway through a broker run.
                val pending = goAsync()
                val finished = AtomicBoolean(false)
                val finish = { if (finished.compareAndSet(false, true)) pending.finish() }
                Handler(Looper.getMainLooper()).postDelayed(finish, MAX_HOLD_MS)
                ConfigReapplier.requestReapply(context, intent.action ?: "broadcast", finish)
            }
        }
    }
}
