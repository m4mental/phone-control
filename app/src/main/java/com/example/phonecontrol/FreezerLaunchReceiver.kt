package com.example.phonecontrol

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * Non-exported BroadcastReceiver that safely handles widget launch events.
 * Validates package names and ensures membership in the configured freezer selection lists
 * before delegating to FreezerManager.launchApp.
 */
class FreezerLaunchReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val packageName = intent.getStringExtra(EXTRA_PACKAGE_NAME)
            ?: intent.getStringExtra("package_name")
            ?: return

        // 1. Parse package key and validate package name / userId without repairing input
        val (pkg, userId) = FreezerManager.parsePackageKey(packageName)
        if (!ShellUtils.isValidPackageName(pkg) || userId < 0) {
            Log.w(TAG, "Rejected launch request: invalid package key format '$packageName'")
            return
        }

        // 2. Validate membership in stored widget or special-freeze selection list
        val standardApps = FreezerManager.getFrozenApps(context)
        val specialApps = FreezerManager.getSpecialFreezeApps(context)
        val customWidgetApps = FreezerManager.getCustomWidgetApps(context)
        val allowedApps = standardApps + specialApps + customWidgetApps

        if (!allowedApps.contains(packageName)) {
            Log.w(TAG, "Rejected launch request: package '$packageName' not in stored widget or freezer selection list")
            return
        }

        // 3. Launch application safely and schedule widget refresh
        // Register app open IMMEDIATELY on the receiver thread with 0ms delay!
        FreezerManager.registerAppOpen(context, packageName)

        val pendingResult = goAsync()
        val appContext = context.applicationContext
        kotlin.concurrent.thread {
            try {
                FreezerManager.launchApp(appContext, packageName)
                try { Thread.sleep(1000) } catch (_: InterruptedException) {}
                FreezerWidgetProvider.updateAllWidgets(appContext)
                SpecialFreezerWidgetProvider.updateAllWidgets(appContext)
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        private const val TAG = "FreezerLaunchReceiver"
        const val ACTION_LAUNCH_APP = "com.example.phonecontrol.ACTION_LAUNCH_APP"
        const val EXTRA_PACKAGE_NAME = "com.example.phonecontrol.EXTRA_PACKAGE_NAME"
    }
}
