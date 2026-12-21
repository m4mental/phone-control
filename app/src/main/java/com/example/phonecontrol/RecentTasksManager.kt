package com.example.phonecontrol

import android.content.Context
import android.util.Log
import java.util.concurrent.ConcurrentHashMap

/**
 * Event-Driven Recents Active & Dismissal Engine (RecentActiveManager + RecentDismissManager).
 *
 * Responsibilities:
 * 1. RecentActiveManager: Tracks alive apps in Recents stack, providing 100% immunity
 *    from stopping, killing, or freezing while active in Recents / Multitasking.
 * 2. RecentDismissManager: Detects when a task is dismissed (swiped away) or cleared from Recents,
 *    triggering targeted freeze ONLY for dismissed packages.
 */
object RecentTasksManager {
    private const val TAG = "RecentTasksManager"

    // Live set of packages currently open/alive in the system Recent tasks list
    val activeRecentsPackages = ConcurrentHashMap.newKeySet<String>()

    // Last known snapshot of recent packages to compute dismissal diffs
    @Volatile
    private var lastKnownRecents: Set<String> = emptySet()

    @Volatile
    private var lastQueryTimestamp: Long = 0L

    /**
     * Called whenever an app is launched or brought to foreground.
     * Immediately registers it as alive in Recents with zero latency.
     */
    fun onAppOpened(packageName: String) {
        if (isIgnoredSystemPackage(packageName)) return
        activeRecentsPackages.add(packageName)
        Log.d(TAG, "🟢 App Registered in Recents: $packageName")
    }

    /**
     * Absolute Recents Immunity Check:
     * Returns true if the package is currently alive in Recents or foreground.
     * While in Recents, an app must NEVER be stopped, killed, or frozen.
     */
    fun isAppInRecents(packageName: String): Boolean {
        if (packageName.isBlank() || isIgnoredSystemPackage(packageName)) return false
        if (activeRecentsPackages.contains(packageName)) return true
        
        // Secondary fast-path: Check live query
        val live = getLiveRecentPackages(forceRefresh = false)
        return live.contains(packageName)
    }

    /**
     * Returns the live set of packages from dumpsys activity recents.
     * Accurately parses Android 14/15/16 Task lines (A=uid:pkg, I=pkg/act, baseActivity, realActivity).
     */
    fun getLiveRecentPackages(forceRefresh: Boolean = false): Set<String> {
        val now = System.currentTimeMillis()
        if (!forceRefresh && now - lastQueryTimestamp < 1000 && lastKnownRecents.isNotEmpty()) {
            return lastKnownRecents
        }

        return try {
            val res = ShellUtils.runAsRootUntruncated("dumpsys activity recents 2>/dev/null", 2500)
            val output = res.output
            if (res.exitCode != 0 || output.isBlank() || output.startsWith("ERROR:")) {
                return lastKnownRecents
            }

            val pkgs = mutableSetOf<String>()
            val taskRegex = Regex("""Task\{[^}]*(?:A=(\d+):|I=)([a-zA-Z0-9_.]+)""")
            val affinityRegex = Regex("""A=(\d+):([a-zA-Z0-9_.]+)""")
            val userIdRegex = Regex("""\b(?:userId|U)=(\d+)\b""")
            val effectiveUidRegex = Regex("""\beffectiveUid=u(\d+)a\d+""")
            val activityRegex = Regex("""(?:realActivity=|baseActivity=|topActivity=|cmp=|pkg=)\{?([a-zA-Z0-9_.]+)[/}\s]""")
            val recentHeaderRegex = Regex("""^\*?\s*Recent #\d+:""")

            var inHiddenTasks = false
            var hiddenIndent = 0
            var currentTaskUserId = 0
            val currentTaskPkgs = mutableSetOf<String>()

            fun flushCurrentTask() {
                for (p in currentTaskPkgs) {
                    if (p.isNotBlank() && !isIgnoredSystemPackage(p)) {
                        pkgs.add(if (currentTaskUserId != 0) "$p:$currentTaskUserId" else p)
                    }
                }
                currentTaskPkgs.clear()
                currentTaskUserId = 0
            }

            for (line in output.lineSequence()) {
                val indent = line.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
                val trimmed = line.trim()
                if (trimmed.isEmpty()) continue

                if (trimmed.startsWith("mHiddenTasks")) {
                    flushCurrentTask()
                    inHiddenTasks = true
                    hiddenIndent = indent
                    continue
                }
                if (inHiddenTasks) {
                    if (indent <= hiddenIndent && !trimmed.startsWith("Task{") && !trimmed.startsWith("* Task{")) {
                        inHiddenTasks = false
                    } else {
                        continue
                    }
                }

                if (recentHeaderRegex.containsMatchIn(trimmed)) {
                    flushCurrentTask()
                }

                val mAffinity = affinityRegex.find(trimmed)
                if (mAffinity != null) {
                    val uid = mAffinity.groupValues[1].toIntOrNull()
                    val p = mAffinity.groupValues[2].trim()
                    if (uid != null) currentTaskUserId = uid / 100000
                    if (p.isNotBlank()) currentTaskPkgs.add(p)
                }

                userIdRegex.find(trimmed)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let {
                    currentTaskUserId = it
                }
                effectiveUidRegex.find(trimmed)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let {
                    currentTaskUserId = it
                }

                val mTask = taskRegex.find(trimmed)
                if (mTask != null) {
                    val uid = mTask.groupValues[1].toIntOrNull()
                    val p = mTask.groupValues[2].trim()
                    if (uid != null) currentTaskUserId = uid / 100000
                    if (p.isNotBlank()) currentTaskPkgs.add(p)
                }

                val mAct = activityRegex.find(trimmed)
                if (mAct != null) {
                    val p = mAct.groupValues[1].trim()
                    if (p.isNotBlank()) currentTaskPkgs.add(p)
                }
            }
            flushCurrentTask()

            lastKnownRecents = pkgs
            lastQueryTimestamp = now

            // Synchronize activeRecentsPackages with actual system tasks while strictly preserving newly launched apps
            if (pkgs.isNotEmpty()) {
                activeRecentsPackages.retainAll { p ->
                    pkgs.contains(p) || FreezerManager.isRecentlyLaunched(p, 30000L)
                }
                activeRecentsPackages.addAll(pkgs)
            } else {
                activeRecentsPackages.retainAll { p -> FreezerManager.isRecentlyLaunched(p, 30000L) }
            }

            pkgs
        } catch (e: Exception) {
            Log.e(TAG, "Error querying live recents: ${e.message}")
            lastKnownRecents
        }
    }

    // Cache for hasActiveForegroundTask to eliminate redundant shell queries within short windows
    private val activeForegroundTaskCache = ConcurrentHashMap<String, Pair<Long, Boolean>>()

    /**
     * Smart Active Download & Foreground Service Guard:
     * Checks if the package is actively running a Foreground Service (FGS),
     * background download/upload (e.g. SpeedDown, 1DM), active sync, or holding a CPU WakeLock.
     *
     * In Android/Linux kernel:
     * - Processes with active Foreground Services have oom_score_adj <= 250
     *   (PERCEPTIBLE_APP_ADJ = 200, PERCEPTIBLE_LOW_APP_ADJ = 250).
     * - Idle/cached background processes have oom_score_adj >= 800 (900-999).
     *
     * Returns true if the app is actively performing foreground/download work,
     * guaranteeing dynamic immunity from freeze/kill even if not in Recents.
     */
    fun hasActiveForegroundTask(packageName: String, maxCacheAgeMs: Long = 800L): Boolean {
        if (packageName.isBlank()) return false
        val (pkg, userId) = FreezerManager.parsePackageKey(packageName)
        if (!ShellUtils.isValidPackageName(pkg) || userId < 0 || isIgnoredSystemPackage(pkg)) return false

        val now = System.currentTimeMillis()
        val cached = activeForegroundTaskCache[packageName]
        if (cached != null && (now - cached.first < maxCacheAgeMs)) {
            return cached.second
        }

        return try {
            val uidMin = userId * 100000
            val uidMax = (userId + 1) * 100000
            val qPkg = ShellUtils.shellQuote(pkg)
            val escapedPkg = ShellUtils.shellQuote(pkg.replace(".", "\\."))

            val script = """
                active=0
                matched_uids=""
                for p in ${'$'}(pidof $qPkg 2>/dev/null); do
                    p_uid=${'$'}(awk '/^Uid:/ {print ${'$'}2; exit}' /proc/${'$'}p/status 2>/dev/null)
                    if [ -z "${'$'}p_uid" ] || [ "${'$'}p_uid" -lt $uidMin ] || [ "${'$'}p_uid" -ge $uidMax ]; then
                        continue
                    fi
                    case " ${'$'}matched_uids " in *" ${'$'}p_uid "*) ;; *) matched_uids="${'$'}matched_uids ${'$'}p_uid" ;; esac
                    adj=${'$'}(cat /proc/${'$'}p/oom_score_adj 2>/dev/null)
                    if [ -n "${'$'}adj" ] && [ "${'$'}adj" -le 250 ]; then
                        active=1
                        break
                    fi
                done
                if [ "${'$'}active" -eq 0 ] && [ -n "${'$'}matched_uids" ]; then
                    wl_dump=${'$'}(dumpsys power 2>/dev/null | grep 'PARTIAL_WAKE_LOCK')
                    for u in ${'$'}matched_uids; do
                        if echo "${'$'}wl_dump" | grep -E "(uid=${'$'}u([^0-9]|$)|WorkSource\{[^}]*[^0-9]${'$'}u([^0-9]|$))" | grep -Eq "(^|[^A-Za-z0-9_.])$escapedPkg([^A-Za-z0-9_.]|$)"; then
                            active=1
                            break
                        fi
                    done
                fi
                echo "${'$'}active"
            """.trimIndent()

            val result = ShellUtils.fastCmdResult(script, 1500).trim()
            if (result.startsWith("ERROR:")) return false
            val isActive = (result == "1")
            activeForegroundTaskCache[packageName] = Pair(now, isActive)
            isActive
        } catch (e: Exception) {
            Log.e(TAG, "Error checking active foreground task for $packageName: ${e.message}")
            false
        }
    }

    /**
     * Event-Driven Recents Dismissal Detector:
     * Compares previous Recents snapshot with current Recents.
     * Identifies apps that were swiped away or cleared, removes them from activeRecentsPackages,
     * and triggers freeze ONLY for the swiped/dismissed apps.
     */
    fun processRecentsChange(context: Context, currentForeground: String) {
        val previousRecents = HashSet(lastKnownRecents)
        val currentRecents = getLiveRecentPackages(forceRefresh = true)

        if (currentRecents.isEmpty() && previousRecents.isNotEmpty()) {
            // Guard against temporary dumpsys timeout; do not false-freeze
            return
        }

        // Dismissed packages = packages that WERE in recents, but are NO LONGER in recents,
        // and are NOT currently active in foreground, visible, or recently launched.
        val dismissedPackages = previousRecents.filter { pkg ->
            !currentRecents.contains(pkg) &&
            pkg != currentForeground &&
            !isIgnoredSystemPackage(pkg) &&
            !FreezerManager.isAppCurrentlyVisible(pkg) &&
            !FreezerManager.isRecentlyLaunched(pkg, 30000L)
        }.toSet()

        val activeAudio = FreezerManager.getActivePlayingAudioPackages(context)
        val userWhitelist = MultitaskingManager.getUserWhitelist(context)

        if (dismissedPackages.isNotEmpty()) {
            Log.d(TAG, "🗑️ Swiped away / Dismissed from Recents: $dismissedPackages")
            val frozenApps = FreezerManager.getFrozenApps(context)
            val specialApps = FreezerManager.getSpecialFreezeApps(context)
            val allConfigured = frozenApps + specialApps

            for (pkg in dismissedPackages) {
                activeRecentsPackages.remove(pkg)
                FreezerManager.removeActiveSession(pkg)

                if (allConfigured.contains(pkg)) {
                    val (realPkg, userId) = FreezerManager.parsePackageKey(pkg)
                    val isAudio = activeAudio.contains(realPkg)
                    val isSafe = if (userId == 0) {
                        userWhitelist.contains(pkg) || userWhitelist.contains(realPkg) ||
                            MultitaskingManager.protectedApps.contains(pkg) || MultitaskingManager.protectedApps.contains(realPkg)
                    } else {
                        userWhitelist.contains(pkg) || MultitaskingManager.protectedApps.contains(pkg)
                    }
                    val isSpecial = specialApps.contains(pkg)
                    val isFgsImmune = FreezerManager.isFgsImmunityEnabled(context, pkg)
                    val isDownloading = if (!isSpecial && isFgsImmune) hasActiveForegroundTask(pkg) else false
                    if (!isAudio && !isSafe && !isDownloading) {
                        Log.d(TAG, "❄️ Freezing swiped away app: $pkg (isSpecial=$isSpecial, isFgsImmune=$isFgsImmune)")
                        FreezerManager.freezeApp(context, pkg, force = true, isExplicitDismiss = true)
                    } else if (isDownloading) {
                        Log.d(TAG, "🛡️ Smart FGS Guard: App $pkg swiped away but has FGS immunity & active task -> Freeze BLOCKED!")
                    }
                }
            }
        }

        // Also sweep any background wakeups / orphan processes of configured freezer apps that are NOT in Recents
        val frozenApps = FreezerManager.getFrozenApps(context)
        val specialApps = FreezerManager.getSpecialFreezeApps(context)
        val allConfigured = frozenApps + specialApps
        val runningConfigured = FreezerManager.getRunningConfiguredApps(allConfigured)

        for (pkg in runningConfigured) {
            // 🛡️ CRITICAL GUARD: Never sweep apps recently launched, in active session, or in recents cache!
            if (FreezerManager.isRecentlyLaunched(pkg, 30000L) ||
                FreezerManager.isAppActiveSession(pkg) ||
                isAppInRecents(pkg)) {
                continue
            }

            if (!currentRecents.contains(pkg) && pkg != currentForeground && !FreezerManager.isAppCurrentlyVisible(pkg)) {
                val (realPkg, userId) = FreezerManager.parsePackageKey(pkg)
                val isAudio = activeAudio.contains(realPkg)
                val isSafe = if (userId == 0) {
                    userWhitelist.contains(pkg) || userWhitelist.contains(realPkg) ||
                        MultitaskingManager.protectedApps.contains(pkg) || MultitaskingManager.protectedApps.contains(realPkg)
                } else {
                    userWhitelist.contains(pkg) || MultitaskingManager.protectedApps.contains(pkg)
                }
                val isSpecial = specialApps.contains(pkg)
                val isFgsImmune = FreezerManager.isFgsImmunityEnabled(context, pkg)
                val isDownloading = if (!isSpecial && isFgsImmune) hasActiveForegroundTask(pkg) else false
                if (!isAudio && !isSafe && !isDownloading) {
                    Log.d(TAG, "❄️ Freezing orphan background process not in Recents: $pkg (isSpecial=$isSpecial, isFgsImmune=$isFgsImmune)")
                    FreezerManager.freezeApp(context, pkg, force = true, isExplicitDismiss = true)
                } else if (isDownloading) {
                    Log.d(TAG, "🛡️ Smart FGS Guard: Skipping orphan sweep for $pkg (active FGS & download immunity in progress)")
                }
            }
        }
    }

    fun isIgnoredSystemPackage(pkg: String): Boolean {
        if (pkg.isBlank()) return true
        val lower = pkg.lowercase()
        return lower.endsWith(".launcher") ||
               lower.contains(".launcher.") ||
               lower.endsWith(".home") ||
               lower == "com.nothing.launcher" ||
               lower == "com.google.android.apps.nexuslauncher" ||
               lower == "com.android.launcher3" ||
               lower == "com.miui.home" ||
               lower == "com.sec.android.app.launcher" ||
               lower == "com.android.systemui" ||
               lower == "android" ||
               lower == "com.android.settings" ||
               lower == "com.google.android.googlequicksearchbox" ||
               lower == "com.example.phonecontrol"
    }
}
