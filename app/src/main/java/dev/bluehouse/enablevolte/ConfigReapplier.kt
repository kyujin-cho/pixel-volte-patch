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
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.Settings
import android.telephony.CarrierConfigManager
import android.telephony.SubscriptionInfo
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.compose.runtime.mutableIntStateOf
import dev.bluehouse.enablevolte.diagnostics.DiagnosticsProtocol
import org.lsposed.hiddenapibypass.HiddenApiBypass
import rikka.shizuku.Shizuku
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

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
    const val SERVICE_REASON = "restore service"
    private const val OVERRIDES_DIR = "overrides"
    private const val KEY_GUARD_PREFIX = "guard_"
    private const val USER_SERVICE_WAIT_MS = 14_000L
    private const val USER_SERVICE_POLL_MS = 100L

    // Changes the user makes reach the platform one broker run at a time, so a config change
    // broadcast in between would see the later ones as "lost". Leave a subscription alone for
    // this long after the app wrote to it.
    private const val RECENT_WRITE_MS = 10_000L

    // overrideConfig returns before the phone process has merged the override (it does that on
    // its own handler), so the check after a re-apply waits a little.
    private const val VERIFY_DELAY_MS = 2_000L

    // A stored SIM that is not active is only waited for this long after boot (it may be removed).
    private const val SIM_WAIT_AFTER_BOOT_MS = 5 * 60_000L

    private val executor = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, TAG).apply { isDaemon = true } }
    private val mainHandler = Handler(Looper.getMainLooper())

    /** Bumped on the main thread after each background re-apply, so open pages can reload. */
    val revision = mutableIntStateOf(0)

    @Volatile
    private var installed = false

    /** Result of the latest finished check; read by [ReapplyService]. */
    @Volatile
    var lastState = ReapplyState.WAITING
        private set

    // Confined to the executor thread: read the overrides that are live but not stored yet.
    private var importRequested = false

    // Confined to the executor thread.
    private var exemptionsAdded = false

    private val lastWriteAt = ConcurrentHashMap<Int, Long>()
    private val writeGenerations = ConcurrentHashMap<Int, AtomicLong>()

    private val nextToken = AtomicLong()

    private val retryPending = AtomicBoolean(false)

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

    /** The user opened the app: restore anything missing right away, whatever happened before. */
    fun onAppOpened(context: Context) {
        val appContext = context.applicationContext
        executor.execute {
            guardPrefs(appContext).edit().clear().commit()
            importRequested = true
        }
        requestReapply(appContext, "app opened")
    }

    /** After boot or an app update. */
    fun onRestoreNeeded(context: Context) {
        val appContext = context.applicationContext
        executor.execute {
            if (isReapplyEnabled(appContext) && storedSubIds(appContext).isNotEmpty()) {
                mainHandler.post { ReapplyService.start(appContext) }
            }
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
                if (isLive(appContext, undo)) {
                    ReapplyLog.add(appContext, "SIM ${undo.subId}: change reported \"$error\" but is active, keeping it")
                    return@execute
                }
                ReapplyLog.add(appContext, "SIM ${undo.subId}: change failed, not remembered: $error")
                revert(appContext, undo)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to take a failed change of subId ${undo.subId} out of the store", e)
            }
            updateReceiverState(appContext)
        }
    }

    /** Whether the change is in effect although its run reported an error (e.g. a lost result). */
    private fun isLive(
        context: Context,
        undo: Undo,
    ): Boolean {
        val wanted = undo.changes?.mapNotNull { (key, value) -> value?.let { key to it } }?.toMap() ?: return false
        return try {
            val live = SubscriptionModer(context, undo.subId).configSnapshot() ?: return false

            @Suppress("DEPRECATION")
            OverrideSet.mismatchedKeys(wanted) { live.get(it) }.isEmpty()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to check a failed change", e)
            false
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
                lastState = reapplyNow(appContext, reason, tracker)
            } catch (e: Exception) {
                lastState = ReapplyState.WAITING
                ReapplyLog.add(appContext, "Check failed: ${e.javaClass.simpleName}: ${e.message}")
                Log.w(TAG, "Re-apply check failed ($reason)", e)
            } catch (e: LinkageError) {
                lastState = ReapplyState.GAVE_UP
                ReapplyLog.add(appContext, "Check unavailable: $e")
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
    ): ReapplyState {
        if (!isReapplyEnabled(context)) return ReapplyState.NOTHING_TO_DO
        // overrideConfig does not exist before Android 10.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return ReapplyState.NOTHING_TO_DO
        if (storedSubIds(context).isEmpty() && !importRequested) return ReapplyState.NOTHING_TO_DO
        ensureExemptions()
        if (!isShizukuPermissionGranted()) {
            ReapplyLog.add(context, "Waiting for Shizuku ($reason)")
            return ReapplyState.WAITING
        }
        val active = CarrierModer(context).subscriptions.associateBy { it.subscriptionId }
        if (importRequested && active.isNotEmpty()) {
            importRequested = false
            importLiveOverrides(context, active.values)
        }
        val subIds = storedSubIds(context)
        if (subIds.isEmpty()) return ReapplyState.NOTHING_TO_DO
        val candidates = mutableListOf<Candidate>()
        var inPlace = 0
        var waiting = false
        var gaveUp = false
        for (subId in subIds) {
            val info = active[subId]
            if (info == null) {
                if (SystemClock.elapsedRealtime() < SIM_WAIT_AFTER_BOOT_MS) {
                    waiting = true
                    ReapplyLog.add(context, "SIM $subId: not ready yet ($reason)")
                }
                continue
            }
            if (isBeingChanged(subId)) {
                Log.d(TAG, "subId $subId is being changed by the app, skipping ($reason)")
                waiting = true
                continue
            }
            val stored = readStored(context, subId)
            if (stored.isNullOrEmpty()) continue

            val identity = identityOf(info)
            val recordedIdentity = readIdentity(context, subId)
            if (recordedIdentity == null) {
                writeAtomically(identityFile(context, subId), identity)
            } else if (!SimIdentity.mayApply(recordedIdentity, identity)) {
                ReapplyLog.add(context, "SIM $subId: network changed ($recordedIdentity -> $identity), not restoring")
                continue
            }

            val moder = SubscriptionModer(context, subId)
            val live = moder.configSnapshot()
            if (live == null || live.isEmpty) {
                waiting = true
                ReapplyLog.add(context, "SIM $subId: carrier config not readable yet ($reason)")
                continue
            }

            @Suppress("DEPRECATION")
            val mismatched = OverrideSet.mismatchedKeys(stored) { live.get(it) }
            if (mismatched.isEmpty()) {
                inPlace++
                ReapplyLog.add(context, "SIM $subId: all ${stored.size} settings in place")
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
                if (previous != null && previous.attempts >= ReapplyGuard.MAX_ATTEMPTS_PER_BOOT) {
                    gaveUp = true
                    ReapplyLog.add(context, "SIM $subId: gave up, still differing: $mismatched")
                } else {
                    waiting = true
                }
                // A re-apply early in the boot can fail while the phone process is still starting,
                // and no later broadcast is guaranteed: come back once the guard allows it.
                ReapplyGuard.retryDelayMs(previous, bootCount, now)?.let { scheduleRetry(context, it) }
                continue
            }
            writeGuard(context, subId, ReapplyGuard.next(previous, bootCount, now))
            val bundle = Bundle()
            stored.forEach { (key, value) -> putIntoBundle(bundle, key, value) }
            candidates.add(Candidate(subId, moder, bundle, generation(subId).get(), mismatched))
        }
        if (candidates.isEmpty()) {
            return when {
                waiting -> ReapplyState.WAITING
                gaveUp -> ReapplyState.GAVE_UP
                inPlace > 0 -> ReapplyState.IN_PLACE
                else -> ReapplyState.NOTHING_TO_DO
            }
        }
        if (reason != SERVICE_REASON) mainHandler.post { ReapplyService.start(context) }

        // Once for all subscriptions, so the broker can use the preferred path.
        waitForUserService()
        for (candidate in candidates) {
            tracker.begin()
            mainHandler.post { applyOnMain(context, candidate, reason, tracker) }
        }
        return ReapplyState.WAITING
    }

    /**
     * Adds overrides that are live but not stored, e.g. made with a version that did not record
     * them. Values already stored are never touched.
     */
    private fun importLiveOverrides(
        context: Context,
        active: Collection<SubscriptionInfo>,
    ) {
        try {
            waitForUserService()
            val service = PrivilegedServiceClient.service
            if (service == null) {
                ReapplyLog.add(context, "Could not look for unrecorded settings: helper not connected")
                return
            }
            val keysByPhone = OverrideDump.overriddenKeys(dumpCarrierConfig(service))
            for (info in active) {
                val subId = info.subscriptionId
                val keys = keysByPhone[info.simSlotIndex].orEmpty()
                if (keys.isEmpty() || isBeingChanged(subId)) continue
                val stored = readStored(context, subId).orEmpty()
                val live = SubscriptionModer(context, subId).configSnapshot() ?: continue

                @Suppress("DEPRECATION")
                val missing = keys.filter { it !in stored }.associateWith { live.get(it) }
                val merged = OverrideSet.merge(stored, missing)
                if (merged.size == stored.size) continue
                saveStored(context, subId, merged)
                recordIdentityIfMissing(context, subId)
                ReapplyLog.add(context, "SIM $subId: remembered ${merged.size - stored.size} settings that were active but not recorded")
            }
            updateReceiverState(context)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to import live overrides", e)
            ReapplyLog.add(context, "Could not look for unrecorded settings: $e")
        }
    }

    private fun dumpCarrierConfig(service: IPrivilegedService): String {
        val (readEnd, writeEnd) = ParcelFileDescriptor.createPipe()
        var text = ""
        val reader =
            thread(name = "CarrierConfigDump", isDaemon = true) {
                try {
                    text = ParcelFileDescriptor.AutoCloseInputStream(readEnd).use { it.readBytes().toString(Charsets.UTF_8) }
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to read the carrier config dump", e)
                }
            }
        try {
            service.collectDiagnostics(DiagnosticsProtocol.SOURCE_CARRIER_CONFIG, writeEnd)
        } finally {
            writeEnd.close()
        }
        reader.join()
        return text
    }

    private fun scheduleRetry(
        context: Context,
        delayMs: Long,
    ) {
        // One pending retry is enough: it checks every subscription.
        if (!retryPending.compareAndSet(false, true)) return
        mainHandler.postDelayed({
            retryPending.set(false)
            requestReapply(context, "retry")
        }, delayMs)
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
        ReapplyLog.add(context, "SIM $subId: restoring ${candidate.bundle.size()} settings ($reason); missing: ${candidate.mismatched}")
        Log.i(TAG, "Re-applying ${candidate.bundle.size()} overrides of subId $subId ($reason); differing: ${candidate.mismatched}")
        try {
            candidate.moder.reapplyOverrides(candidate.bundle) { error ->
                if (error != null) {
                    ReapplyLog.add(context, "SIM $subId: restoring failed: $error")
                }
                revision.intValue++
                // Confirms the re-apply stuck (which resets the guard), even when no later
                // broadcast arrives.
                mainHandler.postDelayed({
                    requestReapply(context, "check after re-apply") {
                        // Only now has the phone process merged the values: refresh open pages again.
                        mainHandler.post { revision.intValue++ }
                    }
                }, VERIFY_DELAY_MS)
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
            // Asks again when an earlier request got lost.
            PrivilegedServiceClient.ensureBound()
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
                if (intent.action != CarrierConfigManager.ACTION_CARRIER_CONFIG_CHANGED) {
                    ReapplyLog.add(context, "Received ${intent.action?.substringAfterLast('.')}")
                    // Android 15+ refuses a short service started from BOOT_COMPLETED. There the
                    // service starts once Shizuku is up and something has to be restored.
                    val afterBoot = intent.action == Intent.ACTION_BOOT_COMPLETED
                    if (!afterBoot || Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                        ConfigReapplier.onRestoreNeeded(context)
                    }
                }
                val pending = goAsync()
                val finished = AtomicBoolean(false)
                val finish = { if (finished.compareAndSet(false, true)) pending.finish() }
                Handler(Looper.getMainLooper()).postDelayed(finish, MAX_HOLD_MS)
                ConfigReapplier.requestReapply(context, intent.action ?: "broadcast", finish)
            }
        }
    }
}
