package dev.bluehouse.enablevolte.pages

import android.app.StatusBarManager
import android.content.ComponentName
import android.graphics.drawable.Icon
import android.os.Build.VERSION
import android.os.Build.VERSION_CODES
import android.telephony.CarrierConfigManager
import android.util.Log
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.navigation.NavController
import dev.bluehouse.enablevolte.ApplyResultTracker
import dev.bluehouse.enablevolte.CarrierModer
import dev.bluehouse.enablevolte.ConfigReapplier
import dev.bluehouse.enablevolte.R
import dev.bluehouse.enablevolte.ShizukuStatus
import dev.bluehouse.enablevolte.SubscriptionModer
import dev.bluehouse.enablevolte.checkShizukuPermission
import dev.bluehouse.enablevolte.components.ApplyResultView
import dev.bluehouse.enablevolte.components.BooleanPropertyView
import dev.bluehouse.enablevolte.components.ClickablePropertyView
import dev.bluehouse.enablevolte.components.HeaderText
import dev.bluehouse.enablevolte.components.InfiniteLoadingDialog
import dev.bluehouse.enablevolte.components.RadioSelectPropertyView
import dev.bluehouse.enablevolte.components.UserAgentPropertyView
import dev.bluehouse.enablevolte.configDumpRoute
import dev.bluehouse.enablevolte.configEditRoute
import dev.bluehouse.enablevolte.isConfigPersistent
import dev.bluehouse.enablevolte.isReapplyEnabled
import dev.bluehouse.enablevolte.setConfigPersistent
import dev.bluehouse.enablevolte.setReapplyEnabled
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.lang.IllegalStateException

// Deprecated since API 33 in favor of per-capability MMTEL provisioning bundles, but the
// IMS stack still reads them, so they remain useful for carriers that gate VoLTE on provisioning.
@Suppress("DEPRECATION")
private const val KEY_VOLTE_PROVISIONED = CarrierConfigManager.KEY_CARRIER_VOLTE_PROVISIONED_BOOL

@Suppress("DEPRECATION")
private const val KEY_VOLTE_PROVISIONING_REQUIRED = CarrierConfigManager.KEY_CARRIER_VOLTE_PROVISIONING_REQUIRED_BOOL

// AOSP default for lte_plus_threshold_bandwidth_khz_int; 0 shows LTE+ for any carrier aggregation.
private const val DEFAULT_LTE_PLUS_THRESHOLD_BANDWIDTH_KHZ = 20000

@Suppress("ktlint:standard:function-naming")
@Composable
fun Config(
    navController: NavController,
    subId: Int,
) {
    val TAG = "HomeActivity:Config"

    val moder = SubscriptionModer(LocalContext.current, subId)
    val carrierModer = CarrierModer(LocalContext.current)
    val scrollState = rememberScrollState()
    val context = LocalContext.current
    val cannotFindKeyText = stringResource(R.string.cannot_find_key)
    var configurable by rememberSaveable { mutableStateOf(false) }
    var configPersistent by remember { mutableStateOf(isConfigPersistent(context)) }
    var reapplyEnabled by remember { mutableStateOf(isReapplyEnabled(context)) }
    var voLTEEnabled by rememberSaveable { mutableStateOf(false) }
    var voLTEPersistent by rememberSaveable { mutableStateOf(false) }
    var voLTEProvisioned by rememberSaveable { mutableStateOf(false) }
    var voLTEProvisioningSkipped by rememberSaveable { mutableStateOf(false) }
    var voLTEEnabledWhileRoaming by rememberSaveable { mutableStateOf(false) }
    var voWiFiEnabledByDefault by rememberSaveable { mutableStateOf(false) }
    var ltePlusForAnyCA by rememberSaveable { mutableStateOf(false) }
    var voNREnabled by rememberSaveable { mutableStateOf(false) }
    var crossSIMEnabled by rememberSaveable { mutableStateOf(false) }
    var voWiFiEnabled by rememberSaveable { mutableStateOf(false) }
    var voWiFiEnabledWhileRoaming by rememberSaveable { mutableStateOf(false) }
    var showIMSinSIMInfo by rememberSaveable { mutableStateOf(false) }
    var allowAddingAPNs by rememberSaveable { mutableStateOf(false) }
    var showVoWifiMode by rememberSaveable { mutableStateOf(false) }
    var showVoWifiRoamingMode by rememberSaveable { mutableStateOf(false) }
    var wfcSpnFormatIndex by rememberSaveable { mutableIntStateOf(0) }
    var showVoWifiIcon by rememberSaveable { mutableStateOf(false) }
    var alwaysDataRATIcon by rememberSaveable { mutableStateOf(false) }
    var supportWfcWifiOnly by rememberSaveable { mutableStateOf(false) }
    var vtEnabled by rememberSaveable { mutableStateOf(false) }
    var ssOverUtEnabled by rememberSaveable { mutableStateOf(false) }
    var ssOverCDMAEnabled by rememberSaveable { mutableStateOf(false) }
    var show4GForLteEnabled by rememberSaveable { mutableStateOf(false) }
    var hideEnhancedDataIconEnabled by rememberSaveable { mutableStateOf(false) }
    var is4GPlusEnabled by rememberSaveable { mutableStateOf(false) }
    var configuredUserAgent: String? by rememberSaveable { mutableStateOf("") }
    var loading by rememberSaveable { mutableStateOf(true) }
    val scope = rememberCoroutineScope()

    // Read through Shizuku, so only after the permission check in LaunchedEffect below.
    var carrierName: String? by rememberSaveable { mutableStateOf(null) }
    var simSlotIndex by rememberSaveable { mutableIntStateOf(-1) }

    fun loadFlags() {
        Log.d(TAG, "loadFlags")
        voLTEEnabled = moder.isVoLteConfigEnabled
        voLTEPersistent = moder.isVoLtePersistent
        voLTEProvisioned = moder.getBooleanValue(KEY_VOLTE_PROVISIONED)
        // Inverted: the switch is on when provisioning is NOT required.
        voLTEProvisioningSkipped = !moder.getBooleanValue(KEY_VOLTE_PROVISIONING_REQUIRED)
        voLTEEnabledWhileRoaming =
            VERSION.SDK_INT >= VERSION_CODES.TIRAMISU &&
            moder.getBooleanValue(CarrierConfigManager.ImsVoice.KEY_CARRIER_VOLTE_ROAMING_AVAILABLE_BOOL)
        voWiFiEnabledByDefault =
            VERSION.SDK_INT >= VERSION_CODES.R &&
            moder.getBooleanValue(CarrierConfigManager.KEY_CARRIER_DEFAULT_WFC_IMS_ENABLED_BOOL)
        ltePlusForAnyCA =
            VERSION.SDK_INT >= VERSION_CODES.R &&
            moder.getIntValue(CarrierConfigManager.KEY_LTE_PLUS_THRESHOLD_BANDWIDTH_KHZ_INT) == 0
        voNREnabled = VERSION.SDK_INT >= VERSION_CODES.UPSIDE_DOWN_CAKE && moder.isVoNrConfigEnabled
        crossSIMEnabled = moder.isCrossSIMConfigEnabled
        voWiFiEnabled = moder.isVoWifiConfigEnabled
        voWiFiEnabledWhileRoaming = moder.isVoWifiWhileRoamingEnabled
        showIMSinSIMInfo = VERSION.SDK_INT >= VERSION_CODES.R && moder.showIMSinSIMInfo
        allowAddingAPNs = moder.allowAddingAPNs
        showVoWifiMode = VERSION.SDK_INT >= VERSION_CODES.R && moder.showVoWifiMode
        showVoWifiRoamingMode = VERSION.SDK_INT >= VERSION_CODES.R && moder.showVoWifiRoamingMode
        wfcSpnFormatIndex = moder.wfcSpnFormatIndex
        showVoWifiIcon = moder.showVoWifiIcon
        alwaysDataRATIcon = VERSION.SDK_INT >= VERSION_CODES.R && moder.alwaysDataRATIcon
        supportWfcWifiOnly = moder.supportWfcWifiOnly
        vtEnabled = moder.isVtConfigEnabled
        ssOverUtEnabled = moder.ssOverUtEnabled
        ssOverCDMAEnabled = moder.ssOverCDMAEnabled
        show4GForLteEnabled = VERSION.SDK_INT >= VERSION_CODES.R && moder.isShow4GForLteEnabled
        hideEnhancedDataIconEnabled = VERSION.SDK_INT >= VERSION_CODES.R && moder.isHideEnhancedDataIconEnabled
        is4GPlusEnabled = moder.is4GPlusEnabled
        configuredUserAgent =
            try {
                moder.userAgentConfig
            } catch (e: java.lang.NullPointerException) {
                null
            }
    }

    LaunchedEffect(true) {
        if (checkShizukuPermission(0) == ShizukuStatus.GRANTED) {
            try {
                withContext(Dispatchers.Default) {
                    carrierName = moder.carrierName
                    simSlotIndex = moder.simSlotIndex
                }
            } catch (e: IllegalStateException) {
                Log.w(TAG, "Failed to read SIM info", e)
            }
            if (carrierModer.deviceSupportsIMS && subId >= 0) {
                configurable =
                    try {
                        withContext(Dispatchers.Default) {
                            loadFlags()
                            loading = false
                        }
                        true
                    } catch (e: IllegalStateException) {
                        loading = false
                        false
                    }
            } else {
                loading = false
                configurable = false
            }
        } else {
            loading = false
            configurable = false
        }
    }

    // A background re-apply (ConfigReapplier) changed the config under this page: show it.
    val reapplyRevision = ConfigReapplier.revision.intValue
    LaunchedEffect(reapplyRevision) {
        if (reapplyRevision > 0 && configurable) {
            try {
                withContext(Dispatchers.Default) { loadFlags() }
            } catch (e: IllegalStateException) {
                Log.w(TAG, "Failed to reload flags after a re-apply", e)
            }
        }
    }

    if (loading) {
        InfiniteLoadingDialog()
    } else {
        Column(modifier = Modifier.fillMaxSize()) {
            // Only the toggle list scrolls. The result bar sits below it, outside the list, so a
            // status update never shifts a toggle under the user's finger.
            Column(modifier = Modifier.weight(1f).padding(Dp(16f)).verticalScroll(scrollState)) {
                BooleanPropertyView(label = stringResource(R.string.persist_config), toggled = configPersistent) {
                    configPersistent = !configPersistent
                    setConfigPersistent(context, configPersistent)
                }
                BooleanPropertyView(label = stringResource(R.string.reapply_config), toggled = reapplyEnabled) {
                    reapplyEnabled = !reapplyEnabled
                    setReapplyEnabled(context, reapplyEnabled)
                }

                HeaderText(text = stringResource(R.string.feature_toggles))
                BooleanPropertyView(label = stringResource(R.string.enable_volte), toggled = voLTEEnabled) {
                    voLTEEnabled =
                        if (voLTEEnabled) {
                            moder.updateCarrierConfig(CarrierConfigManager.KEY_CARRIER_VOLTE_AVAILABLE_BOOL, false)
                            voLTEPersistent = false
                            false
                        } else {
                            moder.updateCarrierConfig(CarrierConfigManager.KEY_CARRIER_VOLTE_AVAILABLE_BOOL, true)
                            moder.restartIMSRegistration()
                            true
                        }
                }
                BooleanPropertyView(label = stringResource(R.string.keep_volte), toggled = voLTEPersistent) {
                    val enable = !voLTEPersistent
                    voLTEPersistent = enable
                    if (enable && !voLTEEnabled) {
                        moder.updateCarrierConfig(CarrierConfigManager.KEY_CARRIER_VOLTE_AVAILABLE_BOOL, true)
                        voLTEEnabled = true
                    }
                    scope.launch {
                        val error = withContext(Dispatchers.Default) { moder.setVoLtePersistent(enable) }
                        voLTEPersistent = withContext(Dispatchers.Default) { moder.isVoLtePersistent }
                        if (error != null) {
                            Toast.makeText(context, context.getString(R.string.config_apply_failed, error), Toast.LENGTH_LONG).show()
                        }
                    }
                }
                BooleanPropertyView(label = stringResource(R.string.mark_volte_provisioned), toggled = voLTEProvisioned) {
                    voLTEProvisioned =
                        if (voLTEProvisioned) {
                            moder.updateCarrierConfig(KEY_VOLTE_PROVISIONED, false)
                            false
                        } else {
                            moder.updateCarrierConfig(KEY_VOLTE_PROVISIONED, true)
                            moder.restartIMSRegistration()
                            true
                        }
                }
                BooleanPropertyView(label = stringResource(R.string.skip_volte_provisioning), toggled = voLTEProvisioningSkipped) {
                    // Inverted: turning the switch on sets carrier_volte_provisioning_required_bool to false.
                    voLTEProvisioningSkipped =
                        if (voLTEProvisioningSkipped) {
                            moder.updateCarrierConfig(KEY_VOLTE_PROVISIONING_REQUIRED, true)
                            false
                        } else {
                            moder.updateCarrierConfig(KEY_VOLTE_PROVISIONING_REQUIRED, false)
                            moder.restartIMSRegistration()
                            true
                        }
                }
                BooleanPropertyView(
                    label = stringResource(R.string.enable_volte_while_roaming),
                    toggled = voLTEEnabledWhileRoaming,
                    minSdk = VERSION_CODES.TIRAMISU,
                ) {
                    if (VERSION.SDK_INT >= VERSION_CODES.TIRAMISU) {
                        voLTEEnabledWhileRoaming =
                            if (voLTEEnabledWhileRoaming) {
                                moder.updateCarrierConfig(CarrierConfigManager.ImsVoice.KEY_CARRIER_VOLTE_ROAMING_AVAILABLE_BOOL, false)
                                false
                            } else {
                                moder.updateCarrierConfig(CarrierConfigManager.ImsVoice.KEY_CARRIER_VOLTE_ROAMING_AVAILABLE_BOOL, true)
                                moder.restartIMSRegistration()
                                true
                            }
                    }
                }

                BooleanPropertyView(
                    label = stringResource(R.string.enable_vonr),
                    toggled = voNREnabled,
                    minSdk = VERSION_CODES.UPSIDE_DOWN_CAKE,
                ) {
                    if (VERSION.SDK_INT >= VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        voNREnabled =
                            if (voNREnabled) {
                                moder.updateCarrierConfig(CarrierConfigManager.KEY_VONR_ENABLED_BOOL, false)
                                moder.updateCarrierConfig(CarrierConfigManager.KEY_VONR_SETTING_VISIBILITY_BOOL, false)
                                false
                            } else {
                                moder.updateCarrierConfig(CarrierConfigManager.KEY_VONR_ENABLED_BOOL, true)
                                moder.updateCarrierConfig(CarrierConfigManager.KEY_VONR_SETTING_VISIBILITY_BOOL, true)
                                moder.restartIMSRegistration()
                                true
                            }
                    }
                }

                BooleanPropertyView(
                    label = stringResource(R.string.enable_crosssim),
                    toggled = crossSIMEnabled,
                    minSdk = VERSION_CODES.TIRAMISU,
                ) {
                    if (VERSION.SDK_INT >= VERSION_CODES.TIRAMISU) {
                        crossSIMEnabled =
                            if (crossSIMEnabled) {
                                moder.updateCarrierConfig(CarrierConfigManager.KEY_CARRIER_CROSS_SIM_IMS_AVAILABLE_BOOL, false)
                                moder.updateCarrierConfig(
                                    CarrierConfigManager.KEY_ENABLE_CROSS_SIM_CALLING_ON_OPPORTUNISTIC_DATA_BOOL,
                                    false,
                                )
                                false
                            } else {
                                moder.updateCarrierConfig(CarrierConfigManager.KEY_CARRIER_CROSS_SIM_IMS_AVAILABLE_BOOL, true)
                                moder.updateCarrierConfig(
                                    CarrierConfigManager.KEY_ENABLE_CROSS_SIM_CALLING_ON_OPPORTUNISTIC_DATA_BOOL,
                                    true,
                                )
                                moder.restartIMSRegistration()
                                true
                            }
                    }
                }
                BooleanPropertyView(label = stringResource(R.string.enable_vowifi), toggled = voWiFiEnabled) {
                    voWiFiEnabled =
                        if (voWiFiEnabled) {
                            moder.updateCarrierConfig(CarrierConfigManager.KEY_CARRIER_WFC_IMS_AVAILABLE_BOOL, false)
                            false
                        } else {
                            moder.updateCarrierConfig(CarrierConfigManager.KEY_CARRIER_WFC_IMS_AVAILABLE_BOOL, true)
                            moder.restartIMSRegistration()
                            true
                        }
                }
                BooleanPropertyView(label = stringResource(R.string.enable_vowifi_while_roamed), toggled = voWiFiEnabledWhileRoaming) {
                    voWiFiEnabledWhileRoaming =
                        if (voWiFiEnabledWhileRoaming) {
                            moder.updateCarrierConfig(CarrierConfigManager.KEY_CARRIER_DEFAULT_WFC_IMS_ROAMING_ENABLED_BOOL, false)
                            false
                        } else {
                            moder.updateCarrierConfig(CarrierConfigManager.KEY_CARRIER_DEFAULT_WFC_IMS_ROAMING_ENABLED_BOOL, true)
                            moder.restartIMSRegistration()
                            true
                        }
                }
                BooleanPropertyView(
                    label = stringResource(R.string.enable_vowifi_by_default),
                    toggled = voWiFiEnabledByDefault,
                    minSdk = VERSION_CODES.R,
                ) {
                    if (VERSION.SDK_INT >= VERSION_CODES.R) {
                        voWiFiEnabledByDefault =
                            if (voWiFiEnabledByDefault) {
                                moder.updateCarrierConfig(CarrierConfigManager.KEY_CARRIER_DEFAULT_WFC_IMS_ENABLED_BOOL, false)
                                false
                            } else {
                                moder.updateCarrierConfig(CarrierConfigManager.KEY_CARRIER_DEFAULT_WFC_IMS_ENABLED_BOOL, true)
                                moder.restartIMSRegistration()
                                true
                            }
                    }
                }
                if (VERSION.SDK_INT >= VERSION_CODES.Q) {
                    BooleanPropertyView(
                        label = stringResource(R.string.enable_ss_over_ut),
                        toggled = ssOverUtEnabled,
                    ) {
                        ssOverUtEnabled =
                            if (ssOverUtEnabled) {
                                moder.updateCarrierConfig(
                                    CarrierConfigManager.KEY_CARRIER_SUPPORTS_SS_OVER_UT_BOOL,
                                    false,
                                )
                                false
                            } else {
                                moder.updateCarrierConfig(
                                    CarrierConfigManager.KEY_CARRIER_SUPPORTS_SS_OVER_UT_BOOL,
                                    true,
                                )
                                moder.restartIMSRegistration()
                                true
                            }
                    }
                }
                BooleanPropertyView(label = stringResource(R.string.enable_ss_over_cdma), toggled = ssOverCDMAEnabled) {
                    ssOverCDMAEnabled =
                        if (ssOverCDMAEnabled) {
                            moder.updateCarrierConfig(CarrierConfigManager.KEY_SUPPORT_SS_OVER_CDMA_BOOL, false)
                            false
                        } else {
                            moder.updateCarrierConfig(CarrierConfigManager.KEY_SUPPORT_SS_OVER_CDMA_BOOL, true)
                            moder.restartIMSRegistration()
                            true
                        }
                }
                BooleanPropertyView(label = stringResource(R.string.enable_video_calling_vt), toggled = vtEnabled) {
                    vtEnabled =
                        if (vtEnabled) {
                            moder.updateCarrierConfig(CarrierConfigManager.KEY_CARRIER_VT_AVAILABLE_BOOL, false)
                            false
                        } else {
                            moder.updateCarrierConfig(CarrierConfigManager.KEY_CARRIER_VT_AVAILABLE_BOOL, true)
                            moder.restartIMSRegistration()
                            true
                        }
                }
                if (VERSION.SDK_INT >= VERSION_CODES.Q) {
                    BooleanPropertyView(
                        label = stringResource(R.string.enable_enhanced_4g_lte_plus),
                        toggled = is4GPlusEnabled,
                    ) {
                        is4GPlusEnabled =
                            if (is4GPlusEnabled) {
                                moder.updateCarrierConfig(
                                    CarrierConfigManager.KEY_EDITABLE_ENHANCED_4G_LTE_BOOL,
                                    false,
                                )
                                moder.updateCarrierConfig(
                                    CarrierConfigManager.KEY_ENHANCED_4G_LTE_ON_BY_DEFAULT_BOOL,
                                    false,
                                )
                                moder.updateCarrierConfig(
                                    CarrierConfigManager.KEY_HIDE_ENHANCED_4G_LTE_BOOL,
                                    true,
                                )
                                false
                            } else {
                                moder.updateCarrierConfig(
                                    CarrierConfigManager.KEY_EDITABLE_ENHANCED_4G_LTE_BOOL,
                                    true,
                                )
                                moder.updateCarrierConfig(
                                    CarrierConfigManager.KEY_ENHANCED_4G_LTE_ON_BY_DEFAULT_BOOL,
                                    true,
                                )
                                moder.updateCarrierConfig(
                                    CarrierConfigManager.KEY_HIDE_ENHANCED_4G_LTE_BOOL,
                                    false,
                                )
                                true
                            }
                    }
                }
                BooleanPropertyView(label = stringResource(R.string.allow_adding_apns), toggled = allowAddingAPNs) {
                    allowAddingAPNs =
                        if (allowAddingAPNs) {
                            moder.updateCarrierConfig(CarrierConfigManager.KEY_ALLOW_ADDING_APNS_BOOL, false)
                            false
                        } else {
                            moder.updateCarrierConfig(CarrierConfigManager.KEY_ALLOW_ADDING_APNS_BOOL, true)
                            true
                        }
                }

                HeaderText(text = stringResource(R.string.string_values))
                UserAgentPropertyView(label = stringResource(R.string.user_agent), value = configuredUserAgent) {
                    moder.updateCarrierConfig(moder.KEY_IMS_USER_AGENT, it)
                    configuredUserAgent = it
                }

                HeaderText(text = stringResource(R.string.cosmetic_toggles))
                if (VERSION.SDK_INT >= VERSION_CODES.R) {
                    BooleanPropertyView(
                        label = stringResource(R.string.show_vowifi_preference_in_settings),
                        toggled = showVoWifiMode,
                        minSdk = VERSION_CODES.R,
                    ) {
                        showVoWifiMode =
                            if (showVoWifiMode) {
                                moder.updateCarrierConfig(
                                    CarrierConfigManager.KEY_EDITABLE_WFC_MODE_BOOL,
                                    false,
                                )
                                false
                            } else {
                                moder.updateCarrierConfig(
                                    CarrierConfigManager.KEY_EDITABLE_WFC_MODE_BOOL,
                                    true,
                                )
                                moder.restartIMSRegistration()
                                true
                            }
                    }
                }
                if (VERSION.SDK_INT >= VERSION_CODES.R) {
                    BooleanPropertyView(
                        label = stringResource(R.string.show_vowifi_roaming_preference_in_settings),
                        toggled = showVoWifiRoamingMode,
                        minSdk = VERSION_CODES.R,
                    ) {
                        showVoWifiRoamingMode =
                            if (showVoWifiRoamingMode) {
                                moder.updateCarrierConfig(
                                    CarrierConfigManager.KEY_EDITABLE_WFC_ROAMING_MODE_BOOL,
                                    false,
                                )
                                false
                            } else {
                                moder.updateCarrierConfig(
                                    CarrierConfigManager.KEY_EDITABLE_WFC_ROAMING_MODE_BOOL,
                                    true,
                                )
                                moder.restartIMSRegistration()
                                true
                            }
                    }
                }
                RadioSelectPropertyView(
                    label = stringResource(R.string.wi_fi_calling_carrier_name_format),
                    values =
                        arrayOf(
                            "%s".format(carrierName),
                            "%s Wi-Fi Calling".format(carrierName),
                            "WLAN Call",
                            "%s WLAN Call".format(carrierName),
                            "%s Wi-Fi".format(carrierName),
                            "WiFi Calling | %s".format(carrierName),
                            "%s VoWifi".format(carrierName),
                            "Wi-Fi Calling",
                            "Wi-Fi",
                            "WiFi Calling",
                            "VoWifi",
                            "%s WiFi Calling".format(carrierName),
                            "WiFi Call",
                        ),
                    selectedIndex = wfcSpnFormatIndex,
                ) {
                    moder.updateCarrierConfig(CarrierConfigManager.KEY_WFC_SPN_FORMAT_IDX_INT, it)
                    wfcSpnFormatIndex = it
                }
                BooleanPropertyView(label = stringResource(R.string.show_wifi_only_for_vowifi), toggled = supportWfcWifiOnly) {
                    supportWfcWifiOnly =
                        if (supportWfcWifiOnly) {
                            moder.updateCarrierConfig(CarrierConfigManager.KEY_CARRIER_WFC_SUPPORTS_WIFI_ONLY_BOOL, false)
                            false
                        } else {
                            moder.updateCarrierConfig(CarrierConfigManager.KEY_CARRIER_WFC_SUPPORTS_WIFI_ONLY_BOOL, true)
                            moder.restartIMSRegistration()
                            true
                        }
                }
                BooleanPropertyView(label = stringResource(R.string.show_vowifi_icon), toggled = showVoWifiIcon) {
                    showVoWifiIcon =
                        if (showVoWifiIcon) {
                            moder.updateCarrierConfig(CarrierConfigManager.KEY_SHOW_WIFI_CALLING_ICON_IN_STATUS_BAR_BOOL, false)
                            false
                        } else {
                            moder.updateCarrierConfig(CarrierConfigManager.KEY_SHOW_WIFI_CALLING_ICON_IN_STATUS_BAR_BOOL, true)
                            true
                        }
                }
                if (VERSION.SDK_INT >= VERSION_CODES.R) {
                    BooleanPropertyView(
                        label = stringResource(R.string.always_show_data_icon),
                        toggled = alwaysDataRATIcon,
                        minSdk = VERSION_CODES.R,
                    ) {
                        alwaysDataRATIcon =
                            if (alwaysDataRATIcon) {
                                moder.updateCarrierConfig(
                                    CarrierConfigManager.KEY_ALWAYS_SHOW_DATA_RAT_ICON_BOOL,
                                    false,
                                )
                                false
                            } else {
                                moder.updateCarrierConfig(
                                    CarrierConfigManager.KEY_ALWAYS_SHOW_DATA_RAT_ICON_BOOL,
                                    true,
                                )
                                true
                            }
                    }
                    BooleanPropertyView(
                        label = stringResource(R.string.show_4g_for_lte_data_icon),
                        toggled = show4GForLteEnabled,
                        minSdk = VERSION_CODES.R,
                    ) {
                        show4GForLteEnabled =
                            if (show4GForLteEnabled) {
                                moder.updateCarrierConfig(
                                    CarrierConfigManager.KEY_SHOW_4G_FOR_LTE_DATA_ICON_BOOL,
                                    false,
                                )
                                false
                            } else {
                                moder.updateCarrierConfig(
                                    CarrierConfigManager.KEY_SHOW_4G_FOR_LTE_DATA_ICON_BOOL,
                                    true,
                                )
                                true
                            }
                    }
                    BooleanPropertyView(
                        label = stringResource(R.string.hide_enhanced_data_icon),
                        toggled = hideEnhancedDataIconEnabled,
                        minSdk = VERSION_CODES.R,
                    ) {
                        hideEnhancedDataIconEnabled =
                            if (hideEnhancedDataIconEnabled) {
                                moder.updateCarrierConfig(
                                    CarrierConfigManager.KEY_HIDE_LTE_PLUS_DATA_ICON_BOOL,
                                    false,
                                )
                                false
                            } else {
                                moder.updateCarrierConfig(
                                    CarrierConfigManager.KEY_HIDE_LTE_PLUS_DATA_ICON_BOOL,
                                    true,
                                )
                                true
                            }
                    }
                    BooleanPropertyView(
                        label = stringResource(R.string.show_lte_plus_for_any_ca),
                        toggled = ltePlusForAnyCA,
                        minSdk = VERSION_CODES.R,
                    ) {
                        ltePlusForAnyCA =
                            if (ltePlusForAnyCA) {
                                moder.updateCarrierConfig(
                                    CarrierConfigManager.KEY_LTE_PLUS_THRESHOLD_BANDWIDTH_KHZ_INT,
                                    DEFAULT_LTE_PLUS_THRESHOLD_BANDWIDTH_KHZ,
                                )
                                false
                            } else {
                                moder.updateCarrierConfig(CarrierConfigManager.KEY_LTE_PLUS_THRESHOLD_BANDWIDTH_KHZ_INT, 0)
                                true
                            }
                    }
                    BooleanPropertyView(
                        label = stringResource(R.string.show_ims_status_in_sim_status),
                        toggled = showIMSinSIMInfo,
                        minSdk = VERSION_CODES.R,
                    ) {
                        showIMSinSIMInfo =
                            if (showIMSinSIMInfo) {
                                moder.updateCarrierConfig(
                                    CarrierConfigManager.KEY_SHOW_IMS_REGISTRATION_STATUS_BOOL,
                                    false,
                                )
                                false
                            } else {
                                moder.updateCarrierConfig(
                                    CarrierConfigManager.KEY_SHOW_IMS_REGISTRATION_STATUS_BOOL,
                                    true,
                                )
                                true
                            }
                    }
                }

                if (VERSION.SDK_INT >= VERSION_CODES.TIRAMISU && simSlotIndex >= 0) {
                    val statusBarManager: StatusBarManager = context.getSystemService(StatusBarManager::class.java)

                    HeaderText(text = stringResource(R.string.qstile))
                    ClickablePropertyView(
                        label = stringResource(R.string.add_status_tile),
                        value = "",
                    ) {
                        statusBarManager.requestAddTileService(
                            ComponentName(
                                context,
                                // TODO: what happens if someone tries to use this feature from a triple(or even dual)-SIM phone?
                                Class.forName("dev.bluehouse.enablevolte.SIM${simSlotIndex + 1}IMSStatusQSTileService"),
                            ),
                            context.getString(R.string.qs_status_tile_title, (simSlotIndex + 1).toString()),
                            Icon.createWithResource(context, R.drawable.ic_launcher_foreground),
                            {},
                            {},
                        )
                    }
                    ClickablePropertyView(
                        label = stringResource(R.string.add_toggle_tile),
                        value = "",
                    ) {
                        statusBarManager.requestAddTileService(
                            ComponentName(
                                context,
                                Class.forName("dev.bluehouse.enablevolte.SIM${simSlotIndex + 1}VoLTEConfigToggleQSTileService"),
                            ),
                            context.getString(R.string.qs_toggle_tile_title, (simSlotIndex + 1).toString()),
                            Icon.createWithResource(context, R.drawable.ic_launcher_foreground),
                            {},
                            {},
                        )
                    }
                }
                HeaderText(text = stringResource(R.string.miscellaneous))
                ClickablePropertyView(
                    label = stringResource(R.string.reset_all_settings),
                    value = stringResource(R.string.reverts_to_carrier_default),
                ) {
                    moder.clearCarrierConfig()
                    scope.launch {
                        withContext(Dispatchers.Default) {
                            loadFlags()
                        }
                    }
                }
                ClickablePropertyView(
                    label = stringResource(R.string.expert_mode),
                    value = "",
                ) {
                    navController.navigate(configEditRoute(subId))
                }
                ClickablePropertyView(
                    label = stringResource(R.string.dump_config),
                    value = "",
                ) {
                    navController.navigate(configDumpRoute(subId))
                }
                ClickablePropertyView(
                    label = stringResource(R.string.restart_ims_registration),
                    value = "",
                ) {
                    moder.restartIMSRegistration()
                }
            }
            ApplyResultView(ApplyResultTracker.statuses[subId])
        }
    }
}
