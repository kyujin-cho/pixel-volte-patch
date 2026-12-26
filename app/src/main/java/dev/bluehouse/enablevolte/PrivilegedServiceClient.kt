package dev.bluehouse.enablevolte

import android.content.ComponentName
import android.content.ServiceConnection
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import rikka.shizuku.Shizuku

/**
 * Keeps the Shizuku UserService ([PrivilegedService]) bound for as long as the app process lives.
 *
 * The service is not a daemon, so Shizuku stops it when the app process dies. While the app is
 * alive the binding is never released, which keeps the shell-owned UiAutomationConnection of a
 * running broker instrumentation alive until the instrumentation finishes.
 *
 * Binding is asynchronous and callers run on the main thread, so [service] is only non-null once
 * the connection has been established; callers must fall back when it is still null.
 */
object PrivilegedServiceClient {
    private const val TAG = "PrivilegedServiceClient"

    /**
     * Version of the [IPrivilegedService] contract. Bump it whenever the AIDL changes: it is part
     * of the UserService version, and Shizuku replaces a running UserService whose version
     * differs, so a stale service from an older build (same versionCode) is not kept bound.
     */
    private const val INTERFACE_VERSION = 2

    @Volatile
    var service: IPrivilegedService? = null
        private set

    // A request made while the system is still booting can be lost without any callback, so it
    // only counts for this long; after that the next ensureBound() asks again.
    private const val BIND_RETRY_MS = 10_000L

    @Volatile
    private var bindRequestedAt = 0L

    private val bindRequested: Boolean
        get() = bindRequestedAt != 0L && SystemClock.elapsedRealtime() - bindRequestedAt < BIND_RETRY_MS

    private val userServiceArgs by lazy {
        Shizuku
            .UserServiceArgs(ComponentName(BuildConfig.APPLICATION_ID, PrivilegedService::class.java.name))
            .daemon(false)
            .processNameSuffix("privileged")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE * 100 + INTERFACE_VERSION)
    }

    private val connection =
        object : ServiceConnection {
            override fun onServiceConnected(
                name: ComponentName?,
                binder: IBinder?,
            ) {
                if (binder == null || !binder.pingBinder()) {
                    Log.w(TAG, "Received a dead UserService binder")
                    bindRequestedAt = 0L
                    return
                }
                try {
                    binder.linkToDeath({
                        Log.w(TAG, "UserService died")
                        service = null
                        bindRequestedAt = 0L
                    }, 0)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to link to UserService death", e)
                }
                service = IPrivilegedService.Stub.asInterface(binder)
                Log.i(TAG, "UserService connected")
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                Log.w(TAG, "UserService disconnected")
                service = null
                bindRequestedAt = 0L
            }
        }

    /**
     * Requests the UserService binding if it is not bound or being bound yet. Cheap and idempotent;
     * does nothing when Shizuku is unavailable or the permission is not granted.
     */
    fun ensureBound() {
        if (service != null || bindRequested) return
        if (!isShizukuPermissionGranted()) return
        synchronized(this) {
            if (service != null || bindRequested) return
            try {
                Shizuku.bindUserService(userServiceArgs, connection)
                bindRequestedAt = SystemClock.elapsedRealtime()
            } catch (e: Exception) {
                Log.w(TAG, "Failed to bind the Shizuku UserService", e)
            }
        }
    }
}
