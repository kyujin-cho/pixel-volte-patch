package dev.bluehouse.enablevolte

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log

/**
 * Keeps the process running (and out of the cached-app freezer) while the overrides are restored.
 *
 * After a boot, Shizuku, the SIM and the phone process become ready in any order, and a process
 * that only handled a broadcast is frozen about ten seconds later. This service checks every few
 * seconds until the overrides have stayed in place for a while, bounded by [MAX_RUN_MS], which is
 * below the three minutes Android allows a short service.
 */
class ReapplyService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private var startedAt = 0L
    private var inPlaceSince = 0L
    private var latestStartId = 0
    private val check = Runnable { runCheck() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        latestStartId = startId
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE)
            } else {
                startForeground(NOTIFICATION_ID, notification())
            }
        } catch (e: Exception) {
            ReapplyLog.add(this, "Restore service could not run: ${e.javaClass.simpleName}")
            finish()
            return START_NOT_STICKY
        }
        if (startedAt == 0L) {
            startedAt = SystemClock.elapsedRealtime()
            ReapplyLog.add(this, "Restore service started")
            handler.post(check)
        }
        return START_NOT_STICKY
    }

    private fun runCheck() {
        ConfigReapplier.requestReapply(this, ConfigReapplier.SERVICE_REASON) { handler.post { onChecked() } }
    }

    private fun onChecked() {
        if (startedAt == 0L) return
        val now = SystemClock.elapsedRealtime()
        val state = ConfigReapplier.lastState
        if (state != ReapplyState.IN_PLACE) {
            inPlaceSince = 0L
        } else if (inPlaceSince == 0L) {
            inPlaceSince = now
        }
        val settled = inPlaceSince != 0L && now - inPlaceSince >= SETTLED_MS
        if (settled || state == ReapplyState.NOTHING_TO_DO || state == ReapplyState.GAVE_UP || now - startedAt >= MAX_RUN_MS) {
            ReapplyLog.add(this, "Restore service finished: $state")
            finish()
            return
        }
        handler.removeCallbacks(check)
        handler.postDelayed(check, INTERVAL_MS)
    }

    override fun onTimeout(startId: Int) {
        ReapplyLog.add(this, "Restore service reached Android's time limit")
        finish()
    }

    /** Stops unless another start is already on its way, which then begins a fresh run. */
    private fun finish() {
        handler.removeCallbacks(check)
        startedAt = 0L
        inPlaceSince = 0L
        stopSelf(latestStartId)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun notification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.reapply_channel), NotificationManager.IMPORTANCE_LOW),
        )
        return Notification
            .Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(getString(R.string.reapply_running))
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val TAG = "ReapplyService"
        private const val CHANNEL_ID = "reapply"
        private const val NOTIFICATION_ID = 1
        private const val INTERVAL_MS = 5_000L
        private const val SETTLED_MS = 45_000L
        private const val MAX_RUN_MS = 150_000L

        /** Starts the service if Android allows it right now (it does after boot and while the app is open). */
        fun start(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
            try {
                context.startForegroundService(Intent(context, ReapplyService::class.java))
            } catch (e: Exception) {
                Log.w(TAG, "Not allowed to start the restore service now", e)
                ReapplyLog.add(context, "Restore service not allowed now: ${e.javaClass.simpleName}")
            }
        }
    }
}
