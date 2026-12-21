package com.example.phonecontrol

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import kotlin.concurrent.thread

/**
 * Quick Settings (QS) Tile Service to cycle between operating modes directly from Notification Shade:
 * 1-Tap Cycle: AI Auto -> Balanced -> Power Saver -> Performance -> AI Auto
 */
class ModeControlTileService : TileService() {

    companion object {
        private const val TAG = "ModeControlTile"

        fun updateTile(context: Context) {
            try {
                requestListeningState(context, ComponentName(context, ModeControlTileService::class.java))
            } catch (e: Exception) {
                Log.w(TAG, "Failed to requestListeningState: ${e.message}")
            }
        }
    }

    override fun onStartListening() {
        super.onStartListening()
        if (ShellUtils.isRootGrantedCached == false) {
            showNoRootTile()
            return
        }
        refreshTileState()

        // Asynchronously verify root to detect OTA unroot or revoked permissions
        thread {
            val hasRoot = ShellUtils.checkRootStandalone(1500, forceCheck = true)
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                if (!hasRoot) {
                    showNoRootTile()
                } else if (qsTile?.state == Tile.STATE_UNAVAILABLE) {
                    refreshTileState()
                }
            }
        }
    }

    private fun showNoRootTile() {
        val tile = qsTile ?: return
        tile.label = "Mode: No Root"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = "Root Required (OTA)"
        }
        tile.state = Tile.STATE_UNAVAILABLE
        try {
            tile.icon = Icon.createWithResource(this, R.drawable.ic_qs_mode_control)
        } catch (e: Exception) {}
        tile.updateTile()
    }

    override fun onClick() {
        super.onClick()

        // Immediate root verification guard
        if (ShellUtils.isRootGrantedCached == false) {
            showNoRootTile()
            android.widget.Toast.makeText(
                applicationContext,
                "⚠️ Root Access Missing! Please re-root after OTA update.",
                android.widget.Toast.LENGTH_LONG
            ).show()
            return
        }

        if (ShellUtils.isRootGrantedCached == true) {
            performCycleOnClick()
            return
        }

        // Cache unknown - perform quick standalone check
        thread {
            val hasRoot = ShellUtils.checkRootStandalone(1500)
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                if (!hasRoot) {
                    showNoRootTile()
                    android.widget.Toast.makeText(
                        applicationContext,
                        "⚠️ Root Access Missing! Please re-root after OTA update.",
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                } else {
                    performCycleOnClick()
                }
            }
        }
    }

    private fun performCycleOnClick() {
        val prefs = getSharedPreferences("prefs", MODE_PRIVATE)
        val manualStage = prefs.getInt("manual_stage_override", 0)

        // If Test Lab stage override is locked, 1st tap cleanly releases it back to Balanced mode
        if (manualStage != 0) {
            prefs.edit().putInt("manual_stage_override", 0).apply()
            TweakManager.manualStageOverride = 0
            prefs.edit().putString("selected_mode", "rbBalance").apply()

            thread {
                TweakManager.applyGlobalMode("Balance")
                val updateIntent = Intent("com.example.phonecontrol.UPDATE_UI").apply {
                    setPackage(packageName)
                }
                sendBroadcast(updateIntent)
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    android.widget.Toast.makeText(applicationContext, "🔓 Test Lab Released ➔ ⚡ Balanced Mode", android.widget.Toast.LENGTH_SHORT).show()
                }
            }
            refreshTileState("rbBalance")
            return
        }

        val currentMode = prefs.getString("selected_mode", "rbBalance")

        // Cycle: AI Auto -> Balanced -> Streaming -> Power Saver -> Performance -> AI Auto
        val nextMode = when (currentMode) {
            "rbAutomatic" -> "rbBalance"
            "rbBalance" -> "rbStreaming"
            "rbStreaming" -> "rbPowerSaver"
            "rbPowerSaver" -> "rbPerformance"
            "rbPerformance" -> "rbAutomatic"
            else -> "rbAutomatic"
        }

        prefs.edit().putString("selected_mode", nextMode).apply()

        // Apply Mode in background thread
        thread {
            if (nextMode == "rbAutomatic") {
                try {
                    startService(Intent(this, AutoTweakService::class.java))
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to start AutoTweakService: ${e.message}")
                }
            } else {
                try {
                    val stopAiIntent = Intent(this, AutoTweakService::class.java).apply {
                        action = AutoTweakService.ACTION_STOP_AI_TICKER
                    }
                    startService(stopAiIntent)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to stop AI ticker: ${e.message}")
                }

                prefs.edit().remove("active_ai_label").apply()
                val displayMode = when (nextMode) {
                    "rbPowerSaver" -> "Power Saver"
                    "rbPerformance" -> "Performance"
                    "rbStreaming" -> "Streaming"
                    else -> "Balance"
                }
                TweakManager.applyGlobalMode(displayMode)
            }

            // Broadcast UI update so open activities update
            val updateIntent = Intent("com.example.phonecontrol.UPDATE_UI").apply {
                setPackage(packageName)
            }
            sendBroadcast(updateIntent)

            val toastMsg = when (nextMode) {
                "rbAutomatic" -> "🤖 AI Dynamic Mode Active"
                "rbStreaming" -> "🎬 Streaming Mode (950-1200MHz Media Eco)"
                "rbPowerSaver" -> "🔋 Power Saver Mode (650MHz Eco)"
                "rbPerformance" -> "🚀 Performance Mode (Turbo 2.8GHz)"
                else -> "⚡ Balanced Mode (Fluid 120Hz)"
            }
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                android.widget.Toast.makeText(applicationContext, toastMsg, android.widget.Toast.LENGTH_SHORT).show()
            }
        }

        // Immediately update visual tile
        refreshTileState(nextMode)
    }

    private fun refreshTileState(forcedMode: String? = null) {
        if (ShellUtils.isRootGrantedCached == false) {
            showNoRootTile()
            return
        }
        val tile = qsTile ?: return
        val prefs = getSharedPreferences("prefs", MODE_PRIVATE)
        val manualStage = prefs.getInt("manual_stage_override", 0)

        // If Test Lab is manually overriding frequencies, show it clearly on the tile!
        if (forcedMode == null && manualStage != 0) {
            val stageName = when (manualStage) {
                13 -> "S1 (480M Floor)"
                12 -> "S1 (550M Deep)"
                11 -> "S1 (650M Ultra)"
                10 -> "S1 (850M Ext)"
                1 -> "S1 (950M Bal)"
                2 -> "S2 Fluid"
                3 -> "S3 Compute"
                4 -> "S4 Turbo"
                else -> "Stage $manualStage"
            }
            tile.label = "Mode: Test Lab"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                tile.subtitle = "$stageName (Tap to Reset)"
            }
            tile.state = Tile.STATE_ACTIVE
            try {
                tile.icon = Icon.createWithResource(this, R.drawable.ic_qs_mode_control)
            } catch (e: Exception) {}
            tile.updateTile()
            return
        }

        val activeMode = forcedMode ?: prefs.getString("selected_mode", "rbBalance")
        val activeAiLabel = prefs.getString("active_ai_label", "AI: Active")

        val activePerAppMode = prefs.getString("active_per_app_mode", null)
        val activePerAppPkg = prefs.getString("active_per_app_pkg", null)
        if (forcedMode == null && activePerAppMode != null) {
            val pkgs = activePerAppPkg?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
            val appLabel = if (pkgs.isNotEmpty()) {
                val firstPkg = pkgs.first()
                val firstLabel = try {
                    packageManager.getApplicationLabel(packageManager.getApplicationInfo(firstPkg, 0)).toString()
                } catch (e: Exception) {
                    firstPkg
                }
                if (pkgs.size > 1) "$firstLabel +${pkgs.size - 1}" else firstLabel
            } else null
            tile.label = "Mode: $activePerAppMode"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                tile.subtitle = if (appLabel != null) "Per-App: $appLabel" else "Per-App Profile"
            }
            tile.state = Tile.STATE_ACTIVE
            try {
                tile.icon = Icon.createWithResource(this, R.drawable.ic_qs_mode_control)
            } catch (e: Exception) {}
            tile.updateTile()
            return
        }

        when (activeMode) {
            "rbAutomatic" -> {
                tile.label = "Mode: AI Auto"
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    tile.subtitle = activeAiLabel ?: "Dynamic 4-Stage EAS"
                }
                tile.state = Tile.STATE_ACTIVE
            }
            "rbBalance" -> {
                tile.label = "Mode: Balanced"
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    tile.subtitle = "Pure 6-Core Fluid"
                }
                tile.state = Tile.STATE_ACTIVE
            }
            "rbStreaming" -> {
                tile.label = "Mode: Streaming"
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    tile.subtitle = "Media Eco (950-1200M)"
                }
                tile.state = Tile.STATE_ACTIVE
            }
            "rbPowerSaver" -> {
                tile.label = "Mode: Power Saver"
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    tile.subtitle = "650MHz Ice Eco"
                }
                tile.state = Tile.STATE_ACTIVE
            }
            "rbPerformance" -> {
                tile.label = "Mode: Performance"
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    tile.subtitle = "Turbo 2.8GHz Unleashed"
                }
                tile.state = Tile.STATE_ACTIVE
            }
            else -> {
                tile.label = "Mode Control"
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    tile.subtitle = "Tap to Switch"
                }
                tile.state = Tile.STATE_INACTIVE
            }
        }

        try {
            tile.icon = Icon.createWithResource(this, R.drawable.ic_qs_mode_control)
        } catch (e: Exception) {}

        tile.updateTile()
    }
}
