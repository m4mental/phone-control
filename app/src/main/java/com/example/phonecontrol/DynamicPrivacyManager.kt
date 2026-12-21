package com.example.phonecontrol

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

object DynamicPrivacyManager {
    private const val TAG = "DynamicPrivacy"
    const val PREFS_NAME = "dynamic_privacy_prefs"
    const val PREF_MASTER_ENABLED = "master_enabled"
    const val PREF_GUARD_LOCATION = "guard_location"
    const val PREF_GUARD_CAMERA = "guard_camera"
    const val PREF_GUARD_MIC = "guard_mic"
    const val PREF_GUARD_CLIPBOARD = "guard_clipboard"
    const val PREF_GUARDED_PACKAGES = "guarded_packages"

    private val privacyExecutor = Executors.newSingleThreadExecutor()
    private val currentlyLockedApps = ConcurrentHashMap.newKeySet<String>()

    val OP_LOCATION = listOf("FINE_LOCATION", "COARSE_LOCATION", "MONITOR_LOCATION", "MONITOR_HIGH_POWER_LOCATION")
    val OP_CAMERA = listOf("CAMERA")
    val OP_MIC = listOf("RECORD_AUDIO")
    val OP_CLIPBOARD = listOf("READ_CLIPBOARD")
    private val ALLOWED_OP_MODES = setOf("allow", "ignore", "deny", "default", "foreground")
    private val UID_MODE_STRIP_REGEX = Regex("Uid mode:\\s*[A-Za-z0-9_]+:\\s*[a-z]+", RegexOption.IGNORE_CASE)

    // Common sensitive apps: social, messaging, delivery, cab, travel, shopping
    val POPULAR_SENSITIVE_PACKAGES = setOf(
        "com.whatsapp",
        "com.whatsapp.w4b",
        "org.telegram.messenger",
        "org.thunderdog.challegram",
        "com.instagram.android",
        "com.facebook.katana",
        "com.facebook.orca",
        "com.snapchat.android",
        "com.twitter.android",
        "com.zhiliaoapp.musically",
        "com.ss.android.ugc.trill",
        "com.reddit.frontpage",
        "in.swiggy.android",
        "com.application.zomato",
        "com.ubercab",
        "com.olacabs.customer",
        "com.rapido.passenger",
        "cris.org.in.prs.ima",
        "com.makemytrip",
        "com.goibibo",
        "com.amazon.mShop.android.shopping",
        "com.flipkart.android",
        "com.myntra.android",
        "com.truecaller",
        "com.discord",
        "com.linkedin.android",
        "com.pinterest",
        "com.google.android.apps.tachyon"
    )

    fun getPrefs(context: Context): SharedPreferences {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    fun isMasterEnabled(context: Context): Boolean {
        return getPrefs(context).getBoolean(PREF_MASTER_ENABLED, false)
    }

    fun setMasterEnabled(context: Context, enabled: Boolean) {
        getPrefs(context).edit().putBoolean(PREF_MASTER_ENABLED, enabled).apply()
        // Synchronize main settings toggle
        context.getSharedPreferences("prefs", Context.MODE_PRIVATE)
            .edit().putBoolean("dynamic_privacy_enabled", enabled).apply()

        privacyExecutor.execute {
            if (enabled) {
                lockAllGuardedApps(context)
            } else {
                unlockAllGuardedApps(context)
            }
        }
    }

    fun isGuardLocation(context: Context): Boolean = getPrefs(context).getBoolean(PREF_GUARD_LOCATION, true)
    fun setGuardLocation(context: Context, enabled: Boolean) {
        getPrefs(context).edit().putBoolean(PREF_GUARD_LOCATION, enabled).apply()
        if (!enabled) privacyExecutor.execute { unlockOpsAcrossLockedApps(context, OP_LOCATION) }
    }

    fun isGuardCamera(context: Context): Boolean = getPrefs(context).getBoolean(PREF_GUARD_CAMERA, true)
    fun setGuardCamera(context: Context, enabled: Boolean) {
        getPrefs(context).edit().putBoolean(PREF_GUARD_CAMERA, enabled).apply()
        if (!enabled) privacyExecutor.execute { unlockOpsAcrossLockedApps(context, OP_CAMERA) }
    }

    fun isGuardMic(context: Context): Boolean = getPrefs(context).getBoolean(PREF_GUARD_MIC, true)
    fun setGuardMic(context: Context, enabled: Boolean) {
        getPrefs(context).edit().putBoolean(PREF_GUARD_MIC, enabled).apply()
        if (!enabled) privacyExecutor.execute { unlockOpsAcrossLockedApps(context, OP_MIC) }
    }

    fun isGuardClipboard(context: Context): Boolean = getPrefs(context).getBoolean(PREF_GUARD_CLIPBOARD, true)
    fun setGuardClipboard(context: Context, enabled: Boolean) {
        getPrefs(context).edit().putBoolean(PREF_GUARD_CLIPBOARD, enabled).apply()
        if (!enabled) privacyExecutor.execute { unlockOpsAcrossLockedApps(context, OP_CLIPBOARD) }
    }

    fun getGuardedPackages(context: Context): Set<String> {
        return getPrefs(context).getStringSet(PREF_GUARDED_PACKAGES, emptySet()) ?: emptySet()
    }

    fun isAppGuarded(context: Context, pkg: String): Boolean {
        return getGuardedPackages(context).contains(pkg)
    }

    fun setAppGuarded(context: Context, pkg: String, guarded: Boolean) {
        val current = getGuardedPackages(context).toMutableSet()
        if (guarded) {
            current.add(pkg)
        } else {
            current.remove(pkg)
        }
        getPrefs(context).edit().putStringSet(PREF_GUARDED_PACKAGES, current).apply()
        if (!guarded) {
            privacyExecutor.execute { unlockApp(context, pkg) }
        } else if (isMasterEnabled(context)) {
            privacyExecutor.execute { lockApp(context, pkg) }
        }
    }

    fun setGuardedPackages(context: Context, packages: Set<String>) {
        val oldGuarded = getGuardedPackages(context)
        getPrefs(context).edit().putStringSet(PREF_GUARDED_PACKAGES, packages).apply()
        privacyExecutor.execute {
            val removed = oldGuarded - packages
            for (pkg in removed) {
                unlockApp(context, pkg)
            }
            if (isMasterEnabled(context)) {
                val added = packages - oldGuarded
                for (pkg in added) {
                    lockApp(context, pkg)
                }
            }
        }
    }

    fun getActiveOps(context: Context): List<String> {
        val ops = mutableListOf<String>()
        if (isGuardLocation(context)) ops.addAll(OP_LOCATION)
        if (isGuardCamera(context)) ops.addAll(OP_CAMERA)
        if (isGuardMic(context)) ops.addAll(OP_MIC)
        if (isGuardClipboard(context)) ops.addAll(OP_CLIPBOARD)
        return ops
    }

    private fun parseAppOpMode(rawLine: String, op: String, isUid: Boolean): String {
        if (rawLine.isBlank() || rawLine.contains("No operations", ignoreCase = true)) return "default"
        val regex = if (isUid) {
            Regex("Uid mode:\\s*${Regex.escape(op)}:\\s*([a-z]+)", RegexOption.IGNORE_CASE)
        } else {
            Regex("${Regex.escape(op)}:\\s*([a-z]+)", RegexOption.IGNORE_CASE)
        }
        val haystack = if (isUid) rawLine else UID_MODE_STRIP_REGEX.replace(rawLine, "")
        val match = regex.find(haystack)?.groupValues?.getOrNull(1)?.lowercase()
        return if (match != null && ALLOWED_OP_MODES.contains(match)) match else "default"
    }

    private fun snapshotAndLockOps(context: Context, pkgs: Collection<String>, ops: List<String>) {
        if (pkgs.isEmpty() || ops.isEmpty()) return
        val prefs = getPrefs(context)
        val editor = prefs.edit()
        val sb = StringBuilder()

        for (pkg in pkgs) {
            if (pkg == context.packageName || !ShellUtils.isValidPackageName(pkg)) continue
            if (MultitaskingManager.isProtected(pkg, context)) continue
            val qPkg = ShellUtils.shellQuote(pkg)

            val opsToSnapshot = ops.filter { !prefs.contains("orig_op_${pkg}_$it") }
            if (opsToSnapshot.isNotEmpty()) {
                val queryCmd = opsToSnapshot.joinToString("; ") { op ->
                    "printf '%s=' '$op'; cmd appops get $qPkg $op 2>/dev/null | tr '\\n' ' '; echo ''"
                }
                val res = ShellUtils.runAsRoot(queryCmd, 5000)
                if (res.isSuccess && res.output.isNotBlank()) {
                    val modeMap = res.output.lineSequence()
                        .filter { it.contains('=') }
                        .associate { it.substringBefore('=').trim() to it.substringAfter('=').trim() }
                    for (op in opsToSnapshot) {
                        val rawLine = modeMap[op].orEmpty()
                        editor.putString("orig_op_${pkg}_$op", parseAppOpMode(rawLine, op, isUid = false))
                        editor.putString("orig_uid_op_${pkg}_$op", parseAppOpMode(rawLine, op, isUid = true))
                    }
                }
            }

            for (op in ops) {
                sb.append("cmd appops set $qPkg $op ignore; cmd appops set --uid $qPkg $op ignore; ")
            }
            currentlyLockedApps.add(pkg)
        }
        editor.apply()
        if (sb.isNotEmpty()) {
            ShellUtils.fastCmd(sb.toString())
        }
    }

    private fun restoreAndUnlockOps(context: Context, pkgs: Collection<String>, ops: List<String>, sync: Boolean = false, clearLockedFlag: Boolean = true) {
        if (pkgs.isEmpty() || ops.isEmpty()) return
        val prefs = getPrefs(context)
        val editor = prefs.edit()
        val sb = StringBuilder()

        for (pkg in pkgs) {
            if (!ShellUtils.isValidPackageName(pkg)) continue
            val qPkg = ShellUtils.shellQuote(pkg)
            for (op in ops) {
                val savedPkgMode = prefs.getString("orig_op_${pkg}_$op", "default")?.lowercase()
                val savedUidMode = prefs.getString("orig_uid_op_${pkg}_$op", "default")?.lowercase()
                val safePkgMode = if (savedPkgMode != null && ALLOWED_OP_MODES.contains(savedPkgMode)) savedPkgMode else "default"
                val safeUidMode = if (savedUidMode != null && ALLOWED_OP_MODES.contains(savedUidMode)) savedUidMode else "default"
                sb.append("cmd appops set $qPkg $op $safePkgMode; cmd appops set --uid $qPkg $op $safeUidMode; ")
                editor.remove("orig_op_${pkg}_$op")
                editor.remove("orig_uid_op_${pkg}_$op")
            }
            if (clearLockedFlag) {
                currentlyLockedApps.remove(pkg)
            }
        }
        editor.apply()
        if (sb.isNotEmpty()) {
            if (sync) {
                ShellUtils.runAsRoot(sb.toString(), 10000)
            } else {
                ShellUtils.fastCmd(sb.toString())
            }
        }
    }

    private fun unlockOpsAcrossLockedApps(context: Context, ops: List<String>) {
        val targets = currentlyLockedApps.toSet()
        if (targets.isEmpty()) return
        val clearAll = getActiveOps(context).isEmpty()
        restoreAndUnlockOps(context, targets, ops, sync = false, clearLockedFlag = clearAll)
        Log.d(TAG, "🔓 Unlocked disabled guard ops [${ops.size}] across ${targets.size} locked apps")
    }

    fun lockApp(context: Context, pkg: String) {
        if (!ShellUtils.isValidPackageName(pkg) || pkg == context.packageName) return
        if (MultitaskingManager.isProtected(pkg, context)) return
        val ops = getActiveOps(context)
        if (ops.isEmpty()) return

        snapshotAndLockOps(context, listOf(pkg), ops)
        Log.d(TAG, "🔒 Locked privacy ops for $pkg [${ops.size} ops]")
    }

    fun unlockApp(context: Context, pkg: String) {
        if (!ShellUtils.isValidPackageName(pkg)) return
        val prefs = getPrefs(context)
        val allOps = OP_LOCATION + OP_CAMERA + OP_MIC + OP_CLIPBOARD
        val ops = (getActiveOps(context) + allOps.filter { prefs.contains("orig_op_${pkg}_$it") }).distinct()
        if (ops.isEmpty()) return

        restoreAndUnlockOps(context, listOf(pkg), ops, sync = false, clearLockedFlag = true)
        Log.d(TAG, "🔓 Unlocked privacy ops for $pkg [${ops.size} ops]")
    }

    fun lockAllGuardedApps(context: Context) {
        if (!isMasterEnabled(context)) return
        val guarded = getGuardedPackages(context)
        if (guarded.isEmpty()) return
        val ops = getActiveOps(context)
        if (ops.isEmpty()) return

        snapshotAndLockOps(context, guarded, ops)
        Log.d(TAG, "🔒 Locked all guarded apps (${guarded.size} apps)")
    }

    fun unlockAllGuardedApps(context: Context, sync: Boolean = false) {
        val guarded = getGuardedPackages(context) + currentlyLockedApps
        if (guarded.isEmpty()) return
        val ops = OP_LOCATION + OP_CAMERA + OP_MIC + OP_CLIPBOARD

        restoreAndUnlockOps(context, guarded, ops, sync = sync, clearLockedFlag = true)
        currentlyLockedApps.clear()
        Log.d(TAG, "🔓 Restored all guarded apps to saved/default modes")
    }

    fun onForegroundAppTransition(context: Context, previousPkg: String, newPkg: String) {
        if (!isMasterEnabled(context)) return
        val guarded = getGuardedPackages(context)

        // If previous app left foreground and is guarded -> lock immediately (unless protected in universal whitelist)
        if (previousPkg.isNotBlank() && previousPkg != newPkg && guarded.contains(previousPkg) && !MultitaskingManager.isProtected(previousPkg, context)) {
            lockApp(context, previousPkg)
        }

        // If new foreground app is guarded -> unlock immediately for seamless user experience
        if (newPkg.isNotBlank() && (guarded.contains(newPkg) || currentlyLockedApps.contains(newPkg))) {
            unlockApp(context, newPkg)
        }
    }

    fun onScreenOff(context: Context) {
        if (!isMasterEnabled(context)) return
        lockAllGuardedApps(context)
    }

    fun onScreenOn(context: Context, currentForegroundPkg: String) {
        if (!isMasterEnabled(context)) return
        if (currentForegroundPkg.isNotBlank() && isAppGuarded(context, currentForegroundPkg)) {
            unlockApp(context, currentForegroundPkg)
        }
    }

    fun autoSelectSensitiveApps(context: Context): Set<String> {
        val pm = context.packageManager
        val installed = try {
            pm.getInstalledPackages(PackageManager.GET_PERMISSIONS)
        } catch (e: Exception) {
            emptyList()
        }

        val result = mutableSetOf<String>()
        for (pkgInfo in installed) {
            val pkg = pkgInfo.packageName
            val isSystem = (pkgInfo.applicationInfo != null && (pkgInfo.applicationInfo!!.flags and ApplicationInfo.FLAG_SYSTEM) != 0)
            // 0. Never auto-guard apps that are in the protected or universal user whitelist (e.g. WhatsApp, KeyMapper)
            if (MultitaskingManager.isProtected(pkg, context)) continue

            // 1. Check known popular sensitive apps
            if (POPULAR_SENSITIVE_PACKAGES.contains(pkg)) {
                result.add(pkg)
                continue
            }

            // 2. Non-system apps requesting sensitive dangerous permissions (Camera, Mic, GPS)
            val perms = pkgInfo.requestedPermissions
            if (!isSystem && perms != null) {
                val hasLocation = perms.contains(android.Manifest.permission.ACCESS_FINE_LOCATION) || perms.contains(android.Manifest.permission.ACCESS_COARSE_LOCATION)
                val hasCamera = perms.contains(android.Manifest.permission.CAMERA)
                val hasMic = perms.contains(android.Manifest.permission.RECORD_AUDIO)
                if (hasLocation || hasCamera || hasMic) {
                    result.add(pkg)
                }
            }
        }

        setGuardedPackages(context, result)
        return result
    }
}
