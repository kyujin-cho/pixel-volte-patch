package dev.bluehouse.enablevolte

import android.content.Context
import android.content.res.Resources
import android.os.Build
import android.os.Build.VERSION_CODES
import android.os.Bundle
import android.os.Handler
import android.os.IInterface
import android.os.Looper
import android.os.PersistableBundle
import android.os.ServiceManager
import android.telephony.CarrierConfigManager
import android.telephony.SubscriptionInfo
import android.telephony.TelephonyFrameworkInitializer
import android.util.Log
import android.widget.Toast
import androidx.annotation.RequiresApi
import com.android.internal.telephony.ICarrierConfigLoader
import com.android.internal.telephony.IPhoneSubInfo
import com.android.internal.telephony.ISub
import com.android.internal.telephony.ITelephony
import rikka.shizuku.ShizukuBinderWrapper
import java.lang.reflect.InvocationTargetException
import java.time.LocalDate
import java.time.format.DateTimeParseException
import java.util.concurrent.ConcurrentHashMap

object InterfaceCache {
    // Read and written from the main thread, coroutine dispatchers and background threads.
    val cache = ConcurrentHashMap<String, IInterface>()
}

private const val PREFS_NAME = "settings"
private const val KEY_CONFIG_PERSISTENT = "config_persistent"
private const val KEY_UPDATE_CHANNEL = "update_channel"

val securityPatchDate: LocalDate?
    get() =
        try {
            LocalDate.parse(Build.VERSION.SECURITY_PATCH)
        } catch (_: DateTimeParseException) {
            null
        }

// persistent=true crashes on Android 16 (or later) with the 2025-12 security patch or later
private val defaultConfigPersistent: Boolean
    get() {
        val patchDate = securityPatchDate ?: return true
        return !(Build.VERSION.SDK_INT >= 36 && !patchDate.isBefore(LocalDate.of(2025, 12, 1)))
    }

// The broker relies on INSTR_FLAG_NO_RESTART (API 31+); before that, startInstrumentation force-stops the app.
private val canUseBroker: Boolean
    get() = Build.VERSION.SDK_INT >= VERSION_CODES.S

// Security patches from 2025-10 reject the direct ICarrierConfigLoader.overrideConfig call from shell.
private val isBrokerPrimaryPath: Boolean
    get() {
        val patchDate = securityPatchDate ?: return false
        return canUseBroker && !patchDate.isBefore(LocalDate.of(2025, 10, 1))
    }

private const val SHELL_PACKAGE = "com.android.shell"

// SubscriptionManager.VOIMS_OPT_IN_STATUS / ENHANCED_4G_MODE_ENABLED and
// ProvisioningManager.KEY_VOIMS_OPT_IN_STATUS (hidden).
private const val COLUMN_VOIMS_OPT_IN = "voims_opt_in_status"
private const val COLUMN_ENHANCED_4G_MODE = "volte_vt_enabled"
private const val KEY_VOIMS_OPT_IN = 68

const val BROKER_ARG_CLEAR = "moder_clear"
const val BROKER_ARG_SUB_ID = "moder_subId"
const val BROKER_ARG_PERSISTENT = "moder_persistent"
const val BROKER_ARG_UI_AUTOMATION = "moder_ui_automation"
const val BROKER_RESULT_ERROR = "moder_error"

// Debug builds only: makes the broker throw an uncaught exception (`am instrument -e moder_debug_crash true`).
const val BROKER_ARG_DEBUG_CRASH = "moder_debug_crash"

fun isConfigPersistent(context: Context): Boolean =
    context
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        .getBoolean(KEY_CONFIG_PERSISTENT, defaultConfigPersistent)

fun setConfigPersistent(
    context: Context,
    persistent: Boolean,
) {
    context
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        .edit()
        .putBoolean(KEY_CONFIG_PERSISTENT, persistent)
        .apply()
}

/** The update channel the user chose, or the default for this build until they do. */
fun getUpdateChannel(context: Context): UpdateChannel =
    resolveUpdateChannel(
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_UPDATE_CHANNEL, null),
        BuildConfig.VERSION_NAME,
    )

fun setUpdateChannel(
    context: Context,
    channel: UpdateChannel,
) {
    context
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        .edit()
        .putString(KEY_UPDATE_CHANNEL, channel.prefValue)
        .apply()
}

open class Moder {
    @Suppress("ktlint:standard:property-naming")
    val KEY_IMS_USER_AGENT = "ims.ims_user_agent_string"

    protected inline fun <reified T : IInterface> loadCachedInterface(interfaceLoader: () -> T): T {
        InterfaceCache.cache[T::class.java.name]?.let {
            // A cached proxy dies with its service process (e.g. com.android.phone restarting);
            // look the service up again instead of calling into the dead one.
            if (it.asBinder().isBinderAlive) {
                return it as T
            }
            InterfaceCache.cache.remove(T::class.java.name)
        }
        run {
            val i = interfaceLoader()
            InterfaceCache.cache[T::class.java.name] = i
            return i
        }
    }

    // IllegalStateException is what callers already treat as "not available right now" (it is
    // also what Shizuku throws without a binder), e.g. while com.android.phone is restarting.
    protected fun serviceUnavailable(name: String) = IllegalStateException("System service $name is not available")

    protected val carrierConfigLoader: ICarrierConfigLoader
        get() =
            ICarrierConfigLoader.Stub.asInterface(
                ShizukuBinderWrapper(
                    try {
                        TelephonyFrameworkInitializer
                            .getTelephonyServiceManager()
                            .carrierConfigServiceRegisterer
                            .get()
                    } catch (_: NoClassDefFoundError) {
                        ServiceManager.getService(Context.CARRIER_CONFIG_SERVICE)
                    } ?: throw serviceUnavailable(Context.CARRIER_CONFIG_SERVICE),
                ),
            )

    protected val telephony: ITelephony
        get() =
            ITelephony.Stub.asInterface(
                ShizukuBinderWrapper(
                    try {
                        TelephonyFrameworkInitializer
                            .getTelephonyServiceManager()
                            .telephonyServiceRegisterer
                            .get()
                    } catch (_: NoClassDefFoundError) {
                        ServiceManager.getService(Context.TELEPHONY_SERVICE)
                    } ?: throw serviceUnavailable(Context.TELEPHONY_SERVICE),
                ),
            )

    protected val phoneSubInfo: IPhoneSubInfo?
        get() =
            try {
                TelephonyFrameworkInitializer
                    .getTelephonyServiceManager()
                    .phoneSubServiceRegisterer
                    .get()
            } catch (_: NoClassDefFoundError) {
                ServiceManager.getService("iphonesubinfo")
            }?.let { IPhoneSubInfo.Stub.asInterface(ShizukuBinderWrapper(it)) }

    protected val sub: ISub
        get() =
            ISub.Stub.asInterface(
                ShizukuBinderWrapper(
                    try {
                        TelephonyFrameworkInitializer
                            .getTelephonyServiceManager()
                            .subscriptionServiceRegisterer
                            .get()
                    } catch (_: NoClassDefFoundError) {
                        ServiceManager.getService("isub")
                    } ?: throw serviceUnavailable("isub"),
                ),
            )
}

class CarrierModer(
    private val context: Context,
) : Moder() {
    fun getActiveSubscriptionInfoForSimSlotIndex(index: Int): SubscriptionInfo? {
        val sub = this.loadCachedInterface { sub }
        return try {
            sub.getActiveSubscriptionInfoForSimSlotIndex(index, null, null)
        } catch (_: NoSuchMethodError) {
            val getActiveSubscriptionInfoForSimSlotIndexMethod =
                sub.javaClass.getMethod(
                    "getActiveSubscriptionInfoForSimSlotIndex",
                    Int::class.javaPrimitiveType,
                    String::class.java,
                )
            (getActiveSubscriptionInfoForSimSlotIndexMethod.invoke(sub, index, null) as? SubscriptionInfo)
        }
    }

    val subscriptions: List<SubscriptionInfo>
        get() {
            val sub = this.loadCachedInterface { sub }
            return try {
                sub.getActiveSubscriptionInfoList(null, null, true) ?: emptyList()
            } catch (_: NoSuchMethodError) {
                null
            } ?: try {
                val getActiveSubscriptionInfoListMethod =
                    sub.javaClass.getMethod(
                        "getActiveSubscriptionInfoList",
                        String::class.java,
                        String::class.java,
                    )
                (getActiveSubscriptionInfoListMethod.invoke(sub, null, null) as? List<SubscriptionInfo>) ?: emptyList()
            } catch (_: NoSuchMethodException) {
                val getActiveSubscriptionInfoListMethod =
                    sub.javaClass.getMethod(
                        "getActiveSubscriptionInfoList",
                        String::class.java,
                    )
                (getActiveSubscriptionInfoListMethod.invoke(sub, null) as? List<SubscriptionInfo>) ?: emptyList()
            }
        }

    val defaultSubId: Int
        get() {
            val sub = this.loadCachedInterface { sub }
            return sub.defaultSubId
        }

    val deviceSupportsIMS: Boolean
        get() {
            val res = Resources.getSystem()
            val volteConfigId = res.getIdentifier("config_device_volte_available", "bool", "android")
            return res.getBoolean(volteConfigId)
        }
}

class SubscriptionModer(
    private val context: Context,
    val subscriptionId: Int,
) : Moder() {
    @Suppress("ktlint:standard:property-naming")
    private val TAG = "SubscriptionModer"

    init {
        // Bind the UserService ahead of the first toggle when the broker is the primary path:
        // binding is asynchronous and toggles run on the main thread, so they cannot wait for it.
        if (isBrokerPrimaryPath) {
            PrivilegedServiceClient.ensureBound()
        }
    }

    private fun overrideConfigDirectly(
        bundle: Bundle?,
        configPersistent: Boolean,
    ) {
        val iCclInstance = this.loadCachedInterface { carrierConfigLoader }
        val args = bundle?.let(::toPersistableBundle)

        try {
            iCclInstance.overrideConfig(subscriptionId, args, configPersistent)
        } catch (_: NoSuchMethodError) {
            // SDK 29 only has the two-arg overload, which never persists (SDK 30+ has the three-arg one).
            val overrideConfigMethod =
                iCclInstance.javaClass.getMethod(
                    "overrideConfig",
                    Int::class.javaPrimitiveType,
                    PersistableBundle::class.java,
                )
            try {
                overrideConfigMethod.invoke(iCclInstance, subscriptionId, args)
            } catch (e: InvocationTargetException) {
                // Unwrap so callers see the real failure (e.g. SecurityException) instead of the reflection wrapper.
                throw e.cause ?: e
            }
        }
    }

    private fun overrideConfigUsingBroker(
        bundle: Bundle?,
        configPersistent: Boolean,
        quiet: Boolean,
        onFinished: (String?) -> Unit,
    ) {
        val arg =
            bundle ?: run {
                val empty = Bundle()
                empty.putBoolean(BROKER_ARG_CLEAR, true)
                empty
            }
        arg.putInt(BROKER_ARG_SUB_ID, subscriptionId)
        arg.putBoolean(BROKER_ARG_PERSISTENT, configPersistent)

        BrokerRunner.enqueue(context, subscriptionId, arg, quiet, onFinished)
    }

    /** Records the outcome of a change that did not go through the broker. */
    private fun recordDirectResult(
        failure: Throwable?,
        onFinished: (String?) -> Unit,
    ) {
        val error = failure?.let { it.message ?: it.javaClass.simpleName }
        ApplyResultTracker.onApplyStarted(subscriptionId)
        ApplyResultTracker.onApplyFinished(context, subscriptionId, error)
        onFinished(error)
    }

    private fun reportOverrideFailure(failure: Throwable) {
        Log.e(TAG, "Failed to override carrier config", failure)
        val message = context.getString(R.string.config_apply_failed, failure.message ?: failure.javaClass.simpleName)
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        }
    }

    private fun overrideConfig(bundle: Bundle?) {
        // Remember the change, so ConfigReapplier can apply it again once the system forgets it;
        // a change that fails is taken back out of the store.
        val token = ConfigReapplier.record(context, subscriptionId, bundle)
        this.applyOverride(bundle, quiet = false) { error -> ConfigReapplier.onRecordedApplyFinished(context, token, error) }
    }

    /**
     * Applies the overrides ConfigReapplier stored, without recording them again and without a
     * Toast on failure. [onFinished] gets the error (null on success).
     */
    fun reapplyOverrides(
        bundle: Bundle,
        onFinished: (String?) -> Unit,
    ) {
        this.applyOverride(bundle, quiet = true, onFinished)
    }

    private fun applyOverride(
        bundle: Bundle?,
        quiet: Boolean,
        onFinished: (String?) -> Unit,
    ) {
        if (Build.VERSION.SDK_INT < VERSION_CODES.Q) {
            // ICarrierConfigLoader has no overrideConfig before Android 10.
            val failure = UnsupportedOperationException("overrideConfig is not available before Android 10")
            if (!quiet) reportOverrideFailure(failure)
            recordDirectResult(failure, onFinished)
            return
        }
        val configPersistent = isConfigPersistent(context)
        if (!isBrokerPrimaryPath) {
            val failure: Throwable =
                try {
                    this.overrideConfigDirectly(bundle, configPersistent)
                    recordDirectResult(null, onFinished)
                    return
                } catch (e: SecurityException) {
                    e
                } catch (e: NoSuchMethodError) {
                    e
                } catch (e: NoSuchMethodException) {
                    e
                }
            if (!canUseBroker) {
                if (quiet) Log.e(TAG, "Failed to override carrier config", failure) else reportOverrideFailure(failure)
                recordDirectResult(failure, onFinished)
                return
            }
            Log.w(TAG, "Direct overrideConfig failed, falling back to the broker", failure)
        }
        this.overrideConfigUsingBroker(bundle, configPersistent, quiet, onFinished)
    }

    private fun publishBundle(fn: (Bundle) -> Unit) {
        val overrideBundle = Bundle()
        fn(overrideBundle)
        this.overrideConfig(overrideBundle)
    }

    fun updateCarrierConfig(
        key: String,
        value: Boolean,
    ) {
        Log.d(TAG, "Setting $key to $value")
        if (!value && key == CarrierConfigManager.KEY_CARRIER_VOLTE_AVAILABLE_BOOL) dropPersistentVoLte()
        publishBundle { it.putBoolean(key, value) }
    }

    fun updateCarrierConfig(
        key: String,
        value: String,
    ) {
        Log.d(TAG, "Setting $key to $value")
        publishBundle { it.putString(key, value) }
    }

    fun updateCarrierConfig(
        key: String,
        value: Int,
    ) {
        Log.d(TAG, "Setting $key to $value")
        publishBundle { it.putInt(key, value) }
    }

    fun updateCarrierConfig(
        key: String,
        value: Long,
    ) {
        Log.d(TAG, "Setting $key to $value")
        publishBundle { it.putLong(key, value) }
    }

    fun updateCarrierConfig(
        key: String,
        value: IntArray,
    ) {
        Log.d(TAG, "Setting $key to $value")
        publishBundle { it.putIntArray(key, value) }
    }

    fun updateCarrierConfig(
        key: String,
        value: BooleanArray,
    ) {
        Log.d(TAG, "Setting $key to $value")
        publishBundle { it.putBooleanArray(key, value) }
    }

    fun updateCarrierConfig(
        key: String,
        value: Array<String>,
    ) {
        Log.d(TAG, "Setting $key to $value")
        publishBundle { it.putStringArray(key, value) }
    }

    fun updateCarrierConfig(
        key: String,
        value: LongArray,
    ) {
        Log.d(TAG, "Setting $key to $value")
        publishBundle { it.putLongArray(key, value) }
    }

    private val volteOptInStore =
        object : VolteOptInStore {
            private val prefs get() = context.getSharedPreferences("volte_opt_in", Context.MODE_PRIVATE)

            override var backup: VolteOptInBackup?
                get() = VolteOptInBackup.decode(prefs.getString("backup_$subscriptionId", null))
                set(value) {
                    prefs.edit().putString("backup_$subscriptionId", value?.encode()).commit()
                }

            private fun read(column: String): Int =
                loadCachedInterface { sub }
                    .getSubscriptionProperty(subscriptionId, column, SHELL_PACKAGE, null)
                    ?.toIntOrNull() ?: -1

            private fun write(
                column: String,
                value: Int,
            ) {
                loadCachedInterface { sub }.setSubscriptionProperty(subscriptionId, column, value.toString())
            }

            override fun readOptIn() = read(COLUMN_VOIMS_OPT_IN)

            override fun readEnhanced4gMode() = read(COLUMN_ENHANCED_4G_MODE)

            override fun applyOptIn(value: Int) {
                loadCachedInterface { telephony }.setImsProvisioningInt(subscriptionId, KEY_VOIMS_OPT_IN, value)
            }

            override fun enableEnhanced4gMode() {
                loadCachedInterface { telephony }.setAdvancedCallingSettingEnabled(subscriptionId, true)
            }

            override fun writeOptIn(value: Int) = write(COLUMN_VOIMS_OPT_IN, value)

            override fun writeEnhanced4gMode(value: Int) = write(COLUMN_ENHANCED_4G_MODE, value)
        }

    /** Whether VoLTE is kept on by Android itself, without this app or Shizuku. */
    val isVoLtePersistent: Boolean
        get() =
            try {
                PersistentVolte(volteOptInStore).isEnabled
            } catch (e: Exception) {
                Log.w(TAG, "Failed to read the VoLTE opt-in", e)
                false
            } catch (e: LinkageError) {
                Log.w(TAG, "The VoLTE opt-in is unavailable", e)
                false
            }

    /** Returns null on success, or a description of the failure. */
    fun setVoLtePersistent(enabled: Boolean): String? {
        val error =
            try {
                PersistentVolte(volteOptInStore).run { if (enabled) enable() else disable() }
                null
            } catch (e: Exception) {
                Log.e(TAG, "Failed to change the VoLTE opt-in", e)
                e.message ?: e.javaClass.simpleName
            } catch (e: LinkageError) {
                Log.e(TAG, "The VoLTE opt-in is unavailable", e)
                e.toString()
            }
        val action = if (enabled) "on" else "off"
        ReapplyLog.add(context, "SIM $subscriptionId: keep VoLTE without Shizuku $action: ${error ?: "saved by Android"}")
        return error
    }

    /** The user turned VoLTE off (or reset everything): do not let the opt-in keep it on. */
    private fun dropPersistentVoLte() {
        if (isVoLtePersistent) setVoLtePersistent(false)
    }

    fun clearCarrierConfig() {
        dropPersistentVoLte()
        this.overrideConfig(null)
    }

    /**
     * Resets IMS and then checks the registration in the background. When a change of this
     * subscription is still being applied by the broker, the reset is deferred until it finishes,
     * so IMS re-registers with the new config.
     */
    fun restartIMSRegistration() {
        if (ApplyResultTracker.deferImsResetIfApplying(subscriptionId)) return
        resetIms()
        ApplyResultTracker.startImsCheck(context, subscriptionId, resetIms = false, waitForReset = true)
    }

    fun resetIms() {
        val telephony = this.loadCachedInterface { telephony }
        try {
            telephony.resetIms(this.simSlotIndex)
        } catch (_: NoSuchMethodError) {
            telephony.disableIms(this.simSlotIndex)
            telephony.enableIms(this.simSlotIndex)
        }
    }

    fun getStringValue(key: String): String {
        Log.d(TAG, "Resolving string value of key $key")
        return this.config?.getString(key) ?: ""
    }

    fun getBooleanValue(key: String): Boolean {
        Log.d(TAG, "Resolving boolean value of key $key")
        return this.config?.getBoolean(key) ?: false
    }

    fun getIntValue(key: String): Int {
        Log.d(TAG, "Resolving integer value of key $key")
        return this.config?.getInt(key) ?: -1
    }

    fun getLongValue(key: String): Long {
        Log.d(TAG, "Resolving long value of key $key")
        return this.config?.getLong(key) ?: -1L
    }

    fun getBooleanArrayValue(key: String): BooleanArray {
        Log.d(TAG, "Resolving boolean array value of key $key")
        return this.config?.getBooleanArray(key) ?: BooleanArray(0)
    }

    fun getIntArrayValue(key: String): IntArray {
        Log.d(TAG, "Resolving integer array value of key $key")
        return this.config?.getIntArray(key) ?: IntArray(0)
    }

    fun getLongArrayValue(key: String): LongArray {
        Log.d(TAG, "Resolving long array value of key $key")
        return this.config?.getLongArray(key) ?: LongArray(0)
    }

    fun getStringArrayValue(key: String): Array<String> {
        Log.d(TAG, "Resolving string array value of key $key")
        return this.config?.getStringArray(key) ?: emptyArray()
    }

    fun getValue(key: String): Any? {
        Log.d(TAG, "Resolving value of key $key")
        return this.config?.get(key)
    }

    /** The live carrier config of this subscription, read once. */
    fun configSnapshot(): PersistableBundle? = this.config

    protected val config: PersistableBundle?
        get() {
            if (this.subscriptionId < 0) {
                return null
            }
            val iCclInstance = this.loadCachedInterface { carrierConfigLoader }
            return try {
                iCclInstance.getConfigForSubIdWithFeature(this.subscriptionId, iCclInstance.defaultCarrierServicePackageName, null)
            } catch (_: NoSuchMethodError) {
                null
            } ?: try {
                iCclInstance.getConfigForSubId(this.subscriptionId, iCclInstance.defaultCarrierServicePackageName)
            } catch (_: NoSuchMethodError) {
                val getConfigForSubIdMethod =
                    iCclInstance.javaClass.getMethod(
                        "getConfigForSubId",
                        Int::class.javaPrimitiveType,
                    )
                (getConfigForSubIdMethod.invoke(iCclInstance, this.subscriptionId) as? PersistableBundle)
            }
        }

    val simSlotIndex: Int
        get() = this.loadCachedInterface { sub }.getSlotIndex(subscriptionId)

    val isVoLteConfigEnabled: Boolean
        get() = this.getBooleanValue(CarrierConfigManager.KEY_CARRIER_VOLTE_AVAILABLE_BOOL)

    val isVoNrConfigEnabled: Boolean
        @RequiresApi(VERSION_CODES.UPSIDE_DOWN_CAKE)
        get() =
            this.getBooleanValue(CarrierConfigManager.KEY_VONR_ENABLED_BOOL) &&
                this.getBooleanValue(CarrierConfigManager.KEY_VONR_SETTING_VISIBILITY_BOOL)

    val isCrossSIMConfigEnabled: Boolean
        get() {
            return if (Build.VERSION.SDK_INT >= VERSION_CODES.TIRAMISU) {
                this.getBooleanValue(CarrierConfigManager.KEY_CARRIER_CROSS_SIM_IMS_AVAILABLE_BOOL) &&
                    this.getBooleanValue(CarrierConfigManager.KEY_ENABLE_CROSS_SIM_CALLING_ON_OPPORTUNISTIC_DATA_BOOL)
            } else {
                false
            }
        }

    val isVoWifiConfigEnabled: Boolean
        get() = this.getBooleanValue(CarrierConfigManager.KEY_CARRIER_WFC_IMS_AVAILABLE_BOOL)

    val isVoWifiWhileRoamingEnabled: Boolean
        get() = this.getBooleanValue(CarrierConfigManager.KEY_CARRIER_DEFAULT_WFC_IMS_ROAMING_ENABLED_BOOL)

    val showIMSinSIMInfo: Boolean
        @RequiresApi(VERSION_CODES.R)
        get() = this.getBooleanValue(CarrierConfigManager.KEY_SHOW_IMS_REGISTRATION_STATUS_BOOL)

    val allowAddingAPNs: Boolean
        get() = this.getBooleanValue(CarrierConfigManager.KEY_ALLOW_ADDING_APNS_BOOL)

    val showVoWifiMode: Boolean
        @RequiresApi(VERSION_CODES.R)
        get() = this.getBooleanValue(CarrierConfigManager.KEY_EDITABLE_WFC_MODE_BOOL)

    val showVoWifiRoamingMode: Boolean
        @RequiresApi(VERSION_CODES.R)
        get() = this.getBooleanValue(CarrierConfigManager.KEY_EDITABLE_WFC_ROAMING_MODE_BOOL)

    val wfcSpnFormatIndex: Int
        get() = this.getIntValue(CarrierConfigManager.KEY_WFC_SPN_FORMAT_IDX_INT)

    val carrierName: String
        get() = this.loadCachedInterface { telephony }.getSubscriptionCarrierName(this.subscriptionId) ?: ""

    val showVoWifiIcon: Boolean
        get() = this.getBooleanValue(CarrierConfigManager.KEY_SHOW_WIFI_CALLING_ICON_IN_STATUS_BAR_BOOL)

    val alwaysDataRATIcon: Boolean
        @RequiresApi(VERSION_CODES.R)
        get() = this.getBooleanValue(CarrierConfigManager.KEY_ALWAYS_SHOW_DATA_RAT_ICON_BOOL)

    val supportWfcWifiOnly: Boolean
        get() = this.getBooleanValue(CarrierConfigManager.KEY_CARRIER_WFC_SUPPORTS_WIFI_ONLY_BOOL)

    val isVtConfigEnabled: Boolean
        get() = this.getBooleanValue(CarrierConfigManager.KEY_CARRIER_VT_AVAILABLE_BOOL)

    val ssOverUtEnabled: Boolean
        get() =
            if (Build.VERSION.SDK_INT >= VERSION_CODES.Q) {
                this.getBooleanValue(CarrierConfigManager.KEY_CARRIER_SUPPORTS_SS_OVER_UT_BOOL)
            } else {
                false
            }

    val ssOverCDMAEnabled: Boolean
        get() = this.getBooleanValue(CarrierConfigManager.KEY_SUPPORT_SS_OVER_CDMA_BOOL)

    val isShow4GForLteEnabled: Boolean
        @RequiresApi(VERSION_CODES.R)
        get() = this.getBooleanValue(CarrierConfigManager.KEY_SHOW_4G_FOR_LTE_DATA_ICON_BOOL)

    val isHideEnhancedDataIconEnabled: Boolean
        @RequiresApi(VERSION_CODES.R)
        get() = this.getBooleanValue(CarrierConfigManager.KEY_HIDE_LTE_PLUS_DATA_ICON_BOOL)

    val is4GPlusEnabled: Boolean
        get() =
            if (Build.VERSION.SDK_INT >= VERSION_CODES.Q) {
                this.getBooleanValue(CarrierConfigManager.KEY_EDITABLE_ENHANCED_4G_LTE_BOOL) &&
                    this.getBooleanValue(CarrierConfigManager.KEY_ENHANCED_4G_LTE_ON_BY_DEFAULT_BOOL) &&
                    !this.getBooleanValue(CarrierConfigManager.KEY_HIDE_ENHANCED_4G_LTE_BOOL)
            } else {
                this.getBooleanValue(CarrierConfigManager.KEY_EDITABLE_ENHANCED_4G_LTE_BOOL) &&
                    !this.getBooleanValue(CarrierConfigManager.KEY_HIDE_ENHANCED_4G_LTE_BOOL)
            }

    val isNRConfigEnabled: Boolean
        get() =
            if (Build.VERSION.SDK_INT >= VERSION_CODES.S) {
                this
                    .getIntArrayValue(CarrierConfigManager.KEY_CARRIER_NR_AVAILABILITIES_INT_ARRAY)
                    .contentEquals(intArrayOf(1, 2))
            } else {
                false
            }

    val userAgentConfig: String
        get() = this.getStringValue(KEY_IMS_USER_AGENT) ?: ""

    /**
     * true / false when the IMS registration state could be read, or null ("unknown") when no
     * hidden `ITelephony` variant worked on this build (signature drift, missing method, ...).
     */
    val isIMSRegistered: Boolean?
        get() {
            val telephony = this.loadCachedInterface { telephony }
            return ImsRegistrationCheck.resolve(
                listOf(
                    ImsRegistrationCheck.Step("isImsRegisteredForSubscriber(subId)") {
                        ImsRegistrationCheck.invokeIntToBoolean(telephony, "isImsRegisteredForSubscriber", this.subscriptionId)
                    },
                    // No isImsRegistered(slotIndex) step: it resolves to the same isImsRegistered(int) method,
                    // so it could only run after the subId call failed at runtime, and would then pass a
                    // slot index where a subId is expected and report another SIM's state.
                    ImsRegistrationCheck.Step("isImsRegistered(subId)") {
                        telephony.isImsRegistered(this.subscriptionId)
                    },
                ),
            ) { step, e -> Log.w(TAG, "IMS registration check via $step failed", e) }
        }
}
