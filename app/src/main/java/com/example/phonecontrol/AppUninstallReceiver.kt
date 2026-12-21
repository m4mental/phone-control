package com.example.phonecontrol

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlin.concurrent.thread

/**
 * Automatically detects when an application is uninstalled from the device.
 * Checks for leftover residual directories in /sdcard/Android/obb and /sdcard/Android/data
 * and safely removes ghost data to prevent storage bloat.
 */
class AppUninstallReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "AppUninstallReceiver"
        private const val CHANNEL_ID = "phone_control_storage_channel"
        private const val NOTIFICATION_ID = 8842
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val isReplacing = intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)
        if (isReplacing) return
        if (action != Intent.ACTION_PACKAGE_FULLY_REMOVED && action != Intent.ACTION_PACKAGE_REMOVED) return
        if (action == Intent.ACTION_PACKAGE_REMOVED && !intent.getBooleanExtra(Intent.EXTRA_DATA_REMOVED, false)) return

        val pkgName = intent.data?.schemeSpecificPart ?: return
        if (!ShellUtils.isValidPackageName(pkgName) || pkgName == context.packageName) return

        val extraUser = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_USER, android.os.UserHandle::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra<android.os.UserHandle>(Intent.EXTRA_USER)
        }
        val userId = when {
            intent.hasExtra("android.intent.extra.user_handle") -> intent.getIntExtra("android.intent.extra.user_handle", 0)
            extraUser != null -> Regex("""UserHandle\{(\d+)\}""").find(extraUser.toString())?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
            else -> 0
        }
        val stillInstalledForUser0 = try {
            context.packageManager.getApplicationInfo(pkgName, 0)
            true
        } catch (_: Exception) {
            false
        }
        val isUser0FullyRemoved = (userId == 0 && !stillInstalledForUser0)

        // Always prune uninstalled package from freezer & widgets; prune User 0 configs only when User 0 removed it
        try {
            FreezerManager.pruneUninstalledPackages(context)
            FreezerWidgetProvider.updateAllWidgets(context)
            SpecialFreezerWidgetProvider.updateAllWidgets(context)
            if (isUser0FullyRemoved) {
                PerAppManager.removeConfig(context, pkgName)
                GameTurboManager.removeGame(context, pkgName)
                FirewallManager.pruneUninstalledPackage(context, pkgName)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error pruning uninstalled package $pkgName: ${e.message}")
        }

        if (!isUser0FullyRemoved) {
            Log.d(TAG, "📦 Package removed for user $userId ($pkgName); skipping User 0 residue cleanup.")
            return
        }

        val prefs = context.getSharedPreferences("prefs", Context.MODE_PRIVATE)
        val isAutoCleanEnabled = prefs.getBoolean("auto_clean_ghost_residue", true)
        if (!isAutoCleanEnabled) {
            Log.d(TAG, "📦 App uninstalled ($pkgName), but auto-clean ghost residue is disabled.")
            return
        }

        val pendingResult = goAsync()
        val appContext = context.applicationContext
        thread {
            try {
                Log.d(TAG, "🔍 App uninstalled: $pkgName. Checking for residual ghost folders...")
                val candidatePaths = listOf(
                    Pair("/sdcard/Android/obb", "/sdcard/Android/obb/$pkgName"),
                    Pair("/sdcard/Android/data", "/sdcard/Android/data/$pkgName")
                )

                var totalFreedBytes = 0L
                val pathsToClean = mutableListOf<String>()

                for ((baseDir, path) in candidatePaths) {
                    if (!ShellUtils.isPathContained(path, baseDir)) continue
                    val qPath = ShellUtils.shellQuote(path)
                    val checkRes = ShellUtils.runAsRoot("if [ -d $qPath ]; then du -sb $qPath 2>/dev/null | cut -f1; fi", 10000L)
                    val bytes = checkRes.output.trim().toLongOrNull() ?: 0L
                    if (bytes > 0) {
                        totalFreedBytes += bytes
                        pathsToClean.add(path)
                    }
                }

                if (pathsToClean.isNotEmpty() && totalFreedBytes > 0) {
                    val sizeReadable = StorageManager.formatSize(totalFreedBytes)
                    Log.d(TAG, "🧹 Found ${pathsToClean.size} leftover ghost folders ($sizeReadable) for $pkgName. Cleaning...")

                    for (p in pathsToClean) {
                        val qPath = ShellUtils.shellQuote(p)
                        ShellUtils.runAsRoot("rm -rf $qPath", 30000L)
                    }
                    ShellUtils.runAsRoot("sync", 10000L)

                    Log.d(TAG, "✅ Cleaned $sizeReadable ghost residue for uninstalled app: $pkgName")
                    showCleanedNotification(appContext, pkgName, sizeReadable)
                } else {
                    Log.d(TAG, "✨ No residual folders found for $pkgName.")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error checking/cleaning residue for $pkgName: ${e.message}")
            } finally {
                pendingResult.finish()
            }
        }
    }

    private fun showCleanedNotification(context: Context, pkgName: String, freedSize: String) {
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "Storage & Residue Cleaner",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Alerts when uninstalled app residue is automatically cleaned"
                }
                nm.createNotificationChannel(channel)
            }

            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_delete)
                .setContentTitle("Ghost App Residue Cleaned")
                .setContentText("Cleaned $freedSize leftover data for uninstalled app ($pkgName)")
                .setStyle(NotificationCompat.BigTextStyle().bigText("Cleaned $freedSize leftover data for uninstalled app ($pkgName) to keep your UFS storage clean."))
                .setAutoCancel(true)
                .build()

            nm.notify(NOTIFICATION_ID, notification)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to show residue clean notification: ${e.message}")
        }
    }
}
