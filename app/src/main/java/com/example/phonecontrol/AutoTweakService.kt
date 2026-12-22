package com.example.phonecontrol

import android.app.AppOpsManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.hardware.camera2.CameraManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.audiofx.AudioEffect
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.BatteryManager as AndroidBatteryManager
import android.telephony.TelephonyManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import java.util.Collections
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * 100% Event-Driven, Fully Asynchronous AutoTweakService (ANR-Proof).
 * Handles smart Recents-Aware Auto-Hibernation, Active Media/Audio Playback Guard, Real-time Profile Adaptation, and Smart Doze.
 */
class AutoTweakService : Service() {

    companion object {
        const val ACTION_FOREGROUND_APP_CHANGED = "com.example.phonecontrol.ACTION_FOREGROUND_APP_CHANGED"
        const val ACTION_RECENTS_CHANGED = "com.example.phonecontrol.ACTION_RECENTS_CHANGED"
        const val ACTION_STOP_AI_TICKER = "com.example.phonecontrol.ACTION_STOP_AI_TICKER"
        const val EXTRA_PACKAGE_NAME = "extra_package_name"

        @Volatile var isPerAppActive = false
    }

    @Volatile private var lastForegroundApp = ""
    @Volatile private var isGameTurboActive = false
    @Volatile private var isPerAppBypassActive = false
    @Volatile private var isPerAppDndActive = false
    @Volatile private var isChargingCutOffActive = false
    @Volatile private var isThermalChargingThrottled = false
    @Volatile private var isFloatingWindowActive = false
    @Volatile private var isScreenOn = true
    @Volatile private var isWakeupBoosting = false
    @Volatile private var isVideoCallActive = false
    @Volatile private var lastAiMode = ""
    @Volatile private var isAudioCurrentlyActive = false
    @Volatile private var isEqualizerFrozen = false
    @Volatile private var activePerAppMergedConfig: PerAppManager.AppConfig? = null
    @Volatile private var activePerAppEqPreset: String? = null
    @Volatile private var activeAudioPlayingPkg: String? = null

    private val tweakExecutor = Executors.newSingleThreadExecutor()
    private val freezerExecutor = Executors.newSingleThreadExecutor()
    private lateinit var connectivityManager: ConnectivityManager
    private lateinit var appOpsManager: AppOpsManager
    private var cameraManager: CameraManager? = null
    private val activeCameras = Collections.synchronizedSet(mutableSetOf<String>())
    private val activeCameraOps = Collections.synchronizedSet(mutableSetOf<String>())
    private val prioritizedProcessPackages = Collections.synchronizedSet(mutableSetOf<String>())
    private val prioritizedNetworkPackages = Collections.synchronizedSet(mutableSetOf<String>())
    private var audioManager: AudioManager? = null
    private var audioModeChangedListener: Any? = null
    private var equalizerFreezeHandler: Handler? = null
    private var equalizerFreezeRunnable: Runnable? = null
    private var recentsFreezeRunnable: Runnable? = null
    private var audioPauseDebounceRunnable: Runnable? = null
    private var screenOffFreezeJob: Runnable? = null
    private val screenOffHandler = Handler(Looper.getMainLooper())
    private val backgroundFreezeJobs = java.util.concurrent.ConcurrentHashMap<String, Runnable>()
    private var aiTickerHandler: Handler? = null
    private var aiTickerRunnable: Runnable? = null
    private val dnsObserverLock = Any()
    private val bootTurboHandler = Handler(Looper.getMainLooper())
    private var lastServiceCpuTotal = 0L
    private var dnsObserver: android.database.ContentObserver? = null
    private var lastServiceCpuIdle = 0L

    private fun executeIfAlive(executor: java.util.concurrent.ExecutorService, block: () -> Unit) {
        if (isServiceDestroyed || executor.isShutdown) return
        try {
            executor.execute {
                if (!isServiceDestroyed) block()
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {}
    }

    private fun restoreConfiguredChargeCurrent(prefs: android.content.SharedPreferences) {
        if (isChargingCutOffActive || prefs.getBoolean("battery_bypass_charging", false)) return
        if (prefs.getBoolean("batt_charge_speed_enabled", false)) {
            val chargeMode = prefs.getString("batt_charge_speed_mode", "rbChargeDefault") ?: "rbChargeDefault"
            val mA = when (chargeMode) {
                "rbChargeSlow" -> 500
                "rbChargeBalanced" -> 1500
                else -> 3000
            }
            BatteryManager.setChargeCurrent(mA)
        } else {
            BatteryManager.restoreChargeCurrent()
        }
    }

    private val cameraAvailabilityCallback = object : CameraManager.AvailabilityCallback() {
        override fun onCameraUnavailable(cameraId: String) {
            super.onCameraUnavailable(cameraId)
            activeCameras.add(cameraId)
            Log.d("AutoTweak", "📷 Camera unavailable (in use): $cameraId. Total active: ${activeCameras.size}")
            executeIfAlive(tweakExecutor) { handleVideoCallStateChanged() }
        }

        override fun onCameraAvailable(cameraId: String) {
            super.onCameraAvailable(cameraId)
            activeCameras.remove(cameraId)
            Log.d("AutoTweak", "📷 Camera available (closed): $cameraId. Remaining: ${activeCameras.size}")
            executeIfAlive(tweakExecutor) { handleVideoCallStateChanged() }
            // Post-call audio cleanup delay guard (WhatsApp/Telegram audio releases ~200-500ms after camera)
            equalizerFreezeHandler?.postDelayed({
                executeIfAlive(tweakExecutor) { handleVideoCallStateChanged() }
            }, 500)
            equalizerFreezeHandler?.postDelayed({
                executeIfAlive(tweakExecutor) { handleVideoCallStateChanged() }
            }, 1200)
        }
    }

    private fun handleVideoCallStateChanged() {
        val prefs = getSharedPreferences("prefs", MODE_PRIVATE)
        if (ThermalManager.isCooldownActive || TweakManager.isPostBootTurboActive ||
            TweakManager.manualStageOverride != 0 || prefs.getInt("manual_stage_override", 0) != 0) {
            return
        }
        val hasCamera = activeCameras.isNotEmpty() || activeCameraOps.isNotEmpty()
        val audioMode = audioManager?.mode ?: AudioManager.MODE_NORMAL
        val isCallAudio = audioMode == AudioManager.MODE_IN_COMMUNICATION || audioMode == AudioManager.MODE_IN_CALL
        val isVideoCallNow = hasCamera || isCallAudio

        if (isVideoCallNow && !isVideoCallActive) {
            isVideoCallActive = true
            Log.d("AutoTweak", "📹 Video Call / Camera ACTIVE -> Locking Little Cores to 950MHz!")
            TweakManager.applyVideoCallEcoLock()
            sendSafeUiUpdate()
        } else if (!isVideoCallNow && (isVideoCallActive || TweakManager.isVideoCallBoostActive)) {
            isVideoCallActive = false
            Log.d("AutoTweak", "📹 Video Call / Camera ENDED -> Restoring previous state!")
            TweakManager.restorePreVideoCallState(this)
            sendSafeUiUpdate()
        }
    }

    private fun sendSafeUiUpdate() {
        if (isScreenOn) {
            sendBroadcast(Intent("com.example.phonecontrol.UPDATE_UI").setPackage(packageName))
        }
    }

    private val audioPlaybackCallback = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        object : AudioManager.AudioPlaybackCallback() {
            override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
                super.onPlaybackConfigChanged(configs)
                executeIfAlive(tweakExecutor) {
                    handleAudioPlaybackStateChanged(configs)
                }
            }
        }
    } else null


    private val audioRouteReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val action = intent.action ?: return
            executeIfAlive(tweakExecutor) {
                // Allow audio routing to settle before polling active output
                try { Thread.sleep(150) } catch (e: Exception) {}
                val outputType = StudioDspManager.getCurrentAudioOutputType(context)
                Log.d("AutoTweak", "Audio route event: $action -> Detected output: $outputType")

                // Pure Event-Driven: Re-evaluate DSP Routing on device connection/disconnection
                updateStudioDspRouting(lastForegroundApp)

                if (PowerampPresetManager.isPerDeviceRoutingEnabled(context) || PowerampPresetManager.isSmartOutputSwitchEnabled(context)) {
                    StudioDspManager.notifyAudioDeviceChanged(context, outputType)
                }
            }
        }
    }

    private val opActiveListener = AppOpsManager.OnOpActiveChangedListener { op, uid, pkg, active ->
        if (op == AppOpsManager.OPSTR_CAMERA || op == "android:phone_call_camera") {
            val opKey = "$pkg:$op"
            if (active) activeCameraOps.add(opKey) else activeCameraOps.remove(opKey)
            Log.d("AutoTweak", "Camera Op Active Changed -> key: $opKey, active: $active, total ops: ${activeCameraOps.size}")
            executeIfAlive(tweakExecutor) {
                handleVideoCallStateChanged()
            }
        }
    }

    @Volatile private var isWifiCurrentlyConnected: Boolean? = null

    private fun isWifiActive(): Boolean {
        return try {
            val active = connectivityManager.activeNetwork
            if (active != null) {
                val caps = connectivityManager.getNetworkCapabilities(active)
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
                    return true
                }
            }
            val allNetworks = connectivityManager.allNetworks
            for (network in allNetworks) {
                val caps = connectivityManager.getNetworkCapabilities(network)
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
                    return true
                }
            }
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wm?.isWifiEnabled == true && wm.connectionInfo?.networkId != -1) {
                return true
            }
            WirelessAdbManager.isLocalNetworkActive(this)
        } catch (e: Exception) {
            false
        }
    }

    private fun handleSmartNetworkSwitch(isWifiNow: Boolean, isValidated: Boolean = true) {
        executeIfAlive(tweakExecutor) {
            val prefs = getSharedPreferences("prefs", MODE_PRIVATE)
            if (!prefs.getBoolean("smart_switch_enabled", false)) return@executeIfAlive

            if (isWifiNow && isValidated) {
                if (isWifiCurrentlyConnected == true) return@executeIfAlive
                isWifiCurrentlyConnected = true
                Log.d("AutoTweak", "📶 WiFi Connected & Validated -> Auto-disabling Mobile Data")
                val dataState = ShellUtils.runAsRoot("settings get global mobile_data").output.trim()
                if (dataState == "1") {
                    prefs.edit().putBoolean("data_was_on_before_wifi", true).apply()
                    ShellUtils.fastCmd("settings put global mobile_data 0; svc data disable")
                }
            } else {
                if (isWifiCurrentlyConnected == false) return@executeIfAlive
                isWifiCurrentlyConnected = false
                if (prefs.getBoolean("data_was_on_before_wifi", false)) {
                    Log.d("AutoTweak", "📶 WiFi Lost/Unvalidated -> Restoring Mobile Data")
                    ShellUtils.fastCmd("settings put global mobile_data 1; svc data enable")
                    prefs.edit().putBoolean("data_was_on_before_wifi", false).apply()
                } else {
                    Log.d("AutoTweak", "📶 WiFi Lost/Unvalidated -> Leaving Mobile Data OFF (was OFF before WiFi)")
                }
            }
        }
    }

    @Volatile private var isServiceDestroyed = false
    private var lastNotifiedAdbIp: String? = null
    private var adbAutoSleepRunnable: Runnable? = null
    private val adbAutoSleepHandler by lazy { Handler(Looper.getMainLooper()) }

    private fun handleWirelessAdbSmartPort() {
        if (isServiceDestroyed) return
        executeIfAlive(tweakExecutor) {
            val isEnabled = WirelessAdbManager.isEnabled(this@AutoTweakService)
            val isAutoSleep = WirelessAdbManager.isAutoSleepEnabled(this@AutoTweakService)
            if (!isEnabled || !isAutoSleep) {
                adbAutoSleepRunnable?.let { adbAutoSleepHandler.removeCallbacks(it) }
                adbAutoSleepRunnable = null
                return@executeIfAlive
            }

            val port = WirelessAdbManager.getPort(this@AutoTweakService)
            val isNetActive = WirelessAdbManager.isLocalNetworkActive(this@AutoTweakService)
            if (isNetActive) {
                // Cancel pending sleep runnable immediately if connection is active
                adbAutoSleepRunnable?.let { adbAutoSleepHandler.removeCallbacks(it) }
                adbAutoSleepRunnable = null

                val currentIp = WirelessAdbManager.getDeviceIpAddress()
                val isSuspended = WirelessAdbManager.isSuspended(this@AutoTweakService)
                val isPortOpen = WirelessAdbManager.isPortOpen(this@AutoTweakService)

                // If port was suspended or closed, restore it immediately
                if (isSuspended || !isPortOpen) {
                    Log.d("AutoTweak", "⚡ Wi-Fi / Hotspot Active -> Reopening Wireless ADB Port $port")
                    WirelessAdbManager.reopenPort(this@AutoTweakService)
                    lastNotifiedAdbIp = currentIp
                    sendSafeUiUpdate()
                    WirelessAdbTileService.updateTile(this@AutoTweakService)
                    Handler(Looper.getMainLooper()).post {
                        Toast.makeText(applicationContext, "⚡ Wireless ADB: Active at $currentIp:$port", Toast.LENGTH_SHORT).show()
                    }
                } else if (lastNotifiedAdbIp != null && lastNotifiedAdbIp != currentIp && currentIp != "127.0.0.1") {
                    Log.d("AutoTweak", "🔄 Wireless ADB: IP changed from $lastNotifiedAdbIp to $currentIp:$port")
                    lastNotifiedAdbIp = currentIp
                    sendSafeUiUpdate()
                    WirelessAdbTileService.updateTile(this@AutoTweakService)
                    Handler(Looper.getMainLooper()).post {
                        Toast.makeText(applicationContext, "🔄 Wireless ADB: IP changed to $currentIp:$port", Toast.LENGTH_SHORT).show()
                    }
                } else {
                    lastNotifiedAdbIp = currentIp
                }
            } else {
                // Local network disconnected (Mobile Data or Offline): Debounce 15s before sleeping port to save battery
                if (!isServiceDestroyed && adbAutoSleepRunnable == null && (WirelessAdbManager.isPortOpen(this@AutoTweakService) || !WirelessAdbManager.isSuspended(this@AutoTweakService))) {
                    val runnable = Runnable {
                        if (isServiceDestroyed) return@Runnable
                        executeIfAlive(tweakExecutor) {
                            if (WirelessAdbManager.isEnabled(this@AutoTweakService) &&
                                WirelessAdbManager.isAutoSleepEnabled(this@AutoTweakService) &&
                                !WirelessAdbManager.isLocalNetworkActive(this@AutoTweakService)) {
                                Log.d("AutoTweak", "🌙 Wi-Fi, Hotspot & USB Tether Disconnected -> Sleeping Wireless ADB Port $port (Battery Guard)")
                                WirelessAdbManager.suspendPort(this@AutoTweakService)
                                sendSafeUiUpdate()
                                WirelessAdbTileService.updateTile(this@AutoTweakService)
                                Handler(Looper.getMainLooper()).post {
                                    Toast.makeText(applicationContext, "💤 Wireless ADB: Port $port suspended (Offline / Mobile Data)", Toast.LENGTH_SHORT).show()
                                }
                            }
                            adbAutoSleepRunnable = null
                        }
                    }
                    adbAutoSleepRunnable = runnable
                    adbAutoSleepHandler.postDelayed(runnable, 15_000)
                }
            }
        }
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val caps = connectivityManager.getNetworkCapabilities(network)
            val isWifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            val isValidated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
            if (isWifi) {
                handleSmartNetworkSwitch(true, isValidated)
            }
            handleWirelessAdbSmartPort()
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            val isWifi = networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            val isValidated = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            if (isWifi) {
                handleSmartNetworkSwitch(true, isValidated)
            }
            handleWirelessAdbSmartPort()
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            handleWirelessAdbSmartPort()
        }

        override fun onLost(network: Network) {
            val stillConnected = isWifiActive()
            if (!stillConnected) {
                handleSmartNetworkSwitch(false, false)
            }
            handleWirelessAdbSmartPort()
        }
    }

    private val defaultNetworkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            handleWirelessAdbSmartPort()
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            handleWirelessAdbSmartPort()
        }

        override fun onLost(network: Network) {
            handleWirelessAdbSmartPort()
        }
    }

    private val wifiStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val isConnected = isWifiActive()
            val caps = connectivityManager.getNetworkCapabilities(connectivityManager.activeNetwork)
            val isValidated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
            handleSmartNetworkSwitch(isConnected, isValidated)
            handleWirelessAdbSmartPort()
        }
    }

    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            if (action == Intent.ACTION_PACKAGE_FULLY_REMOVED || action == Intent.ACTION_PACKAGE_REMOVED) {
                val replacing = intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)
                if (!replacing && context != null) {
                    executeIfAlive(freezerExecutor) {
                        FreezerManager.pruneUninstalledPackages(context)
                        FreezerWidgetProvider.updateAllWidgets(context)
                        SpecialFreezerWidgetProvider.updateAllWidgets(context)
                    }
                }
            }
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val pendingAction = intent.action ?: return
            executeIfAlive(tweakExecutor) {
                val prefs = getSharedPreferences("prefs", MODE_PRIVATE)

                when (pendingAction) {
                    Intent.ACTION_SCREEN_OFF -> onScreenOff(prefs)
                    Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> onScreenOn(prefs)
                }
            }
        }
    }

    private val telephonyCallReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
            val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE)
            if (state == TelephonyManager.EXTRA_STATE_RINGING) {
                Log.d("AutoTweak", "📞 Incoming Call Detected (RINGING) -> Instant Call Boost & Unfreeze")
                executeIfAlive(tweakExecutor) {
                    // 1. Immediately break Doze / DeviceIdle so Telecom/Dialer gets CPU & display wake
                    ShellUtils.fastCmd("dumpsys deviceidle unforce 2>/dev/null; cmd deviceidle unforce 2>/dev/null")
                    // 2. Unfreeze Dialer & Telecom components immediately
                    ShellUtils.fastCmd("am unfreeze com.google.android.dialer 2>/dev/null; am unfreeze com.android.phone 2>/dev/null; am set-standby-bucket com.google.android.dialer active 2>/dev/null")
                    // 3. Instant CPU compute boost (respect cooldown & manual stage override; raise max before min)
                    val prefs = getSharedPreferences("prefs", MODE_PRIVATE)
                    if (!ThermalManager.isCooldownActive && TweakManager.manualStageOverride == 0 && prefs.getInt("manual_stage_override", 0) == 0) {
                        TweakManager.triggerTemporaryWakeupBoost()
                        ShellUtils.fastCmd("chmod 666 /sys/devices/system/cpu/cpufreq/policy0/scaling_max_freq /sys/devices/system/cpu/cpufreq/policy0/scaling_min_freq 2>/dev/null; cur_max=\$(cat /sys/devices/system/cpu/cpufreq/policy0/scaling_max_freq 2>/dev/null || echo 0); [ \"\${cur_max:-0}\" -lt 1500000 ] && echo 1500000 > /sys/devices/system/cpu/cpufreq/policy0/scaling_max_freq 2>/dev/null; echo 1300000 > /sys/devices/system/cpu/cpufreq/policy0/scaling_min_freq 2>/dev/null")
                    }
                }
            } else if (state == TelephonyManager.EXTRA_STATE_IDLE) {
                Log.d("AutoTweak", "📞 Call Finished/Idle")
                executeIfAlive(tweakExecutor) {
                    val prefs = getSharedPreferences("prefs", MODE_PRIVATE)
                    if (ThermalManager.isCooldownActive || TweakManager.isPostBootTurboActive) return@executeIfAlive
                    if (!isScreenOn) {
                        // Avoid clobbering saved GPS/Data/Sync if already in screen-off state
                        if (!prefs.getBoolean("screen_off_state_saved", false)) {
                            onScreenOff(prefs)
                        } else if (TweakManager.manualStageOverride == 0 && prefs.getInt("manual_stage_override", 0) == 0) {
                            lastAiMode = "AI_Sleeping"
                            TweakManager.applyScreenOffSleep()
                        }
                    } else if (TweakManager.manualStageOverride == 0 && prefs.getInt("manual_stage_override", 0) == 0) {
                        if (isPerAppActive && activePerAppMergedConfig != null) {
                            isPerAppActive = false
                            reevaluatePerAppHierarchy(lastForegroundApp)
                        } else {
                            lastAiMode = ""
                            val savedMode = prefs.getString("selected_mode", "rbBalance") ?: "rbBalance"
                            when (savedMode) {
                                "rbPowerSaver" -> TweakManager.applyGlobalMode("Power Saver")
                                "rbPerformance" -> TweakManager.applyGlobalMode("Performance")
                                "rbStreaming" -> TweakManager.applyGlobalMode("Streaming")
                                "rbAutomatic" -> {
                                    val focus = prefs.getString("selected_focus", "rbFocusDaily") ?: "rbFocusDaily"
                                    val load = calculateAppAiLoad(lastForegroundApp)
                                    applyAiTweak(load, focus)
                                }
                                else -> TweakManager.applyGlobalMode("Balance")
                            }
                        }
                    }
                }
            }
        }
    }

    private val batteryThermalReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_BATTERY_CHANGED) {
                val tempTenths = intent.getIntExtra(AndroidBatteryManager.EXTRA_TEMPERATURE, 0)
                val level = intent.getIntExtra(AndroidBatteryManager.EXTRA_LEVEL, -1)
                val scale = intent.getIntExtra(AndroidBatteryManager.EXTRA_SCALE, -1)
                val plugged = intent.getIntExtra(AndroidBatteryManager.EXTRA_PLUGGED, 0)

                executeIfAlive(tweakExecutor) {
                    val prefs = getSharedPreferences("prefs", MODE_PRIVATE)
                    val isBypassActive = prefs.getBoolean("battery_bypass_charging", false)
                    
                    // 1. Thermal check & High-Temp Charging Throttle (>= 46°C -> limit to 1000mA)
                    val tempCelsius = tempTenths / 10
                    if (tempCelsius > 0) {
                        ThermalManager.applyAdaptiveThrottling(this@AutoTweakService, tempCelsius)
                    }

                    if (plugged != 0) {
                        if (tempCelsius >= 46 && !isThermalChargingThrottled && !isChargingCutOffActive && !isBypassActive) {
                            Log.w("AutoTweak", "🔥 Battery high temperature (${tempCelsius}°C >= 46°C) while charging! Throttling charge current to 1000mA.")
                            BatteryManager.setChargeCurrent(1000)
                            isThermalChargingThrottled = true
                        } else if (tempCelsius <= 42 && isThermalChargingThrottled) {
                            Log.i("AutoTweak", "❄️ Battery temperature cooled down (${tempCelsius}°C <= 42°C). Restoring configured charging current.")
                            restoreConfiguredChargeCurrent(prefs)
                            isThermalChargingThrottled = false
                        }
                    } else if (isThermalChargingThrottled) {
                        restoreConfiguredChargeCurrent(prefs)
                        isThermalChargingThrottled = false
                    }

                    // 2. Autonomous Battery Charging Cut-off Enforcer (Hysteresis Loop: Stop at limit%, Resume at limit% - 5)
                    val isLimitEnabled = prefs.getBoolean("battery_limit_enabled", false)
                    val limitPercent = prefs.getInt("battery_limit_percent", 80)
                    if (level >= 0 && scale > 0) {
                        val battPct = (level * 100) / scale
                        if (plugged != 0) {
                            if (isLimitEnabled) {
                                if (battPct >= limitPercent && !isChargingCutOffActive) {
                                    Log.d("AutoTweak", "⚡ Battery limit reached ($battPct% >= $limitPercent%) -> Cutting off charging!")
                                    BatteryManager.setChargingEnabled(false)
                                    isChargingCutOffActive = true
                                } else if (battPct <= (limitPercent - 5) && isChargingCutOffActive) {
                                    Log.d("AutoTweak", "⚡ Battery dropped below threshold ($battPct% <= ${limitPercent - 5}%) -> Resuming charging!")
                                    if (!isBypassActive) {
                                        BatteryManager.setChargingEnabled(true)
                                    }
                                    isChargingCutOffActive = false
                                }
                            } else if (isChargingCutOffActive) {
                                if (!isBypassActive) {
                                    BatteryManager.setChargingEnabled(true)
                                }
                                isChargingCutOffActive = false
                            }
                        } else {
                            if (isChargingCutOffActive) {
                                Log.d("AutoTweak", "⚡ Charger unplugged -> Resetting charging cut-off state")
                                if (!isBypassActive) {
                                    BatteryManager.setChargingEnabled(true)
                                }
                                isChargingCutOffActive = false
                            }
                        }

                        // 3. Low Battery Auto-Saver Trigger
                        val isLowBattTrigger = prefs.getBoolean("batt_low_trigger_enabled", false)
                        val triggerValue = prefs.getInt("batt_low_trigger_value", 20)
                        if (isLowBattTrigger && battPct <= triggerValue) {
                            val currentMode = prefs.getString("selected_mode", "rbBalance")
                            if (currentMode != "rbPowerSaver") {
                                Log.d("AutoTweak", "Low Battery Trigger ($battPct% <= $triggerValue%) -> Auto Switching to Power Saver")
                                prefs.edit().putString("selected_mode", "rbPowerSaver").apply()
                                TweakManager.applyGlobalMode("Power Saver")
                                sendSafeUiUpdate()
                                ModeControlTileService.updateTile(this@AutoTweakService)
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
            val nm = getSystemService(NotificationManager::class.java)
            nm?.cancel(1001)
        } catch (e: Exception) {}
        connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        
        val screenFilter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(screenReceiver, screenFilter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(screenReceiver, screenFilter)
        }

        val battFilter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(batteryThermalReceiver, battFilter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(batteryThermalReceiver, battFilter)
        }

        val callFilter = IntentFilter(TelephonyManager.ACTION_PHONE_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(telephonyCallReceiver, callFilter, RECEIVER_EXPORTED)
        } else {
            registerReceiver(telephonyCallReceiver, callFilter)
        }
        
        val networkRequest = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .build()
        connectivityManager.registerNetworkCallback(networkRequest, networkCallback)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                connectivityManager.registerDefaultNetworkCallback(defaultNetworkCallback)
            } catch (e: Exception) {
                Log.w("AutoTweak", "Failed to registerDefaultNetworkCallback: ${e.message}")
            }
        }

        val wifiFilter = IntentFilter().apply {
            addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION)
            addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
            addAction(ConnectivityManager.CONNECTIVITY_ACTION)
            addAction("android.net.wifi.WIFI_AP_STATE_CHANGED")
            addAction("android.net.conn.TETHER_STATE_CHANGED")
            addAction("android.hardware.usb.action.USB_STATE")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(wifiStateReceiver, wifiFilter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(wifiStateReceiver, wifiFilter)
        }

        val packageFilter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_FULLY_REMOVED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addDataScheme("package")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(packageReceiver, packageFilter, RECEIVER_EXPORTED)
        } else {
            registerReceiver(packageReceiver, packageFilter)
        }

        // Check initial WiFi state upon service startup
        if (isWifiActive()) {
            handleSmartNetworkSwitch(true)
        }

        try {
            cameraManager = getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            cameraManager?.registerAvailabilityCallback(cameraAvailabilityCallback, Handler(Looper.getMainLooper()))
            Log.d("AutoTweak", "CameraManager.AvailabilityCallback successfully registered for Video Call detection")
        } catch (e: Exception) {
            Log.e("AutoTweak", "Failed to register camera availability callback: ${e.message}")
        }

        try {
            appOpsManager = getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                appOpsManager.startWatchingActive(
                    arrayOf(AppOpsManager.OPSTR_CAMERA, "android:phone_call_camera"),
                    tweakExecutor,
                    opActiveListener
                )
            }
        } catch (e: Exception) {
            Log.e("AutoTweak", "Failed to start watching active camera op: ${e.message}")
        }

        // Smart Equalizer Audio Guard (0ms Instant Unfreeze on Music Play, 15s Auto-Sleep on Pause)
        try {
            audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && audioManager != null && audioPlaybackCallback != null) {
                equalizerFreezeHandler = Handler(Looper.getMainLooper())
                audioManager?.registerAudioPlaybackCallback(audioPlaybackCallback, equalizerFreezeHandler)
                Log.d("AutoTweak", "AudioPlaybackCallback successfully registered for Equalizer Guard")
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && audioManager != null) {
                val listener = AudioManager.OnModeChangedListener { mode ->
                    Log.d("AutoTweak", "Audio Mode Changed: $mode")
                    handleVideoCallStateChanged()
                }
                audioModeChangedListener = listener
                audioManager?.addOnModeChangedListener(tweakExecutor, listener)
                Log.d("AutoTweak", "AudioManager.OnModeChangedListener successfully registered for Call detection")
            }


            // Smart Output Auto-Switch Receiver (Headphones vs Speaker vs Bluetooth)
            val audioRouteFilter = IntentFilter().apply {
                addAction(Intent.ACTION_HEADSET_PLUG)
                addAction(android.bluetooth.BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
                addAction(android.bluetooth.BluetoothDevice.ACTION_ACL_CONNECTED)
                addAction(android.bluetooth.BluetoothDevice.ACTION_ACL_DISCONNECTED)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(audioRouteReceiver, audioRouteFilter, RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(audioRouteReceiver, audioRouteFilter)
            }
        } catch (e: Exception) {
            Log.e("AutoTweak", "Failed to register audio callbacks: ${e.message}")
        }

        executeIfAlive(tweakExecutor) {
            handleVideoCallStateChanged()
            if (isServiceDestroyed) return@executeIfAlive
            AppEventService.enableViaRoot(packageName)
            if (isServiceDestroyed) return@executeIfAlive
            ShellUtils.fastCmd("dumpsys deviceidle whitelist +$packageName; cmd deviceidle whitelist +$packageName 2>/dev/null; am set-standby-bucket $packageName active 2>/dev/null; settings put global master_sync_enabled 1 2>/dev/null; settings put system power_sleep_tight_activated 0 2>/dev/null; dumpsys deviceidle unforce 2>/dev/null")
            if (isServiceDestroyed) return@executeIfAlive
            ThermalManager.checkAndRecoverCooldown(this)
            checkAndRecoverBootTurbo(this@AutoTweakService)
            if (isServiceDestroyed) return@executeIfAlive
            FreezerManager.cleanLegacySuspendedApps(this@AutoTweakService)
            if (isServiceDestroyed) return@executeIfAlive
            DynamicPrivacyManager.healPoisonedAppOpsIfNeeded(this@AutoTweakService)
            if (isServiceDestroyed) return@executeIfAlive
            FreezerManager.pruneUninstalledPackages(this@AutoTweakService)
            if (isServiceDestroyed) return@executeIfAlive
            UpdateShieldManager.enforceAllShields(this@AutoTweakService)

            // Auto-initialize Studio Equalizer DSP in background on service startup
            if (PowerampPresetManager.isMasterEnabled(this@AutoTweakService)) {
                StudioDspManager.init(this@AutoTweakService)
            }

            synchronized(dnsObserverLock) {
                if (!isServiceDestroyed) {
                    try {
                        dnsObserver = object : android.database.ContentObserver(Handler(Looper.getMainLooper())) {
                            override fun onChange(selfChange: Boolean) {
                                PrivateDnsTileService.updateTile(applicationContext)
                            }
                        }
                        contentResolver.registerContentObserver(
                            android.provider.Settings.Global.getUriFor("private_dns_mode"),
                            false,
                            dnsObserver!!
                        )
                        contentResolver.registerContentObserver(
                            android.provider.Settings.Global.getUriFor("private_dns_specifier"),
                            false,
                            dnsObserver!!
                        )
                        PrivateDnsTileService.updateTile(this@AutoTweakService)
                    } catch (e: Exception) {
                        Log.w("AutoTweak", "Failed to register DNS observer: ${e.message}")
                    }
                }
            }
        }

        aiTickerHandler = Handler(Looper.getMainLooper())
        val initialPrefs = getSharedPreferences("prefs", MODE_PRIVATE)
        if (initialPrefs.getString("selected_mode", "rbBalance") == "rbAutomatic" && !isServiceDestroyed) {
            startAiTicker()
        }
    }

    private fun handleAudioPlaybackStateChanged(configs: List<AudioPlaybackConfiguration>?) {
        val isMusicActive = audioManager?.isMusicActive == true
        var isAnyConfigActive = false
        if (configs != null) {
            for (config in configs) {
                // Filter out notification/ringtone/sonification usages so transient system alerts don't interrupt music DSP
                val usage = try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        config.audioAttributes?.usage ?: AudioAttributes.USAGE_UNKNOWN
                    } else AudioAttributes.USAGE_UNKNOWN
                } catch (e: Exception) { AudioAttributes.USAGE_UNKNOWN }

                val isIgnoredUsage = usage == AudioAttributes.USAGE_NOTIFICATION ||
                        usage == AudioAttributes.USAGE_NOTIFICATION_RINGTONE ||
                        usage == AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_REQUEST ||
                        usage == AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_INSTANT ||
                        usage == AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_DELAYED ||
                        usage == AudioAttributes.USAGE_NOTIFICATION_EVENT ||
                        usage == AudioAttributes.USAGE_ASSISTANCE_SONIFICATION ||
                        usage == AudioAttributes.USAGE_ALARM

                if (isIgnoredUsage) continue

                try {
                    val method = config.javaClass.getMethod("isActive")
                    if (method.invoke(config) as? Boolean == true) {
                        isAnyConfigActive = true
                        break
                    }
                } catch (e: Exception) {
                    try {
                        val stateMethod = config.javaClass.getMethod("getPlayerState")
                        val state = stateMethod.invoke(config) as? Int
                        if (state == 2) { // AudioPlaybackConfiguration.PLAYER_STATE_STARTED
                            isAnyConfigActive = true
                            break
                        }
                    } catch (e2: Exception) {}
                }
            }
        }
        val hasActiveAudio = isMusicActive || isAnyConfigActive
        if (hasActiveAudio) {
            isAudioCurrentlyActive = true
            audioPauseDebounceRunnable?.let { equalizerFreezeHandler?.removeCallbacks(it) }
            equalizerFreezeRunnable?.let { equalizerFreezeHandler?.removeCallbacks(it) }

            // Pure Event-Driven: Audio streaming began -> awaken DSP and route to playing app
            updateStudioDspRouting(lastForegroundApp)

            if (!FreezerManager.isEqualizerSleepEnabled(this)) return
            val eqPkg = FreezerManager.getDetectedEqualizerPackage(this) ?: return

            // CRITICAL: Only unfreeze if it was actually in frozen sleep!
            if (isEqualizerFrozen) {
                Log.d("AutoTweak", "🎵 Audio resumed -> Instant unfreeze for Equalizer [$eqPkg]")
                FreezerManager.instantUnfreezeEqualizer(eqPkg)
                isEqualizerFrozen = false
            }
        } else {
            if (isAudioCurrentlyActive) {
                isAudioCurrentlyActive = false
                Log.d("AutoTweak", "⏸️ Audio paused or chunk buffering -> Starting 4s grace debounce for PiP / track transitions")

                audioPauseDebounceRunnable?.let { equalizerFreezeHandler?.removeCallbacks(it) }
                audioPauseDebounceRunnable = Runnable {
                    executeIfAlive(tweakExecutor) {
                        val isStillPlaying = audioManager?.isMusicActive == true || FreezerManager.getActivePlayingAudioPackages(this@AutoTweakService).isNotEmpty()
                        if (!isStillPlaying) {
                            Log.d("AutoTweak", "⏸️ 4s elapsed with no audio -> Evaluating DSP sleep state")
                            updateStudioDspRouting(lastForegroundApp)
                        } else {
                            // If audio resumed or is still playing after temporary pause/duck, ensure DSP is awake!
                            updateStudioDspRouting(lastForegroundApp)
                        }
                    }
                }
                equalizerFreezeHandler?.postDelayed(audioPauseDebounceRunnable!!, 4000)

                equalizerFreezeRunnable?.let { equalizerFreezeHandler?.removeCallbacks(it) }
                equalizerFreezeRunnable = Runnable {
                    executeIfAlive(tweakExecutor) {
                        val isStillPlaying = audioManager?.isMusicActive == true || FreezerManager.getActivePlayingAudioPackages(this@AutoTweakService).isNotEmpty()
                        if (!isStillPlaying) {
                            // Put internal Studio DSP hardware to sleep (0% CPU, 0 battery drain)
                            StudioDspManager.pauseDsp()

                            val eqPkg = FreezerManager.getDetectedEqualizerPackage(this@AutoTweakService)
                            if (eqPkg != null && lastForegroundApp != eqPkg && !isEqualizerFrozen && FreezerManager.isEqualizerSleepEnabled(this@AutoTweakService)) {
                                Log.d("AutoTweak", "❄️ 30s elapsed with no audio -> Freezing Equalizer [$eqPkg]")
                                FreezerManager.instantFreezeEqualizer(eqPkg)
                                isEqualizerFrozen = true
                            }
                        }
                    }
                }
                equalizerFreezeHandler?.postDelayed(equalizerFreezeRunnable!!, 10000)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action

        // 1. Instant Foreground App Event
        if (action == ACTION_FOREGROUND_APP_CHANGED) {
            val pkg = intent.getStringExtra(EXTRA_PACKAGE_NAME) ?: ""
            val isPhoneControlResuming = (pkg == packageName)
            if (pkg.isNotBlank() && (pkg != lastForegroundApp || isPhoneControlResuming)) {
                val previousApp = lastForegroundApp
                lastForegroundApp = pkg
                executeIfAlive(tweakExecutor) {
                    handleForegroundAppTransition(previousApp, pkg)
                }
            }
            return START_STICKY
        }

        // 2. Targeted Recents Task / Dismiss Event (Debounced to prevent false freeze during app launch)
        if (action == ACTION_RECENTS_CHANGED) {
            executeIfAlive(tweakExecutor) {
                reevaluatePerAppHierarchy(lastForegroundApp)
            }
            recentsFreezeRunnable?.let { equalizerFreezeHandler?.removeCallbacks(it) }
            recentsFreezeRunnable = Runnable {
                RecentTasksManager.processRecentsChange(this@AutoTweakService, lastForegroundApp)
                triggerFreezerDispatch(lastForegroundApp, forceRecentsSweep = true)
            }
            equalizerFreezeHandler?.postDelayed(recentsFreezeRunnable!!, 200)
            return START_STICKY
        }

        // 2. AI Update Signal
        if (action == "com.example.phonecontrol.ACTION_AI_TICK") {
            val load = intent.getIntExtra("load", 0)
            executeIfAlive(tweakExecutor) {
                if (isPerAppActive || activePerAppMergedConfig != null) return@executeIfAlive
                val prefs = getSharedPreferences("prefs", MODE_PRIVATE)
                val focus = prefs.getString("selected_focus", "rbFocusDaily")
                applyAiTweak(load, focus ?: "rbFocusDaily")
            }
            return START_STICKY
        }

        // 3. Instant AI Focus / Mode Re-apply Signal
        if (action == "com.example.phonecontrol.ACTION_REAPPLY_AI") {
            lastAiMode = ""
            executeIfAlive(tweakExecutor) {
                if (isPerAppActive && activePerAppMergedConfig != null) {
                    isPerAppActive = false
                    reevaluatePerAppHierarchy(lastForegroundApp)
                } else {
                    checkAndApplyDynamicAiTweak()
                }
            }
            aiTickerHandler?.post {
                if (!isServiceDestroyed) {
                    if (getSharedPreferences("prefs", MODE_PRIVATE).getString("selected_mode", "rbBalance") == "rbAutomatic") {
                        startAiTicker()
                    } else {
                        stopAiTicker()
                    }
                }
            }
            return START_STICKY
        }

        // 4. Stop AI Ticker Signal (when switching to manual modes)
        if (action == ACTION_STOP_AI_TICKER) {
            aiTickerHandler?.post { stopAiTicker() }
            return START_STICKY
        }

        // 5. Service Startup & Mode Adaptation Checks
        executeIfAlive(tweakExecutor) {
            val prefs = getSharedPreferences("prefs", MODE_PRIVATE)
            prefs.edit().remove("user_saved_auto_rotate").apply()
            BackupManager.ensureStorageStructure()
            DaemonManager.startDaemon(this@AutoTweakService)

            if (prefs.getBoolean("silent_system_enabled", false)) {
                TweakManager.setSilentSystem(true)
            }

            val isAutomatic = prefs.getString("selected_mode", "rbBalance") == "rbAutomatic"
            if (isAutomatic) {
                if (!isPerAppActive && activePerAppMergedConfig == null) {
                    val focus = prefs.getString("selected_focus", "rbFocusDaily") ?: "rbFocusDaily"
                    val targetPkg = if (lastForegroundApp.isNotBlank()) lastForegroundApp else packageName
                    val load = calculateAppAiLoad(targetPkg)
                    applyAiTweak(load, focus) 
                }
                aiTickerHandler?.post { if (!isServiceDestroyed) startAiTicker() }
            } else {
                prefs.edit().remove("active_ai_label").apply()
                aiTickerHandler?.post { stopAiTicker() }
                if (!TweakManager.isPostBootTurboActive &&
                    TweakManager.manualStageOverride == 0 &&
                    prefs.getInt("manual_stage_override", 0) == 0 &&
                    !isPerAppActive &&
                    activePerAppMergedConfig == null) {
                    val manualMode = when (prefs.getString("selected_mode", "rbBalance")) {
                        "rbPowerSaver" -> "Power Saver"
                        "rbPerformance" -> "Performance"
                        "rbStreaming" -> "Streaming"
                        else -> "Balance"
                    }
                    TweakManager.applyGlobalMode(manualMode)
                }
            }

            handleWirelessAdbSmartPort()
        }

        return START_STICKY
    }

    fun isVideoCallActive(): Boolean {
        val hasCamera = activeCameras.isNotEmpty() || activeCameraOps.isNotEmpty()
        val audioMode = audioManager?.mode ?: AudioManager.MODE_NORMAL
        val isCallAudio = audioMode == AudioManager.MODE_IN_COMMUNICATION || audioMode == AudioManager.MODE_IN_CALL
        val isNowActive = hasCamera || isCallAudio
        if (!isNowActive && isVideoCallActive) {
            isVideoCallActive = false
        }
        return isNowActive
    }

    private fun handleCameraOrCallStateChanged() {
        val prefs = getSharedPreferences("prefs", MODE_PRIVATE)
        val manualStage = prefs.getInt("manual_stage_override", 0)
        if (manualStage != 0 || TweakManager.manualStageOverride != 0) return

        if (prefs.getString("selected_mode", "rbBalance") == "rbAutomatic") {
            val focus = prefs.getString("selected_focus", "rbFocusDaily") ?: "rbFocusDaily"
            val targetPkg = if (lastForegroundApp.isNotBlank()) lastForegroundApp else packageName
            val load = calculateAppAiLoad(targetPkg)
            applyAiTweak(load, focus)
        }
    }

    private fun calculateAppAiLoad(pkg: String): Int {
        if (pkg == packageName) {
            return 5 // Phone Control: Idle dashboard inspection, stay calm at baseline 650MHz
        }
        val lower = pkg.lowercase()
        // 1. Heavy Compute / 3D Games / Video Editing (Stage 3 & 4 - Big Cores Wake Up)
        if (lower.contains("camera") || lower.contains("video") || lower.contains("editor") ||
            lower.contains("capcut") || lower.contains("kinemaster") || lower.contains("antutu") ||
            lower.contains("geekbench") || lower.contains("3dmark") || lower.contains("genshin") ||
            lower.contains("pubg") || lower.contains("cod") || lower.contains("bgmi") ||
            lower.contains("lightroom") || lower.contains("photoshop") || lower.contains("speedtest")) {
            return 80
        }
        
        // 2. Heavy Browsing / Complex Web / Shopping (Stage 2 - 6 Little Cores up to 2.0GHz, Big Cores Sleep)
        if (lower.contains("chrome") || lower.contains("browser") || lower.contains("brave") ||
            lower.contains("amazon") || lower.contains("flipkart")) {
            return 30
        }
        
        // 3. Active Video Call (WhatsApp, Telegram, Meet, Instagram) - Stage 1 Locked 950MHz Little Cores
        if (isVideoCallActive()) {
            return 25
        }

        // 4. Daily Social, Chatting, Messaging, Media, Normal Voice Calls, Settings, System UI (Stage 1 Eco - 650M Base Floor)
        // Normal voice calls, WhatsApp chat, Telegram, YouTube, Instagram, X/Twitter, Phone, Settings, etc.
        return 10
    }

    private fun cancelBackgroundAppFreeze(pkg: String) {
        if (pkg.isBlank()) return
        backgroundFreezeJobs.remove(pkg)?.let {
            equalizerFreezeHandler?.removeCallbacks(it)
        }
    }

    private fun scheduleBackgroundAppFreeze(pkg: String) {
        if (pkg.isBlank() || pkg == packageName || RecentTasksManager.isIgnoredSystemPackage(pkg)) return
        if (!FreezerManager.isAutoFreezeEnabled(this)) return

        val frozenApps = FreezerManager.getFrozenApps(this) + FreezerManager.getSpecialFreezeApps(this)
        val targetKeys = frozenApps.filter { it == pkg || it.startsWith("$pkg:") }
        if (targetKeys.isEmpty()) return

        // Cancel any pending freeze job for this package if any
        cancelBackgroundAppFreeze(pkg)

        val delaySeconds = FreezerManager.getAutoFreezeDelaySeconds(this)
        // If user configured 0s (Instant), give a graceful 4s settling time so app doesn't freeze mid-animation
        val delayMs = if (delaySeconds > 0) delaySeconds * 1000L else 4000L

        val runnable = Runnable {
            backgroundFreezeJobs.remove(pkg)
            executeIfAlive(freezerExecutor) {
                val isStillForeground = (lastForegroundApp == pkg)
                val isVisible = FreezerManager.isAppCurrentlyVisible(pkg)
                val isAudio = FreezerManager.getActivePlayingAudioPackages(this@AutoTweakService).contains(pkg)
                val allSafeApps = MultitaskingManager.getUserWhitelist(this@AutoTweakService) + MultitaskingManager.protectedApps

                // 🛡️ RECENT TASKS IMMUNITY: If user still has the app in Recents (multitasking), do NOT kill it!
                if (RecentTasksManager.isAppInRecents(pkg)) {
                    Log.d("AutoTweak", "🛡️ Multitasking Guard: $pkg is alive in Recents -> Skipping background freeze")
                    return@executeIfAlive
                }

                // 🛡️ CRITICAL LAUNCH & ACTIVE SESSION GUARD:
                if (FreezerManager.isRecentlyLaunched(pkg, 30000L) || FreezerManager.isAppActiveSession(pkg)) {
                    Log.d("AutoTweak", "🛡️ Launch Grace Guard: $pkg was recently launched or is active session -> Skipping background freeze")
                    return@executeIfAlive
                }

                if (!isStillForeground && !isVisible && !isAudio && !allSafeApps.contains(pkg)) {
                    for (targetKey in targetKeys) {
                        val isSpecial = FreezerManager.isSpecialFreeze(this@AutoTweakService, targetKey)
                        val isFgsImmune = FreezerManager.isFgsImmunityEnabled(this@AutoTweakService, targetKey)
                        if (!isSpecial && isFgsImmune && RecentTasksManager.hasActiveForegroundTask(pkg)) {
                            Log.d("AutoTweak", "🛡️ Smart FGS Guard: $targetKey has FGS immunity & actively downloading/syncing -> Skipping background freeze")
                            continue
                        }
                        Log.d("AutoTweak", "❄️ Autonomous Background Freeze -> Hibernating orphan process $targetKey after ${delayMs}ms settling")
                        FreezerManager.removeActiveSession(targetKey)
                        FreezerManager.removeActiveSession(pkg)
                        FreezerManager.freezeApp(this@AutoTweakService, targetKey, force = true)
                    }
                    SpecialFreezerWidgetProvider.updateAllWidgets(this@AutoTweakService)
                    FreezerWidgetProvider.updateAllWidgets(this@AutoTweakService)
                }
            }
        }

        backgroundFreezeJobs[pkg] = runnable
        equalizerFreezeHandler?.postDelayed(runnable, delayMs)
        Log.d("AutoTweak", "⏳ Scheduled autonomous background freeze for $pkg in ${delayMs}ms")
    }

    private fun handleForegroundAppTransition(previousPkg: String, newPkg: String) {
        // Cancel any pending recents freeze sweep when user transitions to a new app
        recentsFreezeRunnable?.let { equalizerFreezeHandler?.removeCallbacks(it) }

        // Cancel any pending background freeze job if returning to the app
        cancelBackgroundAppFreeze(newPkg)

        // Instant 200ms Window Animation Boost for butter-smooth 120fps app-switch transition (skip for Phone Control)
        if (newPkg != packageName) {
            TweakManager.triggerAppSwitchBoost()
        }

        // Guard: Re-verify Video Call state on app switch to guarantee no stale lock persists
        if (isVideoCallActive || TweakManager.isVideoCallBoostActive) {
            if (!isVideoCallActive()) {
                handleVideoCallStateChanged()
            }
        }

        // 1. TOP PRIORITY: Apply Tweak & Per-App Profile IMMEDIATELY (0ms latency)!
        reevaluatePerAppHierarchy(newPkg)

        // 🛡️ DYNAMIC PRIVACY GUARD: Revoke background permissions for previous app, restore for foreground app
        DynamicPrivacyManager.onForegroundAppTransition(this, previousPkg, newPkg)

        // 2. BACKGROUND FREEZER DISPATCH:
        triggerFreezerDispatch(newPkg)

        // 3. Autonomous Background Settling Freeze for previous app:
        scheduleBackgroundAppFreeze(previousPkg)

        // 4. Fallback verification for Recents swipe: When returning to launcher/home, re-check recents after 500ms
        if (RecentTasksManager.isIgnoredSystemPackage(newPkg)) {
            equalizerFreezeHandler?.postDelayed({
                executeIfAlive(tweakExecutor) {
                    reevaluatePerAppHierarchy(newPkg)
                }
                triggerFreezerDispatch(newPkg, forceRecentsSweep = true)
            }, 500)
        }
    }

    private fun triggerFreezerDispatch(currentForeground: String, forceRecentsSweep: Boolean = false) {
        if (!FreezerManager.isAutoFreezeEnabled(this)) return

        executeIfAlive(freezerExecutor) {
            // 1. Register foreground app if it's a real user application (grants 0ms immunity + unfreezes)
            if (currentForeground.isNotBlank() &&
                !RecentTasksManager.isIgnoredSystemPackage(currentForeground) &&
                currentForeground != packageName
            ) {
                FreezerManager.registerAppOpen(this@AutoTweakService, currentForeground)
            }

            // 2. Sync all alive recents tasks into activeSessionApps
            val recentPkgs = FreezerManager.getRecentPackages(forceRefresh = forceRecentsSweep)
            for (p in recentPkgs) {
                FreezerManager.activeSessionApps.add(p)
            }

            // 3. Ultra-fast targeted freeze on apps swiped away / dismissed from Recents (~20ms)
            FreezerManager.processRecentsDismissal(this@AutoTweakService, recentPkgs, currentForeground)

            SpecialFreezerWidgetProvider.updateAllWidgets(this@AutoTweakService)
            FreezerWidgetProvider.updateAllWidgets(this@AutoTweakService)
        }
    }

    /**
     * Evaluates all configured apps in Recents + Foreground, resolves multi-app conflicts
     * using the highest performance hierarchy, and reverts to Global Baseline when all configured
     * apps are closed & removed from Recents.
     */
    private fun reevaluatePerAppHierarchy(foregroundPkg: String) {
        val prefs = getSharedPreferences("prefs", MODE_PRIVATE)
        if (TweakManager.isPostBootTurboActive) {
            // Strictly protect Post-Boot Fast Startup Turbo Boost for its full 90 seconds
            return
        }
        val manualStage = prefs.getInt("manual_stage_override", 0)
        if (manualStage != 0 || TweakManager.manualStageOverride != 0) {
            // Strictly protect user's manual stage override (do not switch frequencies on app transition)
            return
        }

        val turboPrefs = getSharedPreferences("game_turbo_prefs", MODE_PRIVATE)
        val games = turboPrefs.getStringSet("game_packages", emptySet()) ?: emptySet()
        


        // 1. Collect all live packages in Recent Tasks + In-Memory Active Sessions + Current Foreground
        val recentPkgs = FreezerManager.getRecentPackages(forceRefresh = true).toMutableSet()
        FreezerManager.activeSessionApps.retainAll { p ->
            recentPkgs.contains(p) || FreezerManager.isRecentlyLaunched(p, 30000L)
        }
        recentPkgs.addAll(FreezerManager.activeSessionApps)
        if (foregroundPkg.isNotBlank() && !RecentTasksManager.isIgnoredSystemPackage(foregroundPkg) && foregroundPkg != packageName) {
            recentPkgs.add(foregroundPkg)
            FreezerManager.activeSessionApps.add(foregroundPkg)
        }

        // Check if current foreground app itself has an explicit profile (user actively inside it)
        val isEligibleFg = foregroundPkg.isNotBlank() && foregroundPkg != packageName && !RecentTasksManager.isIgnoredSystemPackage(foregroundPkg)
        val isGameInForeground = isEligibleFg && games.contains(foregroundPkg)
        val isGameTurboMaster = turboPrefs.getBoolean("game_turbo_enabled", false)

        val fgConfig = if (isEligibleFg) {
            val isGame = games.contains(foregroundPkg)
            if (isGame && isGameTurboMaster) {
                PerAppManager.AppConfig(
                    mode = "Game Turbo",
                    fps = if (turboPrefs.getBoolean("game_turbo_auto_120hz", true)) "120Hz" else "Auto Switch",
                    thermal = if (turboPrefs.getBoolean("auto_thermal_enabled", false)) "Disabled" else "Default",
                    touch = "On",
                    bypassCharging = false,
                    autoDnd = false
                )
            } else {
                val directCfg = PerAppManager.getConfig(this, foregroundPkg)
                if (directCfg != null) {
                    if (isGame && directCfg.mode == "Auto" && turboPrefs.getBoolean("auto_perf_enabled", true)) {
                        directCfg.copy(mode = "Performance")
                    } else {
                        directCfg
                    }
                } else if (isGame) {
                    PerAppManager.AppConfig(
                        mode = if (turboPrefs.getBoolean("auto_perf_enabled", true)) "Performance" else "Auto",
                        fps = "Auto Switch",
                        thermal = if (turboPrefs.getBoolean("auto_thermal_enabled", false)) "Disabled" else "Default",
                        touch = "On",
                        bypassCharging = false,
                        autoDnd = false
                    )
                } else null
            }
        } else null

        val activeConfigs = mutableListOf<PerAppManager.AppConfig>()
        val activeRulePackages = mutableListOf<String>()

        for (pkg in recentPkgs) {
            val isGame = games.contains(pkg)
            if (pkg == foregroundPkg && isGame && isGameTurboMaster) {
                val gameConfig = PerAppManager.AppConfig(
                    mode = "Game Turbo",
                    fps = if (turboPrefs.getBoolean("game_turbo_auto_120hz", true)) "120Hz" else "Auto Switch",
                    thermal = if (turboPrefs.getBoolean("auto_thermal_enabled", false)) "Disabled" else "Default",
                    touch = "On",
                    bypassCharging = false,
                    autoDnd = false
                )
                activeConfigs.add(gameConfig)
                activeRulePackages.add(pkg)
            } else {
                val cfg = PerAppManager.getConfig(this, pkg)
                if (cfg != null) {
                    val effectiveCfg = if (isGame && cfg.mode == "Auto" && turboPrefs.getBoolean("auto_perf_enabled", true)) {
                        cfg.copy(mode = "Performance")
                    } else {
                        cfg
                    }
                    activeConfigs.add(effectiveCfg)
                    activeRulePackages.add(pkg)
                } else if (isGame) {
                    val gameConfig = PerAppManager.AppConfig(
                        mode = if (turboPrefs.getBoolean("auto_perf_enabled", true)) "Performance" else "Auto",
                        fps = "Auto Switch",
                        thermal = if (turboPrefs.getBoolean("auto_thermal_enabled", false)) "Disabled" else "Default",
                        touch = "On",
                        bypassCharging = false,
                        autoDnd = false
                    )
                    activeConfigs.add(gameConfig)
                    activeRulePackages.add(pkg)
                }
            }
        }

        // 2. Resolve Highest Priority Rule:
        // When user is actively inside a configured app, its direct config takes immediate focus.
        // When user leaves to Phone Control, Launcher, or an unconfigured app, the highest priority rule from active Recents apps takes over!
        val mergedConfig = if (fgConfig != null) {
            fgConfig
        } else {
            PerAppManager.mergeConfigs(activeConfigs)
        }

        if (mergedConfig != null) {
            val configChanged = mergedConfig != activePerAppMergedConfig || !isPerAppActive
            if (configChanged) {
                Log.d("AutoTweak", "⚡ Per-App Hierarchy Applied: Mode=${mergedConfig.mode}, FPS=${mergedConfig.fps}, Thermal=${mergedConfig.thermal}, Touch=${mergedConfig.touch}, Bypass=${mergedConfig.bypassCharging}, DND=${mergedConfig.autoDnd}. Active Configured Apps in Recents: $activeRulePackages")
                lastAiMode = ""
                
                if (mergedConfig.mode == "Game Turbo") {
                    GameTurboManager.applyGameTurbo(this, true)
                } else {
                    if (GameTurboManager.isGameTurboActive) {
                        GameTurboManager.applyGameTurbo(this, false)
                    }
                    if (mergedConfig.mode == "Custom") {
                        TweakManager.applyCustomAppProfile(
                            mergedConfig.customLittleMin,
                            mergedConfig.customLittleMax,
                            mergedConfig.customBigMin,
                            mergedConfig.customBigMax,
                            mergedConfig.customGovernor
                        )
                    } else if (mergedConfig.mode != "Auto") {
                        TweakManager.applyGlobalMode(mergedConfig.mode)
                    }
                }
                if (mergedConfig.fps != "Auto Switch") {
                    TweakManager.setRefreshRate(mergedConfig.fps)
                }
                if (mergedConfig.thermal == "Disabled") {
                    ThermalManager.setThrottlingEnabled(false)
                } else {
                    val isThrottlingDisabled = prefs.getBoolean("disable_throttling", false)
                    ThermalManager.setThrottlingEnabled(!isThrottlingDisabled)
                }
                if (mergedConfig.touch == "On") {
                    TweakManager.applyInputBoost(true)
                }

                // Process Priority for games & performance apps (revert packages no longer prioritized)
                val newProcPkgs = mutableSetOf<String>()
                val newNetPkgs = mutableSetOf<String>()
                for (p in activeRulePackages) {
                    if (mergedConfig.mode == "Performance" || games.contains(p)) {
                        newProcPkgs.add(p)
                    }
                    if (games.contains(p) && turboPrefs.getBoolean("auto_ping_enabled", true)) {
                        newNetPkgs.add(p)
                    }
                }
                val staleProc = prioritizedProcessPackages.toSet() - newProcPkgs
                for (p in staleProc) {
                    TweakManager.applyProcessPriority(p, false)
                    prioritizedProcessPackages.remove(p)
                }
                val staleNet = prioritizedNetworkPackages.toSet() - newNetPkgs
                for (p in staleNet) {
                    TweakManager.setNetworkPriority(this, p, false)
                    prioritizedNetworkPackages.remove(p)
                }
                for (p in newProcPkgs) {
                    TweakManager.applyProcessPriority(p, true)
                    prioritizedProcessPackages.add(p)
                }
                for (p in newNetPkgs) {
                    TweakManager.setNetworkPriority(this, p, true)
                    prioritizedNetworkPackages.add(p)
                }

                // Automation: Auto Bypass Charging
                if (mergedConfig.bypassCharging) {
                    BatteryManager.setBypassCharging(this, true)
                    isPerAppBypassActive = true
                } else if (isPerAppBypassActive) {
                    val savedBypass = prefs.getBoolean("battery_bypass_charging", false)
                    BatteryManager.setBypassCharging(this, savedBypass)
                    isPerAppBypassActive = false
                }

                // Automation: Gaming DND
                if (mergedConfig.autoDnd) {
                    ShellUtils.fastCmd("cmd notification set_zen_mode 1")
                    isPerAppDndActive = true
                } else if (isPerAppDndActive) {
                    ShellUtils.fastCmd("cmd notification set_zen_mode 0")
                    isPerAppDndActive = false
                }

                activePerAppMergedConfig = mergedConfig
                isPerAppActive = true
                isGameTurboActive = activeRulePackages.any { games.contains(it) }

                val dominantPkg = if (fgConfig != null) {
                    foregroundPkg
                } else {
                    activeRulePackages.maxByOrNull { pkg ->
                        val cfg = PerAppManager.getConfig(this, pkg)
                        PerAppManager.getModePriority(cfg?.mode ?: "")
                    } ?: activeRulePackages.firstOrNull() ?: ""
                }
                prefs.edit()
                    .putString("active_per_app_mode", mergedConfig.mode)
                    .putString("active_per_app_pkg", dominantPkg)
                    .apply()
                sendSafeUiUpdate()
                ModeControlTileService.updateTile(this)
            }

            // Dynamic Load-Aware Scaling for Streaming Mode (950MHz -> 1100MHz -> 1200MHz)
            if (mergedConfig.mode == "Streaming") {
                val currentLoad = calculateAppAiLoad(foregroundPkg)
                TweakManager.applyStreamingDynamic(currentLoad)
            }
        } else {
            // NO configured apps in Recents or Foreground -> REVERT TO GLOBAL BASELINE!
            val wasPerApp = isPerAppActive || isGameTurboActive || activePerAppMergedConfig != null || GameTurboManager.isGameTurboActive || prefs.contains("active_per_app_mode")
            if (wasPerApp) {
                Log.d("AutoTweak", "⚡ All configured apps closed & removed from Recents -> Instant Revert to Global Mode")
                if (GameTurboManager.isGameTurboActive) {
                    GameTurboManager.applyGameTurbo(this, false)
                }
                activePerAppMergedConfig = null
                isPerAppActive = false
                isGameTurboActive = false
                lastAiMode = "" // Force AI Engine to re-evaluate and apply hardware frequencies

                prefs.edit()
                    .remove("active_per_app_mode")
                    .remove("active_per_app_pkg")
                    .apply()
                sendSafeUiUpdate()
                ModeControlTileService.updateTile(this)

                // Restore user's saved thermal throttling preference
                val isThrottlingDisabled = prefs.getBoolean("disable_throttling", false)
                ThermalManager.setThrottlingEnabled(!isThrottlingDisabled)

                // Restore user's saved refresh rate
                val savedHzKey = prefs.getString("screen_refresh", "rbHzDynamic")
                val targetRate = when (savedHzKey) {
                    "rbHz120" -> "120Hz"
                    "rbHz90" -> "90Hz"
                    "rbHz60" -> "60Hz"
                    else -> "Default"
                }
                TweakManager.setRefreshRate(targetRate)

                // Atomically restore Bypass Charging
                if (isPerAppBypassActive) {
                    val savedBypass = prefs.getBoolean("battery_bypass_charging", false)
                    BatteryManager.setBypassCharging(this, savedBypass)
                    isPerAppBypassActive = false
                }

                // Revert Process Priority & Network Priority granted during Per-App profile
                for (p in prioritizedProcessPackages.toSet()) {
                    TweakManager.applyProcessPriority(p, false)
                }
                prioritizedProcessPackages.clear()
                for (p in prioritizedNetworkPackages.toSet()) {
                    TweakManager.setNetworkPriority(this, p, false)
                }
                prioritizedNetworkPackages.clear()

                // Restore Gaming DND
                if (isPerAppDndActive) {
                    ShellUtils.fastCmd("cmd notification set_zen_mode 0")
                    isPerAppDndActive = false
                }
            }

            if (!isPerAppActive && activePerAppMergedConfig == null) {
                val savedModeKey = prefs.getString("selected_mode", "rbBalance") ?: "rbBalance"
                when (savedModeKey) {
                    "rbPowerSaver" -> if (wasPerApp) TweakManager.applyGlobalMode("Power Saver")
                    "rbPerformance" -> if (wasPerApp) TweakManager.applyGlobalMode("Performance")
                    "rbStreaming" -> if (wasPerApp) TweakManager.applyGlobalMode("Streaming")
                    "rbAutomatic" -> {
                        val focus = prefs.getString("selected_focus", "rbFocusDaily") ?: "rbFocusDaily"
                        val load = calculateAppAiLoad(foregroundPkg)
                        applyAiTweak(load, focus)
                        aiTickerHandler?.post { if (!isServiceDestroyed) startAiTicker() }
                    }
                    else -> if (wasPerApp) TweakManager.applyGlobalMode("Balance")
                }
            }
        }

        // 3. Smart Event-Driven Studio DSP Routing & Background Audio Guard
        updateStudioDspRouting(foregroundPkg)
    }

    /**
     * Smart Event-Driven Studio DSP Engine Controller.
     * Evaluates output route (Headphones Only) and playback context (Targeted Apps Only),
     * ensuring DSP remains 100% active for background music players (Spotify/YT Music)
     * while putting hardware DSP to true sleep (0% CPU, enabled=false) when unlisted apps play or audio stops.
     */
    private fun updateStudioDspRouting(foregroundPkg: String = lastForegroundApp) {
        if (!PowerampPresetManager.isMasterEnabled(this)) {
            StudioDspManager.setMasterEnabled(this, false)
            return
        }

        // 1. Output Device Check: Headphones Only Mode
        val isHeadphonesOnly = PowerampPresetManager.isHeadphonesOnlyMode(this)
        val currentOutput = StudioDspManager.getCurrentAudioOutputType(this)
        val isSpeaker = currentOutput == PowerampPresetManager.AudioOutputType.SPEAKER

        if (isHeadphonesOnly && isSpeaker) {
            if (!StudioDspManager.isBypassed()) {
                Log.d("AutoTweak", "🎧 Headphones Only Mode active & Phone Speaker in use -> DSP Sleep (Bypass)")
                StudioDspManager.setBypass(this, true)
            }
            return
        }

        // 2. Targeted Apps Only Mode Check
        val isTargetAppsOnly = PowerampPresetManager.isTargetAppsOnlyMode(this)
        val activeAudioPkgs = FreezerManager.getActivePlayingAudioPackages(this)
        val isMusicPlaying = audioManager?.isMusicActive == true || activeAudioPkgs.isNotEmpty()

        if (isTargetAppsOnly) {
            val targetedRules = PowerampPresetManager.getAllAppPresets(this)
            val perAppConfigs = PerAppManager.getAllConfigs(this)
            val targetedPkgs = (targetedRules.keys + perAppConfigs.keys.filter { pkg ->
                val cfg = PerAppManager.getConfig(this, pkg)
                val p = cfg?.eqPreset
                !p.isNullOrBlank() && p != "Default" && p != "Default (System)"
            }).toSet()

            // Check if any active audio playing package is a targeted app (Foreground or Background)
            val prevPlayingTarget = activeAudioPlayingPkg?.takeIf { targetedPkgs.contains(it) }
            val playingTargetPkg = activeAudioPkgs.firstOrNull { targetedPkgs.contains(it) }
                ?: if (isMusicPlaying) prevPlayingTarget else null

            if (playingTargetPkg != null) {
                // Background or foreground targeted player is streaming audio!
                val presetName = PowerampPresetManager.getAppPreset(this, playingTargetPkg)
                    ?: PerAppManager.getConfig(this, playingTargetPkg)?.eqPreset
                    ?: PowerampPresetManager.getActivePresetName(this)

                val stateChanged = StudioDspManager.getActiveTargetAppPkg() != playingTargetPkg
                StudioDspManager.setActiveTargetApp(playingTargetPkg, presetName)
                StudioDspManager.setBypass(this, false)
                StudioDspManager.resumeDsp(this)

                if (!presetName.isNullOrBlank() && activePerAppEqPreset != presetName) {
                    Log.d("AutoTweak", "🎯 Targeted Audio Player Active ($playingTargetPkg) -> EQ Preset: $presetName")
                    StudioDspManager.applyPresetByName(this, presetName)
                    activePerAppEqPreset = presetName
                    activeAudioPlayingPkg = playingTargetPkg
                }
                if (stateChanged) {
                    sendBroadcast(Intent("com.example.phonecontrol.UPDATE_UI").setPackage(packageName))
                }
                return
            } else if (targetedPkgs.contains(foregroundPkg) && isMusicPlaying) {
                // Foreground app is targeted and playing audio
                val presetName = PowerampPresetManager.getAppPreset(this, foregroundPkg)
                    ?: PerAppManager.getConfig(this, foregroundPkg)?.eqPreset
                    ?: PowerampPresetManager.getActivePresetName(this)

                val stateChanged = StudioDspManager.getActiveTargetAppPkg() != foregroundPkg
                StudioDspManager.setActiveTargetApp(foregroundPkg, presetName)
                StudioDspManager.setBypass(this, false)
                StudioDspManager.resumeDsp(this)

                if (!presetName.isNullOrBlank() && activePerAppEqPreset != presetName) {
                    Log.d("AutoTweak", "🎯 Foreground Targeted App ($foregroundPkg) -> EQ Preset: $presetName")
                    StudioDspManager.applyPresetByName(this, presetName)
                    activePerAppEqPreset = presetName
                    activeAudioPlayingPkg = foregroundPkg
                }
                if (stateChanged) {
                    sendBroadcast(Intent("com.example.phonecontrol.UPDATE_UI").setPackage(packageName))
                }
                return
            } else {
                // Check if music is still actually active in the system before sleeping DSP
                if (isMusicPlaying && prevPlayingTarget != null) {
                    // Audio is still actively streaming (e.g. YouTube in PiP/background during track transition or notification ducking)
                    Log.d("AutoTweak", "🎯 Guarding active targeted playback ($prevPlayingTarget) during audio flux")
                    StudioDspManager.resumeDsp(this)
                    return
                }

                // Neither actively playing audio is from a targeted app nor is foreground app targeted with audio
                // Put DSP hardware into TRUE SLEEP (0% CPU, 0 battery drain)
                val wasActive = StudioDspManager.getActiveTargetAppPkg() != null
                Log.d("AutoTweak", "🎯 Targeted Apps Mode -> No targeted player streaming -> DSP SLEEP (0% CPU)")
                StudioDspManager.setActiveTargetApp(null, null)
                StudioDspManager.setBypass(this, true)
                StudioDspManager.pauseDsp()
                activePerAppEqPreset = null
                activeAudioPlayingPkg = null
                if (wasActive) {
                    sendBroadcast(Intent("com.example.phonecontrol.UPDATE_UI").setPackage(packageName))
                }
                return
            }
        }

        // 3. Normal Global Mode (Targeted Apps Only is OFF)
        StudioDspManager.setBypass(this, false)

        val isEligibleFg = foregroundPkg.isNotBlank() && foregroundPkg != packageName && !RecentTasksManager.isIgnoredSystemPackage(foregroundPkg)
        val fgEqPreset = if (isEligibleFg) {
            PowerampPresetManager.getAppPreset(this, foregroundPkg)
                ?: PerAppManager.getConfig(this, foregroundPkg)?.eqPreset?.takeIf { it.isNotBlank() && it != "Default" && it != "Default (System)" }
        } else null

        if (isMusicPlaying) {
            StudioDspManager.resumeDsp(this)
            val isFgPlayingAudio = activeAudioPkgs.contains(foregroundPkg)
            if (isFgPlayingAudio) {
                if (fgEqPreset != null && fgEqPreset != activePerAppEqPreset) {
                    Log.d("AutoTweak", "🎧 Foreground Audio App $foregroundPkg -> Switching EQ Preset to: $fgEqPreset")
                    StudioDspManager.applyPresetByName(this, fgEqPreset)
                    activePerAppEqPreset = fgEqPreset
                    activeAudioPlayingPkg = foregroundPkg
                } else if (fgEqPreset == null && activePerAppEqPreset != null && activeAudioPlayingPkg != foregroundPkg) {
                    Log.d("AutoTweak", "🎧 Foreground Audio App $foregroundPkg has no custom EQ -> Restoring default preset")
                    StudioDspManager.restoreDefaultOutputPreset(this)
                    activePerAppEqPreset = null
                    activeAudioPlayingPkg = foregroundPkg
                }
            } else {
                // Background music playing while foreground app is doing non-audio tasks (e.g. WhatsApp, Browser)
                val bgPlayingPkg = activeAudioPkgs.firstOrNull() ?: activeAudioPlayingPkg
                if (bgPlayingPkg != null) {
                    val bgPreset = PowerampPresetManager.getAppPreset(this, bgPlayingPkg)
                        ?: PerAppManager.getConfig(this, bgPlayingPkg)?.eqPreset
                    if (!bgPreset.isNullOrBlank() && bgPreset != "Default" && bgPreset != "Default (System)") {
                        if (activePerAppEqPreset != bgPreset) {
                            Log.d("AutoTweak", "🎧 Guarding background audio ($bgPlayingPkg) -> Applying EQ: $bgPreset")
                            StudioDspManager.applyPresetByName(this, bgPreset)
                            activePerAppEqPreset = bgPreset
                            activeAudioPlayingPkg = bgPlayingPkg
                        }
                    }
                }
            }
        } else {
            if (fgEqPreset != null) {
                if (fgEqPreset != activePerAppEqPreset) {
                    Log.d("AutoTweak", "🎧 Foreground App $foregroundPkg -> Applying EQ Preset: $fgEqPreset")
                    StudioDspManager.applyPresetByName(this, fgEqPreset)
                    activePerAppEqPreset = fgEqPreset
                }
            } else if (activePerAppEqPreset != null && !isEligibleFg) {
                Log.d("AutoTweak", "🎧 Returning to launcher with no audio -> Restoring default output EQ")
                StudioDspManager.restoreDefaultOutputPreset(this)
                activePerAppEqPreset = null
                activeAudioPlayingPkg = null
            }
        }
    }

    private fun startAiTicker() {
        if (isServiceDestroyed) return
        stopAiTicker()
        if (isServiceDestroyed || !isScreenOn) return
        val prefs = getSharedPreferences("prefs", MODE_PRIVATE)
        if (prefs.getString("selected_mode", "rbBalance") != "rbAutomatic") return

        aiTickerRunnable = object : Runnable {
            override fun run() {
                if (isServiceDestroyed) return
                if (isScreenOn) {
                    executeIfAlive(tweakExecutor) {
                        checkAndApplyDynamicAiTweak()
                    }
                }
                if (!isServiceDestroyed) {
                    aiTickerHandler?.postDelayed(this, 3000)
                }
            }
        }
        if (!isServiceDestroyed) {
            aiTickerHandler?.postDelayed(aiTickerRunnable!!, 3000)
        }
    }

    private fun stopAiTicker() {
        aiTickerRunnable?.let { aiTickerHandler?.removeCallbacks(it) }
        aiTickerRunnable = null
    }

    fun checkAndRecoverBootTurbo(context: Context) {
        val prefs = context.getSharedPreferences("prefs", Context.MODE_PRIVATE)
        val wasActive = prefs.getBoolean("is_post_boot_turbo_active", false)
        val expiryTime = prefs.getLong("post_boot_turbo_expiry", 0L)
        if (wasActive) {
            val now = System.currentTimeMillis()
            if (now >= expiryTime) {
                revertBootTurbo(context)
            } else {
                val remaining = expiryTime - now
                bootTurboHandler.postDelayed({
                    if (!isServiceDestroyed) {
                        revertBootTurbo(context)
                    }
                }, remaining)
            }
        }
    }

    fun revertBootTurbo(context: Context) {
        val prefs = context.getSharedPreferences("prefs", Context.MODE_PRIVATE)
        prefs.edit()
            .putBoolean("is_post_boot_turbo_active", false)
            .remove("post_boot_turbo_expiry")
            .apply()

        TweakManager.isPostBootTurboActive = false
        val savedModeKey = prefs.getString("post_boot_saved_mode", null)
            ?: prefs.getString("selected_mode", "rbAutomatic")
            ?: "rbAutomatic"
        prefs.edit().remove("post_boot_saved_mode").apply()

        Log.d("AutoTweak", "Post-Boot Turbo expired. Reverting to saved mode: $savedModeKey")
        if (savedModeKey == "rbAutomatic") {
            val focus = prefs.getString("selected_focus", "rbFocusDaily") ?: "rbFocusDaily"
            TweakManager.applyGlobalMode("AI_Daily")
            val intentAi = Intent(context, AutoTweakService::class.java).apply {
                action = "com.example.phonecontrol.ACTION_AI_TICK"
                putExtra("load", 10)
            }
            try { context.startService(intentAi) } catch (_: Exception) {}
        } else {
            val activeMode = when (savedModeKey) {
                "rbPowerSaver" -> "Power Saver"
                "rbPerformance" -> "Performance"
                "rbStreaming" -> "Streaming"
                else -> "Balance"
            }
            TweakManager.applyGlobalMode(activeMode)
        }
        ModeControlTileService.updateTile(context)
        QuickFreezeTileService.updateTile(context)
        BackupManager.checkAndRunScheduledAutoBackup(context)
        context.sendBroadcast(Intent("com.example.phonecontrol.UPDATE_UI").setPackage(context.packageName))
    }

    private fun checkAndApplyDynamicAiTweak() {
        val prefs = getSharedPreferences("prefs", MODE_PRIVATE)
        if (prefs.getString("selected_mode", "rbBalance") != "rbAutomatic") {
            aiTickerHandler?.post { stopAiTicker() }
            return
        }
        if (isPerAppActive || activePerAppMergedConfig != null) return
        if (prefs.getInt("manual_stage_override", 0) != 0 || TweakManager.manualStageOverride != 0) return
        if (TweakManager.isPostBootTurboActive) return

        val liveCpuUsage = readCurrentCpuUsage()
        val focus = prefs.getString("selected_focus", "rbFocusDaily") ?: "rbFocusDaily"
        applyAiTweak(liveCpuUsage, focus)
    }

    private fun readCurrentCpuUsage(): Int {
        return try {
            val reader = java.io.BufferedReader(java.io.FileReader("/proc/stat"))
            val line = reader.readLine()
            reader.close()
            if (line != null && line.startsWith("cpu ")) {
                val parts = line.trim().split("\\s+".toRegex())
                if (parts.size >= 5) {
                    val user = parts[1].toLong()
                    val nice = parts[2].toLong()
                    val system = parts[3].toLong()
                    val idle = parts[4].toLong()
                    val iowait = if (parts.size > 5) parts[5].toLong() else 0L
                    val irq = if (parts.size > 6) parts[6].toLong() else 0L
                    val softirq = if (parts.size > 7) parts[7].toLong() else 0L

                    val total = user + nice + system + idle + iowait + irq + softirq
                    val active = total - (idle + iowait)

                    val totalDelta = total - lastServiceCpuTotal
                    val activeDelta = active - (lastServiceCpuTotal - lastServiceCpuIdle)

                    lastServiceCpuTotal = total
                    lastServiceCpuIdle = idle + iowait

                    if (totalDelta > 0 && activeDelta >= 0) {
                        (activeDelta * 100 / totalDelta).toInt().coerceIn(0, 100)
                    } else 0
                } else 0
            } else 0
        } catch (e: Exception) {
            0
        }
    }

    private fun applyAiTweak(load: Int, focus: String) {
        val prefs = getSharedPreferences("prefs", MODE_PRIVATE)
        if (TweakManager.isPostBootTurboActive) {
            // Strictly protect Post-Boot Fast Startup Turbo Boost for its full 90 seconds
            return
        }
        val manualStage = prefs.getInt("manual_stage_override", 0)
        if (manualStage != 0 || TweakManager.manualStageOverride != 0) {
            // Respect Test Lab Manual Stage Override 100% (Do not overwrite user test locks)
            return
        }
        if (isPerAppActive || activePerAppMergedConfig != null) {
            // Strictly protect active Per-App hierarchy while configured apps remain in Recents!
            return
        }

        val adjustedLoad = if (isFloatingWindowActive && load < 50) {
            if (load > 25) 25 else load 
        } else {
            load
        }

        val targetMode = if (!isScreenOn) {
            "AI_Sleeping"
        } else if (isVideoCallActive()) {
            "AI_VideoCall"
        } else {
            when (focus) {
                "rbFocusBattery" -> {
                    // Battery Saver Focus: 4-Stage Progressive Dynamic EAS Ladder
                    // Stage 1 (0-35% load): 650M -> 850M -> 950M (Big Cores 400MHz Sleep)
                    // Stage 2 (35-70% load): Pure 6-Core Fluid up to 2.0GHz (Big Cores 400MHz Sleep)
                    // Stage 3 (70-90% load): Dual-Cluster Compute (2.0GHz Little + 1.5GHz Big)
                    // Stage 4 (>90% load): Extreme Turbo Unleashed (2.0GHz Little + 2.8GHz Big Turbo)
                    when {
                        adjustedLoad > 90 -> "AI_Extreme"
                        adjustedLoad > 70 -> "AI_Boost"
                        adjustedLoad > 40 -> "AI_Daily"
                        adjustedLoad > 25 -> "AI_Eco950"
                        adjustedLoad > 14 -> "AI_Eco850"
                        else -> "AI_Eco650"
                    }
                }
                "rbFocusDaily" -> {
                    // Daily Usage Focus: Smart balance between speed and battery
                    when {
                        adjustedLoad > 85 -> "AI_Extreme"
                        adjustedLoad > 60 -> "AI_Boost"
                        adjustedLoad > 18 -> "AI_Daily"
                        adjustedLoad > 8 -> "AI_Eco850"
                        else -> "AI_Eco650"
                    }
                }
                "rbFocusMultitasking" -> {
                    // Multitasking Focus: Instant Stage 2 & 3 throughput with idle saver
                    when {
                        adjustedLoad > 75 -> "AI_Extreme"
                        adjustedLoad > 45 -> "AI_Boost"
                        adjustedLoad > 12 -> "AI_Daily"
                        else -> "AI_Eco850"
                    }
                }
                else -> "AI_Daily"
            }
        }

        if (targetMode != lastAiMode) {
            TweakManager.applyGlobalMode(targetMode)
            
            if (isFloatingWindowActive && adjustedLoad < 50 && (targetMode == "AI_Daily" || targetMode == "AI_Sleeping" || targetMode.startsWith("AI_Eco"))) {
                Log.d("AutoTweak", "Floating Active - Enforcing 6-Core Efficiency Priority")
                TweakManager.setClusterParking(true) 
            }

            lastAiMode = targetMode
            
            val displayLabel = when(targetMode) {
                "AI_Sleeping" -> "AI: Sleeping"
                "AI_VideoCall" -> "AI: Video Call (950M Lock)"
                "AI_Eco650", "AI_EcoActive" -> "AI: Battery Eco (650M)"
                "AI_Eco850" -> "AI: Battery Fluid (850M)"
                "AI_Eco950" -> "AI: Battery Burst (950M)"
                "AI_Daily" -> "AI: Daily Fluent"
                "AI_Boost" -> "AI: Multi-Boost"
                "AI_Extreme" -> "AI: Extreme Turbo"
                else -> "AI: Active"
            }
            getSharedPreferences("prefs", MODE_PRIVATE).edit().putString("active_ai_label", displayLabel).apply()
            sendSafeUiUpdate()
            ModeControlTileService.updateTile(this)
        }
    }

    private fun onScreenOff(prefs: android.content.SharedPreferences) {
        isScreenOn = false
        isWakeupBoosting = false
        stopAiTicker()
        
        Log.d("AutoTweak", "Screen OFF Event - Transitioning to Deep Sleep (Async)")
        ShellUtils.fastCmd("echo 'off' > /data/local/tmp/pc_screen")

        val superDozePrefs = getSharedPreferences("super_doze_prefs", MODE_PRIVATE)
        val isSuperDoze = prefs.getBoolean("super_doze_enabled", false)
        val isForceDoze = prefs.getBoolean("batt_force_doze_enabled", false)
        val alreadySaved = prefs.getBoolean("screen_off_state_saved", false)

        // 1. Core Parking
        if (isSuperDoze && superDozePrefs.getBoolean("deep_parking_enabled", true)) {
            TweakManager.setClusterParking(true, deep = true)
        } else if (prefs.getBoolean("core_parking_enabled", false)) {
            TweakManager.setClusterParking(true, deep = false)
        }

        // 2. Guarantee Whitelist & Accessibility Exemption (Evaluated first to protect real-time push apps)
        val allSafeApps = MultitaskingManager.getUserWhitelist(this@AutoTweakService) + MultitaskingManager.protectedApps
        for (pkg in allSafeApps) {
            MultitaskingManager.grantFullExemption(pkg, this@AutoTweakService)
        }

        // 3. Super Doze & Sync Logic with Whitelist Notification Guard
        if (isSuperDoze || isForceDoze) {
            val isSyncCutoffConfigured = superDozePrefs.getBoolean("sync_off_enabled", false)
            val hasWhitelistedMessagingApp = allSafeApps.any { pkg ->
                pkg.contains("whatsapp") || pkg.contains("telegram") || pkg.contains("signal") ||
                pkg.contains("gmail") || pkg.contains("discord") || pkg.contains("talk") ||
                pkg == "com.whatsapp"
            }
            if (isSuperDoze && isSyncCutoffConfigured && !hasWhitelistedMessagingApp) {
                val currentSync = try {
                    android.content.ContentResolver.getMasterSyncAutomatically()
                } catch (e: Exception) {
                    ShellUtils.fastCmdResult("settings get global master_sync_enabled").trim() == "1"
                }
                if (!alreadySaved) {
                    superDozePrefs.edit().putBoolean("user_saved_sync_state", currentSync).apply()
                }
                if (currentSync) {
                    ShellUtils.fastCmd("settings put global master_sync_enabled 0")
                }
            } else {
                // If any messaging app is in whitelist or sync cutoff is off, strictly keep Master Sync active!
                ShellUtils.fastCmd("settings put global master_sync_enabled 1")
            }
            if (isSuperDoze && superDozePrefs.getBoolean("radio_off_enabled", false)) {
                val currentData = ShellUtils.runAsRoot("settings get global mobile_data").output.trim() == "1"
                if (!alreadySaved) {
                    superDozePrefs.edit().putBoolean("user_saved_mobile_data", currentData).apply()
                }
                if (currentData) {
                    ShellUtils.fastCmd("svc data disable")
                }
            }
        }

        // Disable Nothing OS sleep standby optimization cutoff so cellular/Wi-Fi radio is never suspended overnight
        ShellUtils.fastCmd("settings put system power_sleep_tight_activated 0 2>/dev/null")

        // 4. Block Kernel Wakelocks
        TweakManager.applyWakelockBlocker(true)

        // 5. Sensor Logic
        val killSensorsActive = prefs.getBoolean("battery_kill_sensors", false)
        val privacySensorsActive = prefs.getBoolean("battery_privacy_sensors", false)
        val indivBlockActive = prefs.getBoolean(DaemonManager.PREF_BLOCK_GYRO, false) || 
                              prefs.getBoolean("block_mag", false) || 
                              prefs.getBoolean("block_light", false) || 
                              prefs.getBoolean("block_motion", false)

        if (killSensorsActive || privacySensorsActive || indivBlockActive) {
            SensorManager.setSensorsEnabled(this@AutoTweakService, false)
        }

        // 🛡️ DYNAMIC PRIVACY GUARD: Lock all guarded apps on Screen OFF
        DynamicPrivacyManager.onScreenOff(this@AutoTweakService)

        // 6. GPS Auto-Saver on Screen OFF with State Preservation
        if (prefs.getBoolean("gps_auto_saver_enabled", false)) {
            val currentLocMode = TweakManager.getLocationMode(this@AutoTweakService)
            if (!alreadySaved) {
                prefs.edit().putInt("user_saved_location_mode", currentLocMode).apply()
            }
            if (currentLocMode != 0) {
                TweakManager.setLocationMode(0)
            }
        }

        if (!alreadySaved) {
            prefs.edit().putBoolean("screen_off_state_saved", true).apply()
        }

        // 7. Standby Guard
        if (prefs.getBoolean("standby_guard_active", false) || prefs.getBoolean("standby_guard_enabled", false)) {
            val result = ShellUtils.runAsRoot("pm list packages -3 | cut -d ':' -f2")
            if (result.isSuccess) {
                val packages = result.output.split("\n").map { it.trim() }.filter { it.isNotBlank() }

                for (pkg in packages) {
                    if (!allSafeApps.contains(pkg)) {
                        ShellUtils.fastCmd("am set-standby-bucket $pkg restricted 2>/dev/null")
                    } else {
                        ShellUtils.fastCmd("am set-standby-bucket $pkg active 2>/dev/null")
                    }
                }
            }
        }

        // 8. Auto Hibernation on Screen OFF (Targeted Media Guard & Smart Delay)
        if (FreezerManager.isAutoFreezeEnabled(this@AutoTweakService)) {
            val delaySeconds = FreezerManager.getAutoFreezeDelaySeconds(this@AutoTweakService)
            if (delaySeconds > 0) {
                scheduleScreenOffFreeze(delaySeconds, allSafeApps)
            } else {
                executeScreenOffFreeze(allSafeApps)
            }
        }

        // 9. Zero-Drain Deep Sleep Profile (480MHz Hardware Minimum Floor)
        // Strictly applies to ALL modes (Manual Stages, Manual Profiles & AI Engine)
        lastAiMode = "AI_Sleeping"
        TweakManager.applyScreenOffSleep()
    }

    private fun scheduleScreenOffFreeze(delaySeconds: Int, allSafeApps: Set<String>) {
        cancelScreenOffFreeze()
        val runnable = Runnable {
            if (!isScreenOn) {
                Log.d("AutoTweak", "⏳ Freeze Delay (${delaySeconds}s) Expired -> Executing Screen-Off Freeze")
                executeScreenOffFreeze(allSafeApps)
            }
        }
        screenOffFreezeJob = runnable
        screenOffHandler.postDelayed(runnable, delaySeconds * 1000L)
        Log.d("AutoTweak", "⏳ Scheduled Screen-Off Freeze in $delaySeconds seconds")
    }

    private fun cancelScreenOffFreeze() {
        screenOffFreezeJob?.let {
            screenOffHandler.removeCallbacks(it)
            screenOffFreezeJob = null
            Log.d("AutoTweak", "🛑 Cancelled Screen-Off Freeze (Screen Active)")
        }
    }

    private fun executeScreenOffFreeze(allSafeApps: Set<String>) {
        executeIfAlive(freezerExecutor) {
            val frozenApps = FreezerManager.getFrozenApps(this@AutoTweakService) + FreezerManager.getSpecialFreezeApps(this@AutoTweakService)
            val activeAudioApps = FreezerManager.getActivePlayingAudioPackages(this@AutoTweakService)

            // Screen is OFF: Retain apps that are active in Recents, remove closed ones
            FreezerManager.activeSessionApps.retainAll(RecentTasksManager.getLiveRecentPackages(forceRefresh = false))

            for (entry in frozenApps) {
                val (pkg, userId) = FreezerManager.parsePackageKey(entry)
                // If app is currently alive in Recents, do NOT kill it! Restrict standby bucket for battery savings only.
                if (RecentTasksManager.isAppInRecents(pkg)) {
                    ShellUtils.fastCmd("am set-standby-bucket --user $userId '$pkg' restricted 2>/dev/null; am set-standby-bucket '$pkg' restricted 2>/dev/null")
                    continue
                }

                val isSpecial = FreezerManager.isSpecialFreeze(this@AutoTweakService, entry)
                val isFgsImmune = FreezerManager.isFgsImmunityEnabled(this@AutoTweakService, entry)

                // 🛡️ Smart FGS Guard: If app is actively downloading in background with screen OFF, ONLY exempt if it has FGS immunity!
                if (!isSpecial && isFgsImmune && RecentTasksManager.hasActiveForegroundTask(pkg)) {
                    Log.d("AutoTweak", "🛡️ Smart FGS Guard: Exempting active downloader '$entry' with FGS immunity from Screen-Off freeze")
                    continue
                }

                // EXEMPT ONLY the active music player; hibernate all other apps immediately!
                if (!allSafeApps.contains(entry) && !allSafeApps.contains(pkg) && !activeAudioApps.contains(pkg)) {
                    FreezerManager.freezeApp(this@AutoTweakService, entry, force = true, isExplicitDismiss = true)
                } else if (activeAudioApps.contains(pkg)) {
                    Log.d("AutoTweak", "🎵 Smart Media Guard: Exempting active music app '$entry' from Screen-Off freeze")
                }
            }

            SpecialFreezerWidgetProvider.updateAllWidgets(this@AutoTweakService)
            FreezerWidgetProvider.updateAllWidgets(this@AutoTweakService)
        }
    }

    private fun onScreenOn(prefs: android.content.SharedPreferences) {
        isScreenOn = true
        cancelScreenOffFreeze()
        
        Log.d("AutoTweak", "Screen ON Event - Instant 0ms Async Wakeup")
        ShellUtils.fastCmd("echo 'on' > /data/local/tmp/pc_screen; dumpsys deviceidle unforce 2>/dev/null; cmd deviceidle unforce 2>/dev/null")

        // 1. Instant 0ms Atomic Wakeup Boost (Unpark cores, 3.5s MediaTek GED GPU boost, schedutil ramp)
        TweakManager.triggerTemporaryWakeupBoost()

        // 🛡️ DYNAMIC PRIVACY GUARD: Restore foreground app permissions on Screen ON
        DynamicPrivacyManager.onScreenOn(this@AutoTweakService, lastForegroundApp)

        // 2. Force reset lastAiMode so active screen-on mode is 100% guaranteed to apply immediately
        lastAiMode = ""

        val manualStage = prefs.getInt("manual_stage_override", 0)
        if (manualStage != 0) {
            // Strictly re-enforce user's Test Lab Stage lock without overwriting governors
            TweakManager.manualStageOverride = manualStage
            TweakManager.applyRawStageScript(manualStage)
        } else {
            TweakManager.setClusterParking(false, deep = true)

            // 3. Restore Operation Mode immediately (Clears 480MHz and applies active mode)
            val savedMode = prefs.getString("selected_mode", "rbBalance")
            when (savedMode) {
                "rbPowerSaver" -> TweakManager.applyGlobalMode("Power Saver")
                "rbPerformance" -> TweakManager.applyGlobalMode("Performance")
                "rbStreaming" -> TweakManager.applyGlobalMode("Streaming")
                "rbAutomatic" -> {
                    val focus = prefs.getString("selected_focus", "rbFocusDaily") ?: "rbFocusDaily"
                    val load = calculateAppAiLoad(lastForegroundApp)
                    applyAiTweak(load, focus)
                    startAiTicker()
                }
                else -> TweakManager.applyGlobalMode("Balance")
            }
        }

        val superDozePrefs = getSharedPreferences("super_doze_prefs", MODE_PRIVATE)
        val isSuperDoze = prefs.getBoolean("super_doze_enabled", false)

        if (isSuperDoze) {
            // Unconditionally ensure Master Sync is active
            ShellUtils.fastCmd("settings put global master_sync_enabled 1")
            if (superDozePrefs.getBoolean("radio_off_enabled", false)) {
                val savedData = superDozePrefs.getBoolean("user_saved_mobile_data", false)
                if (savedData) {
                    ShellUtils.fastCmd("svc data enable")
                }
            }
        }

        // GPS Auto-Saver Restore with State Preservation
        if (prefs.getBoolean("gps_auto_saver_enabled", false)) {
            val savedLocMode = prefs.getInt("user_saved_location_mode", 0)
            if (savedLocMode != 0) {
                TweakManager.setLocationMode(savedLocMode)
            }
        }

        val indivBlockActive = prefs.getBoolean(DaemonManager.PREF_BLOCK_GYRO, false) || 
                              prefs.getBoolean("block_mag", false) || 
                              prefs.getBoolean("block_light", false) || 
                              prefs.getBoolean("block_motion", false)
        val killSensorsActive = prefs.getBoolean("battery_kill_sensors", false)
        val privacySensorsActive = prefs.getBoolean("battery_privacy_sensors", false)

        // Only restore sensor privacy if privacy shield is NOT enabled and it was toggled off by screen-off kill
        if (!indivBlockActive && !privacySensorsActive && killSensorsActive) {
            SensorManager.setSensorsEnabled(this@AutoTweakService, true)
        }

        // Clear screen-off snapshot guard so the next real screen-off captures fresh user states
        prefs.edit()
            .putBoolean("screen_off_state_saved", false)
            .remove("user_saved_location_mode")
            .apply()
        superDozePrefs.edit()
            .remove("user_saved_mobile_data")
            .remove("user_saved_sync_state")
            .apply()

        TweakManager.applyWakelockBlocker(false)
        sendSafeUiUpdate()
    }

    override fun onDestroy() {
        isServiceDestroyed = true
        stopAiTicker()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && audioManager != null && audioPlaybackCallback != null) {
                audioManager?.unregisterAudioPlaybackCallback(audioPlaybackCallback)
            }
        } catch (e: Exception) {}
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (audioModeChangedListener as? AudioManager.OnModeChangedListener)?.let {
                    audioManager?.removeOnModeChangedListener(it)
                }
            }
            audioModeChangedListener = null
        } catch (e: Exception) {}
        try { unregisterReceiver(screenReceiver) } catch (e: Exception) {}
        try { unregisterReceiver(telephonyCallReceiver) } catch (e: Exception) {}
        try { unregisterReceiver(batteryThermalReceiver) } catch (e: Exception) {}
        try { unregisterReceiver(wifiStateReceiver) } catch (e: Exception) {}
        try { unregisterReceiver(packageReceiver) } catch (e: Exception) {}
        try { unregisterReceiver(audioRouteReceiver) } catch (e: Exception) {}
        try { connectivityManager.unregisterNetworkCallback(networkCallback) } catch (e: Exception) {}
        try { connectivityManager.unregisterNetworkCallback(defaultNetworkCallback) } catch (e: Exception) {}
        try {
            cameraManager?.unregisterAvailabilityCallback(cameraAvailabilityCallback)
        } catch (e: Exception) {}
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                appOpsManager.stopWatchingActive(opActiveListener)
            }
        } catch (e: Exception) {}
        synchronized(dnsObserverLock) {
            try {
                dnsObserver?.let { contentResolver.unregisterContentObserver(it) }
                dnsObserver = null
            } catch (e: Exception) {}
        }
        try {
            isServiceDestroyed = true
            stopAiTicker()
            aiTickerHandler?.removeCallbacksAndMessages(null)
            bootTurboHandler.removeCallbacksAndMessages(null)
            adbAutoSleepRunnable?.let { adbAutoSleepHandler.removeCallbacks(it) }
            adbAutoSleepRunnable = null
            equalizerFreezeHandler?.removeCallbacksAndMessages(null)
            screenOffHandler.removeCallbacksAndMessages(null)
        } catch (e: Exception) {}
        tweakExecutor.shutdown()
        freezerExecutor.shutdown()
        ShellUtils.closePersistentShell()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
