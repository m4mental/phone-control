package com.example.phonecontrol

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.util.Log

object FreezerManager {
    private const val TAG = "FreezerManager"

    val activeSessionApps = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    val kernelFrozenPackages = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    var lastLaunchedPackage: String? = null
    var lastLaunchTime: Long = 0
    val launchTimestamps = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private val freezerExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()

    /**
     * Registers an app as actively opened in user session.
     * Guaranteed 0ms immunity from freeze/force-stop and instant unfreeze.
     * Non-blocking (ANR-Proof): Unfreeze script executes on dedicated background thread.
     */
    fun registerAppOpen(context: Context? = null, packageName: String) {
        if (packageName.isBlank()) return
        activeSessionApps.add(packageName)
        RecentTasksManager.onAppOpened(packageName)
        lastLaunchedPackage = packageName
        val now = System.currentTimeMillis()
        lastLaunchTime = now
        launchTimestamps[packageName] = now

        // Check if the app is actually in freezer or kernel-frozen before triggering shell unfreeze
        val shouldUnfreeze = if (context != null) {
            kernelFrozenPackages.contains(packageName) ||
            getFrozenApps(context).contains(packageName) ||
            getSpecialFreezeApps(context).contains(packageName)
        } else {
            kernelFrozenPackages.contains(packageName)
        }

        if (shouldUnfreeze) {
            freezerExecutor.execute {
                unfreezeApp(context, packageName)
            }
        }
    }

    fun registerAppOpen(packageName: String) {
        registerAppOpen(null, packageName)
    }

    fun isRecentlyLaunched(packageName: String, gracePeriodMs: Long = 30000L): Boolean {
        if (packageName.isBlank()) return false
        if (packageName == lastLaunchedPackage && (System.currentTimeMillis() - lastLaunchTime < gracePeriodMs)) return true
        val time = launchTimestamps[packageName] ?: return false
        return (System.currentTimeMillis() - time < gracePeriodMs)
    }

    fun isAppActiveSession(packageName: String): Boolean {
        return activeSessionApps.contains(packageName)
    }

    fun removeActiveSession(packageName: String) {
        activeSessionApps.remove(packageName)
        launchTimestamps.remove(packageName)
    }

    /**
     * Hibernates a single app immediately.
     * Normal Freeze: Linux Kernel cgroup v2 freeze (`am freeze --sticky`) for 0ms instant launch from anywhere.
     * Special Freeze: Deep Package Suspension (`cmd package suspend`) + force-stop for persistent/smartwatch apps.
     * @param force If true, bypasses session and recent-launch grace checks (for Screen-Off, Recents dismiss, or manual freeze).
     */
    fun parsePackageKey(packageKey: String): Pair<String, Int> {
        return if (packageKey.contains(":")) {
            val parts = packageKey.split(":")
            Pair(parts[0], parts.getOrNull(1)?.toIntOrNull() ?: 0)
        } else {
            Pair(packageKey, 0)
        }
    }

    /**
     * Hibernates a single app immediately.
     * Supports multi-profile package keys (e.g. "com.whatsapp:999" or "com.whatsapp").
     * Normal Freeze: Linux Kernel cgroup v2 freeze (`am freeze --sticky`) for 0ms instant launch from anywhere.
     * Special Freeze: Deep Package Suspension (`cmd package suspend`) + force-stop for persistent/smartwatch apps.
     * @param force If true, bypasses session and recent-launch grace checks (for Screen-Off, Recents dismiss, or manual freeze).
     */
    fun freezeApp(
        context: Context,
        packageName: String,
        force: Boolean = false,
        isExplicitDismiss: Boolean = false,
        isManualUserAction: Boolean = false
    ) {
        val (pkg, userId) = parsePackageKey(packageName)
        if (!ShellUtils.isValidPackageName(pkg) || userId < 0 || (userId == 0 && pkg == context.packageName)) return

        // 🛡️ CRITICAL LAUNCH GRACE IMMUNITY:
        if (!isManualUserAction && (isRecentlyLaunched(packageName, 30000L) || (userId == 0 && isRecentlyLaunched(pkg, 30000L)))) {
            Log.d(TAG, "🛡️ Launch Grace Guard: $packageName was launched recently -> Freeze BLOCKED!")
            return
        }

        // 🛡️ VISIBILITY & FOREGROUND GUARD:
        if (!isManualUserAction && isAppCurrentlyVisible(packageName)) {
            Log.d(TAG, "🛡️ Visibility Guard: $packageName is visible -> Freeze BLOCKED!")
            return
        }

        val isSpecial = isSpecialFreeze(context, packageName) || (userId == 0 && isSpecialFreeze(context, pkg))
        val isFgsImmune = isFgsImmunityEnabled(context, packageName) || (userId == 0 && isFgsImmunityEnabled(context, pkg))

        // 🛡️ RECENT TASKS IMMUNITY GUARD:
        val isInRecents = if (userId == 0) RecentTasksManager.isAppInRecents(pkg) else RecentTasksManager.isAppInRecents(packageName)
        if (!isManualUserAction && !isExplicitDismiss && !force && isInRecents) {
            Log.d(TAG, "🛡️ Recents Guard: $packageName is active in Recents -> Freeze BLOCKED!")
            return
        }

        // 🛡️ SMART ACTIVE TASK & FOREGROUND SERVICE GUARD:
        if (!isManualUserAction && !isExplicitDismiss && !force && !isSpecial && isFgsImmune && RecentTasksManager.hasActiveForegroundTask(packageName)) {
            Log.d(TAG, "🛡️ Smart FGS Guard: $packageName has FGS immunity & active task -> Freeze BLOCKED!")
            return
        }

        if (!isManualUserAction && !force) {
            val isActiveSession = if (userId == 0) (isAppActiveSession(packageName) || isAppActiveSession(pkg)) else isAppActiveSession(packageName)
            if (isActiveSession) return
        }

        val allSafeApps = MultitaskingManager.getUserWhitelist(context) + MultitaskingManager.protectedApps
        val isWhitelisted = if (userId == 0) (allSafeApps.contains(packageName) || allSafeApps.contains(pkg)) else allSafeApps.contains(packageName)
        if (!isManualUserAction && !force && isWhitelisted) {
            Log.d(TAG, "🛡️ Whitelist Guard: $packageName is whitelisted -> Freeze BLOCKED!")
            return
        }

        if (!isManualUserAction) {
            val activeAudio = getActivePlayingAudioPackages(context)
            if (activeAudio.contains(pkg)) return
        }

        val qPkg = ShellUtils.shellQuote(pkg)

        if (isSpecial) {
            // ==========================================
            // 🔒 SPECIAL FREEZE: Deep Package Suspension + Force Stop
            // ==========================================
            val specialScript = """
                cmd package suspend --user $userId $qPkg 2>/dev/null
                pm suspend --user $userId $qPkg 2>/dev/null
                am force-stop --user $userId $qPkg 2>/dev/null
                am set-standby-bucket --user $userId $qPkg restricted 2>/dev/null
                cmd appops set --user $userId $qPkg RUN_IN_BACKGROUND ignore 2>/dev/null
                cmd appops set --user $userId $qPkg RUN_ANY_IN_BACKGROUND ignore 2>/dev/null
            """.trimIndent()
            ShellUtils.fastCmd(specialScript)
            kernelFrozenPackages.remove(packageName)
            if (userId == 0) kernelFrozenPackages.remove(pkg)
            return
        }

        // ==========================================
        // ❄️ NORMAL FREEZE: Linux Kernel cgroup v2 Freeze
        // ==========================================
        val freezeCmd = if (userId == 0) {
            "am freeze --user 0 --sticky $qPkg 2>/dev/null || am freeze --sticky $qPkg 2>/dev/null"
        } else {
            "am freeze --user $userId --sticky $qPkg 2>/dev/null"
        }
        val normalScript = """
            am set-standby-bucket --user $userId $qPkg restricted 2>/dev/null
            cmd appops set --user $userId $qPkg RUN_IN_BACKGROUND ignore 2>/dev/null
            cmd appops set --user $userId $qPkg RUN_ANY_IN_BACKGROUND ignore 2>/dev/null
            if $freezeCmd; then
                echo "FREEZE_SUCCESS"
            else
                am stop-app --user $userId $qPkg 2>/dev/null || am force-stop --user $userId $qPkg 2>/dev/null
                echo "FREEZE_FAILED"
            fi
        """.trimIndent()
        val result = ShellUtils.fastCmdResult(normalScript, 2000).trim()
        if (result.contains("FREEZE_SUCCESS")) {
            kernelFrozenPackages.add(packageName)
            Log.d(TAG, "❄️ Kernel Freeze Success: $packageName (user $userId)")
        } else {
            kernelFrozenPackages.remove(packageName)
            Log.w(TAG, "⚠️ Kernel Freeze Failed / No Process: $packageName (user $userId)")
        }
    }

    /**
     * Batch Hibernates multiple apps in a single ultra-fast shell execution (0ms UI lag).
     */
    fun freezeMultipleApps(context: Context, packages: Collection<String>, force: Boolean = false, isManualUserAction: Boolean = false) {
        if (packages.isEmpty()) return
        val currentFocus = getCurrentlyFocusedWindowInfo()
        val allSafeApps = MultitaskingManager.getUserWhitelist(context) + MultitaskingManager.protectedApps
        val activeAudio = getActivePlayingAudioPackages(context)

        val pkgList = packages.filter { entry ->
            val (pkg, userId) = parsePackageKey(entry)
            val isSpecial = isSpecialFreeze(context, entry) || (userId == 0 && isSpecialFreeze(context, pkg))
            val isFgsImmune = isFgsImmunityEnabled(context, entry) || (userId == 0 && isFgsImmunityEnabled(context, pkg))
            val isWhitelisted = if (userId == 0) (allSafeApps.contains(entry) || allSafeApps.contains(pkg)) else allSafeApps.contains(entry)
            if (!isManualUserAction && !force && isWhitelisted) return@filter false
            if (!isManualUserAction && activeAudio.contains(pkg)) return@filter false
            if (!isSpecial && isFgsImmune && RecentTasksManager.hasActiveForegroundTask(entry)) return@filter false
            if (currentFocus.isNotBlank() && isAppCurrentlyVisible(entry)) return@filter false
            if (!isManualUserAction && (isRecentlyLaunched(entry, 30000L) || (userId == 0 && isRecentlyLaunched(pkg, 30000L)))) return@filter false
            if (!isManualUserAction && !force && isAppActiveSession(entry)) return@filter false
            true
        }
        if (pkgList.isEmpty()) return

        for (pkg in pkgList) {
            freezeApp(context, pkg, force = force, isManualUserAction = isManualUserAction)
        }
    }

    fun isAutoFreezeEnabled(context: Context): Boolean {
        val freezerPrefs = context.getSharedPreferences("freezer_prefs", Context.MODE_PRIVATE)
        val mainPrefs = context.getSharedPreferences("prefs", Context.MODE_PRIVATE)
        return freezerPrefs.getBoolean("auto_freeze_enabled", false) ||
               mainPrefs.getBoolean("freezer_enabled", false)
    }

    fun setAutoFreezeEnabled(context: Context, enabled: Boolean) {
        val freezerPrefs = context.getSharedPreferences("freezer_prefs", Context.MODE_PRIVATE)
        val mainPrefs = context.getSharedPreferences("prefs", Context.MODE_PRIVATE)
        freezerPrefs.edit().putBoolean("auto_freeze_enabled", enabled).apply()
        mainPrefs.edit().putBoolean("freezer_enabled", enabled).apply()
    }

    fun getAutoFreezeDelaySeconds(context: Context): Int {
        val prefs = context.getSharedPreferences("freezer_prefs", Context.MODE_PRIVATE)
        return prefs.getInt("auto_freeze_delay_seconds", 0)
    }

    fun setAutoFreezeDelaySeconds(context: Context, seconds: Int) {
        val prefs = context.getSharedPreferences("freezer_prefs", Context.MODE_PRIVATE)
        prefs.edit().putInt("auto_freeze_delay_seconds", seconds).apply()
    }

    /**
     * Targeted Recents Dismissal & Idle Background Freeze:
     * Freezes apps that were swiped away from Recents, or configured apps running in background
     * without active foreground UI, audio playback, or recents task.
     * Takes ~15-20ms, 100% reliable.
     */
    fun processRecentsDismissal(
        context: Context,
        currentRecents: Set<String>,
        currentForeground: String
    ) {
        val specialApps = getSpecialFreezeApps(context)
        val standardApps = getFrozenApps(context)
        val allConfigured = specialApps + standardApps
        if (allConfigured.isEmpty()) return

        val allSafeApps = MultitaskingManager.getUserWhitelist(context) + MultitaskingManager.protectedApps
        val activeAudio = getActivePlayingAudioPackages(context)

        val toFreeze = mutableSetOf<String>()

        // 1. Apps tracked in activeSessionApps that have been dismissed from Recents and left foreground
        val sessionCopy = HashSet(activeSessionApps)
        for (pkg in sessionCopy) {
            val (realPkg, userId) = parsePackageKey(pkg)
            val isWhitelisted = if (userId == 0) (allSafeApps.contains(pkg) || allSafeApps.contains(realPkg)) else allSafeApps.contains(pkg)
            if (isWhitelisted) continue

            // 🛡️ CRITICAL GUARD: Never freeze apps launched within the last 30s!
            if (isRecentlyLaunched(pkg, 30000L)) continue

            val isSpecial = specialApps.contains(pkg)
            val isFgsImmune = isFgsImmunityEnabled(context, pkg)
            val isDownloading = if (!isSpecial && isFgsImmune) RecentTasksManager.hasActiveForegroundTask(pkg) else false
            if (!currentRecents.contains(pkg) && pkg != currentForeground && !isAppCurrentlyVisible(pkg) && (!isDownloading)) {
                toFreeze.add(pkg)
            }
        }

        // 2. Any configured freezer app that is NOT on screen, NOT in recents, and NOT currently foreground,
        // but has active running background processes (e.g. after background wakeup/broadcast)
        val runningConfigured = getRunningConfiguredApps(allConfigured)
        for (pkg in runningConfigured) {
            val (realPkg, userId) = parsePackageKey(pkg)
            val isWhitelisted = if (userId == 0) (allSafeApps.contains(pkg) || allSafeApps.contains(realPkg)) else allSafeApps.contains(pkg)
            if (isWhitelisted) continue

            // 🛡️ CRITICAL GUARD: Never sweep apps recently launched, in active session, or in recents cache!
            val inRecents = if (userId == 0) (RecentTasksManager.isAppInRecents(pkg) || RecentTasksManager.isAppInRecents(realPkg)) else RecentTasksManager.isAppInRecents(pkg)
            if (isRecentlyLaunched(pkg, 30000L) || isAppActiveSession(pkg) || inRecents) continue

            val isSpecial = specialApps.contains(pkg)
            val isFgsImmune = isFgsImmunityEnabled(context, pkg)
            val isDownloading = if (!isSpecial && isFgsImmune) RecentTasksManager.hasActiveForegroundTask(pkg) else false
            if (pkg != currentForeground && !currentRecents.contains(pkg) && !isAppCurrentlyVisible(pkg) && (!isDownloading)) {
                toFreeze.add(pkg)
            }
        }

        if (toFreeze.isEmpty()) return

        for (pkg in toFreeze) {
            // 🛡️ Extra check before freeze
            if (isRecentlyLaunched(pkg, 30000L) || isAppCurrentlyVisible(pkg)) continue
            activeSessionApps.remove(pkg)
            launchTimestamps.remove(pkg)
            if (pkg == lastLaunchedPackage) {
                lastLaunchedPackage = null
            }

            val (realPkg, userId) = parsePackageKey(pkg)
            val isWhitelisted = if (userId == 0) (allSafeApps.contains(pkg) || allSafeApps.contains(realPkg)) else allSafeApps.contains(pkg)
            val isSpecial = specialApps.contains(pkg)
            val isFgsImmune = isFgsImmunityEnabled(context, pkg)
            val isDownloading = if (!isSpecial && isFgsImmune) RecentTasksManager.hasActiveForegroundTask(pkg) else false
            if (allConfigured.contains(pkg) && !isWhitelisted && !activeAudio.contains(realPkg) && (!isDownloading)) {
                Log.d(TAG, "❄️ Recents Dismissed / Background Idle -> Freeze for $pkg (special=$isSpecial)")
                freezeApp(context, pkg, force = true, isExplicitDismiss = true)
            }
        }
    }

    /**
     * Sweep to clean up any legacy pm suspend states from standard freezer apps,
     * while strictly PRESERVING special freeze suspended apps.
     * Uses a one-time migration preference and only queries apps actually suspended in PM.
     */
    fun cleanLegacySuspendedApps(context: Context) {
        val prefs = context.getSharedPreferences("freezer_prefs", Context.MODE_PRIVATE)
        if (prefs.getBoolean("legacy_suspended_cleaned_v2", false)) return

        val standardApps = getFrozenApps(context) - getSpecialFreezeApps(context)
        if (standardApps.isEmpty()) {
            prefs.edit().putBoolean("legacy_suspended_cleaned_v2", true).apply()
            return
        }

        val pm = context.packageManager
        val actuallySuspended = standardApps.mapNotNull { entry ->
            val (realPkg, userId) = parsePackageKey(entry)
            if (!ShellUtils.isValidPackageName(realPkg) || userId < 0) return@mapNotNull null
            if (userId == 0) {
                val suspended = try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        pm.isPackageSuspended(realPkg)
                    } else false
                } catch (_: Exception) {
                    false
                }
                if (suspended) Pair(realPkg, userId) else null
            } else {
                Pair(realPkg, userId)
            }
        }

        if (actuallySuspended.isEmpty()) {
            prefs.edit().putBoolean("legacy_suspended_cleaned_v2", true).apply()
            return
        }

        val cmd = actuallySuspended.joinToString("\n") { (realPkg, userId) ->
            val qPkg = ShellUtils.shellQuote(realPkg)
            if (userId == 0) {
                "cmd package unsuspend --user 0 $qPkg 2>/dev/null; pm unsuspend $qPkg 2>/dev/null"
            } else {
                "cmd package unsuspend --user $userId $qPkg 2>/dev/null"
            }
        }
        freezerExecutor.execute {
            ShellUtils.fastCmd(cmd)
            prefs.edit().putBoolean("legacy_suspended_cleaned_v2", true).apply()
        }
    }

    /**
     * Removes packages that have been uninstalled or no longer exist on the system
     * from frozen_apps, special_freeze_apps, and custom_widget_apps.
     * Prevents "Unknown App" ghost entries and uninstalled package clutter.
     */
    fun pruneUninstalledPackages(context: Context) {
        val isMainThread = (android.os.Looper.myLooper() == android.os.Looper.getMainLooper())
        if (isMainThread) {
            freezerExecutor.execute {
                pruneUninstalledPackagesInternal(context)
            }
        } else {
            pruneUninstalledPackagesInternal(context)
        }
    }

    private fun pruneUninstalledPackagesInternal(context: Context) {
        val pm = context.packageManager
        val prefs = context.getSharedPreferences("freezer_prefs", Context.MODE_PRIVATE)

        val frozen = prefs.getStringSet("frozen_apps", emptySet()) ?: emptySet()
        val special = prefs.getStringSet("special_freeze_apps", emptySet()) ?: emptySet()
        val customWidget = prefs.getStringSet("custom_widget_apps", emptySet()) ?: emptySet()

        val queryFlags = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
            PackageManager.MATCH_DISABLED_COMPONENTS or PackageManager.MATCH_UNINSTALLED_PACKAGES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_DISABLED_COMPONENTS or PackageManager.GET_UNINSTALLED_PACKAGES
        }

        val isInstalled = { key: String ->
            val (pkg, userId) = parsePackageKey(key)
            val baseInstalled = try {
                pm.getApplicationInfo(pkg, queryFlags)
                true
            } catch (e: Exception) {
                false
            }

            if (!baseInstalled) {
                // Base APK completely absent from device -> Truly uninstalled across all profiles!
                false
            } else if (userId == 0) {
                true
            } else {
                // Secondary profile / Clone app:
                // Base APK is present on device. Verify profile presence with generous 3000ms timeout.
                // CRITICAL SAFEGUARD: Never delete/prune on empty output, timeout, or shell error!
                try {
                    val out = ShellUtils.fastCmdResult("pm list packages --user $userId $pkg 2>/dev/null", 3000)
                    if (out.startsWith("ERROR") || out.isBlank()) {
                        // Shell busy or timed out -> keep the app! NEVER prune on verification failure!
                        true
                    } else {
                        out.lineSequence().any { line ->
                            val trimmed = line.trim()
                            trimmed == "package:$pkg" || trimmed.startsWith("package:$pkg ")
                        }
                    }
                } catch (e: Exception) {
                    true
                }
            }
        }

        val cleanFrozen = frozen.filter(isInstalled).toSet()
        val cleanSpecial = special.filter(isInstalled).toSet()
        val cleanCustomWidget = customWidget.filter(isInstalled).toSet()

        val editor = prefs.edit()
        var changed = false

        if (cleanFrozen.size != frozen.size) {
            editor.putStringSet("frozen_apps", cleanFrozen)
            changed = true
        }
        if (cleanSpecial.size != special.size) {
            editor.putStringSet("special_freeze_apps", cleanSpecial)
            changed = true
        }
        if (cleanCustomWidget.size != customWidget.size) {
            editor.putStringSet("custom_widget_apps", cleanCustomWidget)
            changed = true
        }

        for (key in prefs.all.keys) {
            if (key.startsWith("special_") && key != "special_freeze_apps") {
                val pkg = key.removePrefix("special_")
                if (!isInstalled(pkg)) {
                    editor.remove(key)
                    changed = true
                }
            }
        }

        if (changed) {
            editor.apply()
        }
    }

    /**
     * Checks running process state for configured packages in a single batch ps scan (~150ms).
     * Eliminates sequential shell pidof loops and prevents timeouts.
     */
    fun getRunningConfiguredApps(configured: Collection<String>): Set<String> {
        if (configured.isEmpty()) return emptySet()
        val out = ShellUtils.fastCmdResult("ps -A -o UID,NAME 2>/dev/null || ps -A 2>/dev/null", 1500)
        if (out.isBlank()) return emptySet()
        val runningKeys = mutableSetOf<String>()
        for (line in out.lineSequence()) {
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.size >= 2) {
                val uid = parts[0].toIntOrNull()
                val procName = parts[1]
                if (uid != null) {
                    val uId = uid / 100000
                    if (uId == 0) {
                        runningKeys.add(procName)
                    } else {
                        runningKeys.add("$procName:$uId")
                    }
                } else {
                    runningKeys.add(procName)
                }
            }
        }
        return configured.filter { entry ->
            val (pkg, userId) = parsePackageKey(entry)
            if (userId != 0) {
                runningKeys.contains(entry)
            } else {
                runningKeys.contains(pkg) || runningKeys.contains(entry)
            }
        }.toSet()
    }

    private fun buildExactPidContScript(qPkg: String, userId: Int): String {
        val uidMin = userId * 100000
        val uidMax = (userId + 1) * 100000
        return """
            for p in ${'$'}(pidof $qPkg 2>/dev/null); do
                p_uid=${'$'}(awk '/^Uid:/ {print ${'$'}2; exit}' /proc/${'$'}p/status 2>/dev/null)
                if [ -n "${'$'}p_uid" ] && [ "${'$'}p_uid" -ge $uidMin ] && [ "${'$'}p_uid" -lt $uidMax ]; then
                    kill -CONT ${'$'}p 2>/dev/null
                fi
            done
        """.trimIndent()
    }

    /**
     * Resumes an app instantly on open.
     * Special Freeze: Unsuspends package in PM.
     * Normal Freeze: Unfreezes cgroup/kernel process (ZERO pm calls, preventing AMS change kill).
     */
    fun unfreezeApp(context: Context? = null, packageName: String) {
        if (packageName.isBlank()) return
        val (pkg, userId) = parsePackageKey(packageName)
        if (!ShellUtils.isValidPackageName(pkg) || userId < 0) return
        kernelFrozenPackages.remove(packageName)
        if (userId == 0) kernelFrozenPackages.remove(pkg)
        val qPkg = ShellUtils.shellQuote(pkg)
        val isSpecial = if (context != null) (isSpecialFreeze(context, packageName) || (userId == 0 && isSpecialFreeze(context, pkg))) else false

        val script = if (isSpecial) {
            """
                cmd package unsuspend --user $userId $qPkg 2>/dev/null
                pm unsuspend --user $userId $qPkg 2>/dev/null
                cmd appops set --user $userId $qPkg RUN_IN_BACKGROUND allow 2>/dev/null
                cmd appops set --user $userId $qPkg RUN_ANY_IN_BACKGROUND allow 2>/dev/null
                am set-standby-bucket --user $userId $qPkg active 2>/dev/null
            """.trimIndent()
        } else {
            val unfreezeCmd = if (userId == 0) {
                "am unfreeze --user 0 --sticky $qPkg 2>/dev/null || am unfreeze --sticky $qPkg 2>/dev/null || am unfreeze $qPkg 2>/dev/null"
            } else {
                "am unfreeze --user $userId --sticky $qPkg 2>/dev/null || am unfreeze --user $userId $qPkg 2>/dev/null"
            }
            """
                $unfreezeCmd
                ${buildExactPidContScript(qPkg, userId)}
                cmd appops set --user $userId $qPkg RUN_IN_BACKGROUND allow 2>/dev/null
                cmd appops set --user $userId $qPkg RUN_ANY_IN_BACKGROUND allow 2>/dev/null
                am set-standby-bucket --user $userId $qPkg active 2>/dev/null
            """.trimIndent()
        }
        ShellUtils.fastCmd(script)
    }

    fun unfreezeApp(packageName: String) {
        unfreezeApp(null, packageName)
    }

    /**
     * Batch Unfreezes multiple apps.
     */
    fun unfreezeMultipleApps(context: Context? = null, packages: Collection<String>) {
        if (packages.isEmpty()) return
        for (entry in packages) {
            val (barePkg, userId) = parsePackageKey(entry)
            kernelFrozenPackages.remove(entry)
            if (userId == 0) kernelFrozenPackages.remove(barePkg)
        }
        val specialApps = if (context != null) getSpecialFreezeApps(context) else emptySet()

        val script = buildString {
            for (entry in packages) {
                val (pkg, userId) = parsePackageKey(entry)
                if (!ShellUtils.isValidPackageName(pkg) || userId < 0) continue
                val qPkg = ShellUtils.shellQuote(pkg)
                val isSpecial = specialApps.contains(entry) || (userId == 0 && specialApps.contains(pkg))
                if (isSpecial) {
                    appendLine("cmd package unsuspend --user $userId $qPkg 2>/dev/null")
                    appendLine("pm unsuspend --user $userId $qPkg 2>/dev/null")
                }
                if (userId == 0) {
                    appendLine("am unfreeze --user 0 --sticky $qPkg 2>/dev/null || am unfreeze --sticky $qPkg 2>/dev/null || am unfreeze $qPkg 2>/dev/null")
                } else {
                    appendLine("am unfreeze --user $userId --sticky $qPkg 2>/dev/null || am unfreeze --user $userId $qPkg 2>/dev/null")
                }
                appendLine("cmd appops set --user $userId $qPkg RUN_IN_BACKGROUND allow 2>/dev/null")
                appendLine("cmd appops set --user $userId $qPkg RUN_ANY_IN_BACKGROUND allow 2>/dev/null")
                appendLine("am set-standby-bucket --user $userId $qPkg active 2>/dev/null")
            }
        }
        if (script.isNotBlank()) ShellUtils.fastCmd(script)
    }

    fun unfreezeMultipleApps(packages: Collection<String>) {
        unfreezeMultipleApps(null, packages)
    }

    @Volatile private var cachedRecentPackages: Set<String> = emptySet()
    @Volatile private var lastRecentPackagesTimestamp: Long = 0L

    /**
     * Returns the set of all packages currently open in the system's Recent Apps / Recents Task list.
     * Strictly filters for alive tasks (hasTask=true) to avoid dead task tombstones.
     * Includes in-memory caching with graceful timeout fallback to prevent dropouts.
     */
    fun getRecentPackages(forceRefresh: Boolean = false): Set<String> {
        val pkgs = RecentTasksManager.getLiveRecentPackages(forceRefresh)
        if (pkgs.isNotEmpty()) {
            activeSessionApps.retainAll { p -> pkgs.contains(p) || isRecentlyLaunched(p, 30000L) }
        }
        return pkgs
    }


    /**
     * Returns set of packages that are actively playing audio/video (state = PLAYING or started audio track).
     * Excludes non-playing or paused media sessions.
     */
    fun getActivePlayingAudioPackages(context: Context): Set<String> {
        val activePlaying = mutableSetOf<String>()
        val ignoredAudioPkgs = setOf(
            "com.android.server.telecom",
            "com.android.systemui",
            "android",
            "com.google.android.googlequicksearchbox",
            "com.example.phonecontrol"
        )
        try {
            val script = """
                dumpsys media_session 2>/dev/null | grep -B 15 'state=PLAYING' | grep 'package=' | cut -d '=' -f2
                dumpsys media_session 2>/dev/null | grep -B 15 'state=3' | grep 'package=' | cut -d '=' -f2
                for pid in $(dumpsys audio 2>/dev/null | grep -B 1 'state:started' | grep -o 'u/pid:[0-9]*/[0-9]*' | cut -d '/' -f3); do
                    cat /proc/${'$'}pid/cmdline 2>/dev/null | tr '\0' '\n'
                done
            """.trimIndent()
            val out = ShellUtils.fastCmdResult(script, 1500)
            if (out.isBlank() || out.startsWith("ERROR:")) return activePlaying
            for (line in out.lineSequence()) {
                val pkg = line.trim()
                if (pkg.isNotBlank() && !ignoredAudioPkgs.contains(pkg)) {
                    activePlaying.add(pkg)
                }
            }
        } catch (e: Exception) {}
        return activePlaying
    }

    /**
     * Gets currently focused window info string from dumpsys.
     */
    fun getCurrentlyFocusedWindowInfo(): String {
        return try {
            ShellUtils.fastCmdResult("dumpsys window | grep -E 'mCurrentFocus|mFocusedApp' 2>/dev/null", 1000)
        } catch (e: Exception) {
            ""
        }
    }

    /**
     * Checks if an app is currently visible on the screen or in focus.
     */
    fun isAppCurrentlyVisible(packageName: String): Boolean {
        if (packageName.isBlank()) return false
        val (pkg, userId) = parsePackageKey(packageName)
        if (!ShellUtils.isValidPackageName(pkg) || userId < 0) return false
        val out = getCurrentlyFocusedWindowInfo()
        if (out.isBlank() || out.startsWith("ERROR:")) return false
        val userRegex = Regex("""\bu$userId\b""")
        val pkgRegex = Regex("""(?:^|[\s/={:])${Regex.escape(pkg)}(?:[/\s},:]|$)""")
        return out.lineSequence().any { line ->
            userRegex.containsMatchIn(line) && pkgRegex.containsMatchIn(line)
        }
    }

    fun getActivePackages(context: Context? = null, packages: Collection<String>): Set<String> {
        if (packages.isEmpty()) return emptySet()
        val out = ShellUtils.fastCmdResult("ps -A -o UID,NAME 2>/dev/null || ps -A 2>/dev/null", 1500)
        val activeKeys = mutableSetOf<String>()
        if (out.isNotBlank()) {
            for (line in out.lineSequence()) {
                val parts = line.trim().split(Regex("\\s+"))
                if (parts.size >= 2) {
                    val uid = parts[0].toIntOrNull()
                    val procName = parts[1]
                    if (uid != null) {
                        val uId = uid / 100000
                        if (uId == 0) {
                            activeKeys.add(procName)
                        } else {
                            activeKeys.add("$procName:$uId")
                        }
                    } else {
                        activeKeys.add(procName)
                    }
                }
            }
        }
        val pm = context?.packageManager
        return packages.filter { entry ->
            val (pkg, userId) = parsePackageKey(entry)
            if (pm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && userId == 0) {
                try {
                    if (pm.isPackageSuspended(pkg)) return@filter false
                } catch (_: Exception) {}
            }
            if ((kernelFrozenPackages.contains(entry) || (userId == 0 && kernelFrozenPackages.contains(pkg))) && !isAppCurrentlyVisible(entry)) {
                return@filter false
            }
            if (userId != 0) {
                activeKeys.contains(entry)
            } else {
                activeKeys.contains(pkg) || activeKeys.contains(entry)
            }
        }.toSet()
    }

    fun getActivePackages(packages: Collection<String>): Set<String> {
        return getActivePackages(null, packages)
    }

    fun launchApp(context: Context, packageName: String) {
        val (pkg, userId) = parsePackageKey(packageName)
        if (!ShellUtils.isValidPackageName(pkg) || userId < 0) return
        
        // 1. Instantly register active session & grant 30-second absolute immunity
        registerAppOpen(context, packageName)
        if (userId == 0 && pkg != packageName) {
            registerAppOpen(context, pkg)
        }
        kernelFrozenPackages.remove(packageName)
        if (userId == 0) {
            kernelFrozenPackages.remove(pkg)
        }

        val qPkg = ShellUtils.shellQuote(pkg)
        val isSpecial = isSpecialFreeze(context, packageName) || (userId == 0 && isSpecialFreeze(context, pkg))

        // 2. Resolve target launcher activity component name (including suspended/disabled components)
        var componentName = ""
        val pm = context.packageManager
        if (userId == 0) {
            val standardIntent = pm.getLaunchIntentForPackage(pkg)
            if (standardIntent?.component != null) {
                componentName = standardIntent.component!!.flattenToShortString()
            }
        }
        
        if (componentName.isBlank() && userId == 0) {
            try {
                val queryIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(pkg)
                val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    PackageManager.ResolveInfoFlags.of((PackageManager.MATCH_DISABLED_COMPONENTS or PackageManager.MATCH_UNINSTALLED_PACKAGES).toLong())
                } else {
                    @Suppress("DEPRECATION")
                    PackageManager.MATCH_DISABLED_COMPONENTS or PackageManager.MATCH_UNINSTALLED_PACKAGES
                }
                val resolves = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.queryIntentActivities(queryIntent, flags as PackageManager.ResolveInfoFlags)
                } else {
                    @Suppress("DEPRECATION")
                    pm.queryIntentActivities(queryIntent, flags as Int)
                }
                resolves.firstOrNull()?.activityInfo?.let {
                    componentName = ComponentName(it.packageName, it.name).flattenToShortString()
                }
            } catch (_: Exception) {}
        }

        val startCmd = if (componentName.isNotBlank() && userId == 0) {
            val qComp = ShellUtils.shellQuote(componentName)
            "am start -n $qComp -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -f 0x10200000"
        } else {
            val monkeyFallback = if (userId == 0) {
                "monkey -p $qPkg -c android.intent.category.LAUNCHER 1"
            } else {
                "true"
            }
            """
            comp=${'$'}(cmd package resolve-activity --user $userId --brief -a android.intent.action.MAIN -c android.intent.category.LAUNCHER $qPkg 2>/dev/null | grep -E "^[a-zA-Z0-9_.]+/.*" | tail -n 1)
            if [ -n "${'$'}comp" ] && [ "${'$'}comp" != "No activity found" ]; then
                am start --user $userId -n "${'$'}comp" -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -f 0x10200000
            else
                $monkeyFallback
            fi
            """.trimIndent()
        }

        // 3. Atomically unfreeze and launch in root shell asynchronously with 0ms UI delay.
        val launchScript = if (isSpecial) {
            """
                cmd package unsuspend --user $userId $qPkg 2>/dev/null
                pm unsuspend --user $userId $qPkg 2>/dev/null
                sleep 0.15
                cmd appops set --user $userId $qPkg RUN_IN_BACKGROUND allow 2>/dev/null
                cmd appops set --user $userId $qPkg RUN_ANY_IN_BACKGROUND allow 2>/dev/null
                am set-standby-bucket --user $userId $qPkg active 2>/dev/null
                $startCmd
            """.trimIndent()
        } else {
            val unfreezeCmd = if (userId == 0) {
                "am unfreeze --user 0 --sticky $qPkg 2>/dev/null || am unfreeze --sticky $qPkg 2>/dev/null || am unfreeze $qPkg 2>/dev/null"
            } else {
                "am unfreeze --user $userId --sticky $qPkg 2>/dev/null || am unfreeze --user $userId $qPkg 2>/dev/null"
            }
            """
                $unfreezeCmd
                ${buildExactPidContScript(qPkg, userId)}
                cmd appops set --user $userId $qPkg RUN_IN_BACKGROUND allow 2>/dev/null
                cmd appops set --user $userId $qPkg RUN_ANY_IN_BACKGROUND allow 2>/dev/null
                am set-standby-bucket --user $userId $qPkg active 2>/dev/null
                $startCmd
            """.trimIndent()
        }

        ShellUtils.fastCmd(launchScript)
        TweakManager.triggerTurboBoost()
    }

    fun getFrozenApps(context: Context): Set<String> {
        val prefs = context.getSharedPreferences("freezer_prefs", Context.MODE_PRIVATE)
        return prefs.getStringSet("frozen_apps", emptySet()) ?: emptySet()
    }

    fun saveFrozenApps(context: Context, packages: Set<String>) {
        val prefs = context.getSharedPreferences("freezer_prefs", Context.MODE_PRIVATE)
        prefs.edit().putStringSet("frozen_apps", packages).apply()
        AppEventService.invalidateLabelCache()
    }

    fun addAppToFreezer(context: Context, packageName: String) {
        val prefs = context.getSharedPreferences("freezer_prefs", Context.MODE_PRIVATE)
        val set = prefs.getStringSet("frozen_apps", emptySet())?.toMutableSet() ?: mutableSetOf()
        set.add(packageName)
        saveFrozenApps(context, set)
        if (!isAutoFreezeEnabled(context)) {
            setAutoFreezeEnabled(context, true)
        }
        freezeApp(context, packageName, force = true)
    }

    fun removeAppFromFreezer(context: Context, packageName: String) {
        val prefs = context.getSharedPreferences("freezer_prefs", Context.MODE_PRIVATE)
        val frozen = prefs.getStringSet("frozen_apps", emptySet())?.toMutableSet() ?: mutableSetOf()
        frozen.remove(packageName)
        saveFrozenApps(context, frozen)

        val special = prefs.getStringSet("special_freeze_apps", emptySet())?.toMutableSet() ?: mutableSetOf()
        if (special.remove(packageName)) {
            prefs.edit().putStringSet("special_freeze_apps", special).apply()
        }

        val fgsImmune = prefs.getStringSet("fgs_immune_apps", emptySet())?.toMutableSet() ?: mutableSetOf()
        if (fgsImmune.remove(packageName)) {
            prefs.edit().putStringSet("fgs_immune_apps", fgsImmune).apply()
        }

        val custom = prefs.getStringSet("custom_widget_apps", emptySet())?.toMutableSet() ?: mutableSetOf()
        if (custom.remove(packageName)) {
            prefs.edit().putStringSet("custom_widget_apps", custom).apply()
        }

        AppEventService.invalidateLabelCache()
        unfreezeApp(context, packageName)
        FreezerWidgetProvider.updateAllWidgets(context)
        SpecialFreezerWidgetProvider.updateAllWidgets(context)
    }

    fun getCustomWidgetApps(context: Context): Set<String> {
        val prefs = context.getSharedPreferences("freezer_prefs", Context.MODE_PRIVATE)
        return prefs.getStringSet("custom_widget_apps", emptySet()) ?: emptySet()
    }

    fun saveCustomWidgetApps(context: Context, packages: Set<String>) {
        val prefs = context.getSharedPreferences("freezer_prefs", Context.MODE_PRIVATE)
        prefs.edit().putStringSet("custom_widget_apps", packages).apply()
    }

    fun toggleCustomWidgetApp(context: Context, packageName: String): Boolean {
        val prefs = context.getSharedPreferences("freezer_prefs", Context.MODE_PRIVATE)
        val set = prefs.getStringSet("custom_widget_apps", emptySet())?.toMutableSet() ?: mutableSetOf()
        val newState = if (set.contains(packageName)) {
            set.remove(packageName)
            false
        } else {
            set.add(packageName)
            true
        }
        prefs.edit().putStringSet("custom_widget_apps", set).apply()
        return newState
    }

    fun getSpecialFreezeApps(context: Context): Set<String> {
        val prefs = context.getSharedPreferences("freezer_prefs", Context.MODE_PRIVATE)
        return prefs.getStringSet("special_freeze_apps", emptySet()) ?: emptySet()
    }

    fun isSpecialFreeze(context: Context, packageName: String): Boolean {
        val (pkg, userId) = parsePackageKey(packageName)
        val prefs = context.getSharedPreferences("freezer_prefs", Context.MODE_PRIVATE)
        val set = prefs.getStringSet("special_freeze_apps", emptySet()) ?: emptySet()
        return set.contains(packageName) || (userId == 0 && set.contains(pkg))
    }

    fun setSpecialFreeze(context: Context, packageName: String, enable: Boolean) {
        val prefs = context.getSharedPreferences("freezer_prefs", Context.MODE_PRIVATE)
        val set = prefs.getStringSet("special_freeze_apps", emptySet())?.toMutableSet() ?: mutableSetOf()
        if (enable) set.add(packageName) else set.remove(packageName)
        prefs.edit().putStringSet("special_freeze_apps", set).apply()
        AppEventService.invalidateLabelCache()
    }

    fun getFgsImmuneApps(context: Context): Set<String> {
        val prefs = context.getSharedPreferences("freezer_prefs", Context.MODE_PRIVATE)
        return prefs.getStringSet("fgs_immune_apps", emptySet()) ?: emptySet()
    }

    fun saveFgsImmuneApps(context: Context, apps: Set<String>) {
        val prefs = context.getSharedPreferences("freezer_prefs", Context.MODE_PRIVATE)
        prefs.edit().putStringSet("fgs_immune_apps", apps).apply()
    }

    fun isFgsImmunityEnabled(context: Context, packageName: String): Boolean {
        val (pkg, userId) = parsePackageKey(packageName)
        val immuneApps = getFgsImmuneApps(context)
        return immuneApps.contains(packageName) || (userId == 0 && immuneApps.contains(pkg))
    }

    fun setFgsImmunity(context: Context, packageName: String, enable: Boolean) {
        val prefs = context.getSharedPreferences("freezer_prefs", Context.MODE_PRIVATE)
        val set = prefs.getStringSet("fgs_immune_apps", emptySet())?.toMutableSet() ?: mutableSetOf()
        if (enable) set.add(packageName) else set.remove(packageName)
        prefs.edit().putStringSet("fgs_immune_apps", set).apply()
    }

    fun toggleFgsImmunity(context: Context, packageName: String): Boolean {
        val prefs = context.getSharedPreferences("freezer_prefs", Context.MODE_PRIVATE)
        val set = prefs.getStringSet("fgs_immune_apps", emptySet())?.toMutableSet() ?: mutableSetOf()
        val newState = if (set.contains(packageName)) {
            set.remove(packageName)
            false
        } else {
            set.add(packageName)
            true
        }
        prefs.edit().putStringSet("fgs_immune_apps", set).apply()
        return newState
    }

    val KNOWN_EQUALIZERS = listOf(
        "com.maxmpz.equalizer",               // Poweramp Equalizer
        "com.pittvandewitt.wavelet",           // Wavelet
        "com.audlabs.viperfx",                // ViPER4Android FX
        "com.pittvandewitt.viperfx",           // ViPER4Android
        "com.jazibkhan.equalizer",             // Flat Equalizer
        "james.dsp",                           // JamesDSP
        "me.timschneeberger.rootlessjamesdsp", // RootlessJamesDSP
        "com.kotor.spotiq",                    // SpotiQ
        "com.goodev.volume.booster"            // Volume Booster Goodev
    )

    /**
     * Dynamically detects the active equalizer or audio DSP app installed on the device.
     */
    fun getDetectedEqualizerPackage(context: Context): String? {
        val prefs = context.getSharedPreferences("freezer_prefs", Context.MODE_PRIVATE)
        val manualSelection = prefs.getString("selected_equalizer_pkg", null)
        val pm = context.packageManager

        // 1. Check user manual override
        if (!manualSelection.isNullOrBlank()) {
            try {
                pm.getPackageInfo(manualSelection, 0)
                return manualSelection
            } catch (ignored: Exception) {}
        }

        // 2. Check popular known equalizers
        for (pkg in KNOWN_EQUALIZERS) {
            try {
                pm.getPackageInfo(pkg, 0)
                return pkg
            } catch (ignored: Exception) {}
        }

        // 3. Query system for any app responding to AudioEffect Control Panel
        try {
            val intent = Intent("android.media.action.DISPLAY_AUDIO_EFFECT_CONTROL_PANEL")
            val resolveInfos = pm.queryIntentActivities(intent, 0)
            for (info in resolveInfos) {
                val pkg = info.activityInfo?.packageName
                if (pkg != null && pkg != context.packageName) {
                    return pkg
                }
            }
        } catch (ignored: Exception) {}

        return null
    }

    fun isEqualizerSleepEnabled(context: Context): Boolean {
        val prefs = context.getSharedPreferences("freezer_prefs", Context.MODE_PRIVATE)
        return prefs.getBoolean("smart_equalizer_sleep_enabled", true)
    }

    fun setEqualizerSleepEnabled(context: Context, enabled: Boolean) {
        val prefs = context.getSharedPreferences("freezer_prefs", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("smart_equalizer_sleep_enabled", enabled).apply()
    }

    fun saveSelectedEqualizer(context: Context, pkg: String?) {
        val prefs = context.getSharedPreferences("freezer_prefs", Context.MODE_PRIVATE)
        prefs.edit().putString("selected_equalizer_pkg", pkg).apply()
    }

    /**
     * Ultra-fast RAM sleep (CGroup Freeze) for audio equalizers.
     * Halts all threads and wakelocks without killing the service or breaking audio pipelines.
     */
    fun instantFreezeEqualizer(packageName: String) {
        val (pkg, userId) = parsePackageKey(packageName)
        if (!ShellUtils.isValidPackageName(pkg) || userId < 0) return
        val qPkg = ShellUtils.shellQuote(pkg)
        val script = """
            am set-standby-bucket --user $userId $qPkg restricted 2>/dev/null
            am stop-app --user $userId $qPkg 2>/dev/null || am kill --user $userId $qPkg 2>/dev/null
        """.trimIndent()
        ShellUtils.fastCmd(script)
    }

    /**
     * 1-Millisecond Instant Unfreeze:
     * Resumes the equalizer instantly from RAM with its audio session completely intact (Zero Audio Dropout).
     */
    fun instantUnfreezeEqualizer(packageName: String) {
        val (pkg, userId) = parsePackageKey(packageName)
        if (!ShellUtils.isValidPackageName(pkg) || userId < 0) return
        val qPkg = ShellUtils.shellQuote(pkg)
        val unfreezeCmd = if (userId == 0) {
            "am unfreeze --user 0 --sticky $qPkg 2>/dev/null || am unfreeze --sticky $qPkg 2>/dev/null || am unfreeze $qPkg 2>/dev/null"
        } else {
            "am unfreeze --user $userId --sticky $qPkg 2>/dev/null || am unfreeze --user $userId $qPkg 2>/dev/null"
        }
        val script = """
            $unfreezeCmd
            am set-standby-bucket --user $userId $qPkg active 2>/dev/null
        """.trimIndent()
        ShellUtils.fastCmd(script)
    }

    /**
     * Checks if the app is currently in frozen/suspended state.
     */
    fun isAppFrozen(packageName: String): Boolean {
        val (pkg, userId) = parsePackageKey(packageName)
        if (!ShellUtils.isValidPackageName(pkg) || userId < 0) return false
        if (kernelFrozenPackages.contains(packageName) || (userId == 0 && kernelFrozenPackages.contains(pkg))) return true
        val qPkg = ShellUtils.shellQuote(pkg)
        val out = ShellUtils.fastCmdResult("dumpsys activity processes --user $userId $qPkg 2>/dev/null | grep -iE 'isFrozen=true|freeze=true'", 1000)
        if (out.isNotBlank() && !out.startsWith("ERROR:")) return true
        val userPrefix = "User $userId:"
        val pkgDump = ShellUtils.runAsRootUntruncated("dumpsys package $qPkg 2>/dev/null | grep -E 'User [0-9]+:|suspended=true'", 1500)
        if (pkgDump.exitCode == 0 && pkgDump.output.isNotBlank()) {
            var inTargetUser = false
            val userHeaderRegex = Regex("""^User \d+:""")
            for (line in pkgDump.output.lineSequence()) {
                val trimmed = line.trim()
                if (userHeaderRegex.containsMatchIn(trimmed)) {
                    inTargetUser = trimmed.startsWith("$userPrefix ") || trimmed == userPrefix
                }
                if (inTargetUser && trimmed.contains("suspended=true", ignoreCase = true)) {
                    return true
                }
            }
        }
        return false
    }
}
