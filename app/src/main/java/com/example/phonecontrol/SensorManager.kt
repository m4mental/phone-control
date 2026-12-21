package com.example.phonecontrol

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.provider.Settings

object SensorManager {
    private val rotationHandler = Handler(Looper.getMainLooper())
    private var rotationRestoreRunnable: Runnable? = null
    @Volatile private var rotationGeneration = 0

    /**
     * Enables or disables system sensors globally while strictly preserving the user's Auto-Rotate preference.
     * @param enabled True to allow sensors, False to block them (Firewall mode).
     */
    fun setSensorsEnabled(context: Context, enabled: Boolean) {
        val prefs = context.getSharedPreferences("prefs", Context.MODE_PRIVATE)
        val gen = ++rotationGeneration
        rotationRestoreRunnable?.let { rotationHandler.removeCallbacks(it) }
        rotationRestoreRunnable = null
        
        // 1. Capture current user auto-rotate preference BEFORE toggling sensor privacy
        val currentRotation = try {
            Settings.System.getInt(context.contentResolver, Settings.System.ACCELEROMETER_ROTATION, 0)
        } catch (e: Exception) {
            0
        }
        
        if (!enabled) {
            // Only snapshot if not already saved (prevents overwriting saved state with 0 while blocked)
            if (!prefs.contains("user_saved_auto_rotate")) {
                prefs.edit().putInt("user_saved_auto_rotate", currentRotation).apply()
            }
        }

        val value = if (enabled) "0" else "1"
        ShellUtils.fastCmd("settings put global sensor_privacy $value")

        // 2. Strictly preserve and enforce user's exact Auto-Rotate state
        if (enabled) {
            val saved = if (prefs.contains("user_saved_auto_rotate")) {
                val s = prefs.getInt("user_saved_auto_rotate", 0)
                prefs.edit().remove("user_saved_auto_rotate").apply()
                s
            } else {
                currentRotation
            }

            // CRITICAL GUARD: If the user currently has Auto-Rotate disabled (0), NEVER flip it to 1!
            val targetRotation = if (currentRotation == 0) 0 else saved

            ShellUtils.fastCmd("settings put system accelerometer_rotation $targetRotation")
            
            // Android SensorPrivacyService asynchronously attempts to flip rotation;
            // re-enforce the user's exact preference via a cancellable Handler runnable
            val runnable = Runnable {
                rotationRestoreRunnable = null
                if (gen != rotationGeneration) return@Runnable
                ShellUtils.fastCmd("settings put system accelerometer_rotation $targetRotation")
            }
            rotationRestoreRunnable = runnable
            rotationHandler.postDelayed(runnable, 350L)
        }
    }

    /**
     * Applies individual sensor blocks based on user preferences.
     */
    fun applySensorShield(context: Context) {
        val prefs = context.getSharedPreferences("prefs", Context.MODE_PRIVATE)
        
        // 1. NFC Radio
        val blockNfc = prefs.getBoolean("block_nfc", false)
        ShellUtils.fastCmd(if (blockNfc) "svc nfc disable" else "svc nfc enable")

        // 2. Privacy Shield, Motion, Gyro, Mag, Light
        val needsPrivacy = prefs.getBoolean("battery_privacy_sensors", false) ||
                          prefs.getBoolean(DaemonManager.PREF_BLOCK_GYRO, false) || 
                          prefs.getBoolean("block_mag", false) || 
                          prefs.getBoolean("block_light", false) || 
                          prefs.getBoolean("block_motion", false)

        setSensorsEnabled(context, !needsPrivacy)
    }
}
