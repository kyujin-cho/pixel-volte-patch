package dev.bluehouse.enablevolte

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.telephony.CarrierConfigManager
import android.util.Log
import org.lsposed.hiddenapibypass.HiddenApiBypass
import rikka.shizuku.Shizuku
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

private const val REAPPLY_PREFS_NAME = "config_reapply"
private const val KEY_REAPPLY_ENABLED = "reapply_enabled"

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
    if (enabled) {
        ConfigReapplier.requestReapply(context, "setting enabled")
    }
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
 * The live-value comparison is the loop guard: our own re-apply triggers a carrier config change
 * broadcast, which then finds everything matching. [ReapplyGuard] bounds the case where a value
 * never matches. All work runs on one background thread, in submission order.
 */
object ConfigReapplier {
    private const val TAG = "ConfigReapplier"
    private const val OVERRIDES_DIR = "overrides"
    private const val KEY_GUARD_PREFIX = "guard_"
    private const val USER_SERVICE_WAIT_MS = 3_000L
    private const val USER_SERVICE_POLL_MS = 100L

    private val executor = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, TAG).apply { isDaemon = true } }
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var installed = false

    // Changes the user makes reach the platform one broker run at a time, so a config change
    // broadcast in between would see the later ones as "lost". Leave a subscription alone for
    // this long after the app wrote to it.
    private const val RECENT_WRITE_MS = 10_000L

    // Confined to the executor thread.
    private var exemptionsAdded = false

    private val lastWriteAt = ConcurrentHashMap<Int, Long>()

    /** Registers the Shizuku trigger. Call once from [android.app.Application.onCreate]. */
    fun install(context: Context) {
        if (installed) return
        installed = true
        val appContext = context.applicationContext
        // Sticky: also fires right away when the binder is already there (app start).
        Shizuku.addBinderReceivedListenerSticky { requestReapply(appContext, "Shizuku binder received") }
    }

    private fun overridesDir(context: Context) = File(context.filesDir, OVERRIDES_DIR)

    private fun overridesFile(
        context: Context,
        subId: Int,
    ) = File(overridesDir(context), "$subId.txt")

    private fun readStored(
        context: Context,
        subId: Int,
    ): Map<String, Any> {
        val file = overridesFile(context, subId)
        return try {
            if (file.exists()) OverrideSet.decode(file.readText()) else emptyMap()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read stored overrides of subId $subId", e)
            emptyMap()
        }
    }

    private fun storedSubIds(context: Context): List<Int> =
        overridesDir(context)
            .listFiles()
            ?.mapNotNull { it.name.removeSuffix(".txt").toIntOrNull() }
            .orEmpty()

    /**
     * Records an override the app is writing for [subId]: [values] are merged into the stored
     * set, or the stored set is dropped when [values] is null (all overrides cleared).
     */
    fun record(
        context: Context,
        subId: Int,
        values: Bundle?,
    ) {
        if (subId < 0) return
        lastWriteAt[subId] = SystemClock.elapsedRealtime()
        val appContext = context.applicationContext
        val changes = values?.let(::bundleToMap)
        executor.execute {
            try {
                val file = overridesFile(appContext, subId)
                if (changes == null) {
                    file.delete()
                    return@execute
                }
                val merged = OverrideSet.merge(readStored(appContext, subId), changes)
                file.parentFile?.mkdirs()
                val tmp = File(file.parentFile, "${file.name}.tmp")
                tmp.writeText(OverrideSet.encode(merged))
                if (!tmp.renameTo(file)) {
                    Log.w(TAG, "Failed to save overrides of subId $subId")
                    tmp.delete()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to record overrides of subId $subId", e)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun bundleToMap(bundle: Bundle): Map<String, Any?> =
        bundle
            .keySet()
            .filter { !it.startsWith("moder_") }
            .associateWith { bundle.get(it) }

    private fun bootCount(context: Context): Int =
        try {
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)
        } catch (_: Exception) {
            0
        }

    private fun readGuard(
        context: Context,
        subId: Int,
    ): ReapplyGuard.State? {
        val raw =
            context
                .getSharedPreferences(REAPPLY_PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_GUARD_PREFIX + subId, null) ?: return null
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
        context
            .getSharedPreferences(REAPPLY_PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_GUARD_PREFIX + subId, "${state.bootCount},${state.attempts},${state.lastAttemptAt}")
            .commit()
    }

    private fun clearGuard(
        context: Context,
        subId: Int,
    ) {
        val prefs = context.getSharedPreferences(REAPPLY_PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.contains(KEY_GUARD_PREFIX + subId)) {
            prefs.edit().remove(KEY_GUARD_PREFIX + subId).commit()
        }
    }

    /**
     * Checks the stored overrides against the live config in the background and re-applies the
     * subscriptions that differ. [onDone] runs on the background thread once the check finished
     * (the re-apply itself continues asynchronously through the broker).
     */
    fun requestReapply(
        context: Context,
        reason: String,
        onDone: (() -> Unit)? = null,
    ) {
        val appContext = context.applicationContext
        executor.execute {
            try {
                reapplyNow(appContext, reason)
            } catch (e: Exception) {
                Log.w(TAG, "Re-apply check failed ($reason)", e)
            } catch (e: LinkageError) {
                Log.w(TAG, "Re-apply check is unavailable ($reason)", e)
            } finally {
                onDone?.invoke()
            }
        }
    }

    private fun reapplyNow(
        context: Context,
        reason: String,
    ) {
        if (!isReapplyEnabled(context)) return
        // overrideConfig does not exist before Android 10.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val subIds = storedSubIds(context)
        if (subIds.isEmpty()) return
        // This can run without HomeActivity ever starting (boot, broadcast), so the hidden
        // telephony APIs need their exemptions here too (once: only this thread sets them).
        if (!exemptionsAdded) {
            HiddenApiBypass.addHiddenApiExemptions("L")
            HiddenApiBypass.addHiddenApiExemptions("I")
            exemptionsAdded = true
        }
        if (!isShizukuPermissionGranted()) {
            Log.i(TAG, "Shizuku is not available, not re-applying yet ($reason)")
            return
        }
        val active = CarrierModer(context).subscriptions.map { it.subscriptionId }.toSet()
        for (subId in subIds) {
            if (subId !in active) {
                Log.d(TAG, "subId $subId is not active, skipping ($reason)")
                continue
            }
            val sinceWrite = lastWriteAt[subId]?.let { SystemClock.elapsedRealtime() - it }
            if (ApplyResultTracker.isApplying(subId) || (sinceWrite != null && sinceWrite < RECENT_WRITE_MS)) {
                Log.d(TAG, "subId $subId is being changed by the app, skipping ($reason)")
                continue
            }
            val stored = readStored(context, subId)
            if (stored.isEmpty()) continue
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
            val now = System.currentTimeMillis()
            val previous = readGuard(context, subId)
            if (!ReapplyGuard.mayReapply(previous, bootCount, now)) {
                Log.w(TAG, "Not re-applying subId $subId again yet; still differing: $mismatched")
                continue
            }
            writeGuard(context, subId, ReapplyGuard.next(previous, bootCount, now))
            Log.i(TAG, "Re-applying ${stored.size} overrides of subId $subId ($reason); differing: $mismatched")
            waitForUserService()
            val bundle = Bundle()
            stored.forEach { (key, value) -> putIntoBundle(bundle, key, value) }
            mainHandler.post {
                moder.reapplyOverrides(bundle)
                moder.restartIMSRegistration()
            }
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

/** Starts a re-apply check after boot, an app update and every carrier config change. */
class ConfigReapplyReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            CarrierConfigManager.ACTION_CARRIER_CONFIG_CHANGED,
            -> {
                val pending = goAsync()
                ConfigReapplier.requestReapply(context, intent.action ?: "broadcast") { pending.finish() }
            }
        }
    }
}
