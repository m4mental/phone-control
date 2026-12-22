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
    private const val PREF_POISONED_APPOPS_HEALED_V1 = "poisoned_appops_healed_v1"
    private val RUNTIME_OP_PERMISSIONS = mapOf(
        "CAMERA" to android.Manifest.permission.CAMERA,
        "RECORD_AUDIO" to android.Manifest.permission.RECORD_AUDIO,
        "FINE_LOCATION" to android.Manifest.permission.ACCESS_FINE_LOCATION,
        "COARSE_LOCATION" to android.Manifest.permission.ACCESS_COARSE_LOCATION
    )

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

    private fun isRuntimeOp(op: String): Boolean = RUNTIME_OP_PERMISSIONS.containsKey(op)

    /**
     * Returns the safe unlocked UID AppOps mode for a runtime-permission-backed op when the
     * permission is actually granted, or null if the op is not granted/should not be touched.
     * On Android 17, `cmd appops set --uid <pkg> CAMERA default` does NOT clear `Uid mode: ignore`
     * (and leaves REVOKED_COMPAT set); restoring `foreground`/`allow` matches stock OS state.
     */
    private fun resolveGrantedRuntimeUidMode(context: Context, pkg: String, op: String): String? {
        val perm = RUNTIME_OP_PERMISSIONS[op] ?: return null
        val pm = context.packageManager
        val granted = try {
            pm.checkPermission(perm, pkg) == PackageManager.PERMISSION_GRANTED
        } catch (_: Exception) {
            false
        }
        if (!granted) return null

        return if (op == "FINE_LOCATION" || op == "COARSE_LOCATION") {
            val bgGranted = try {
                pm.checkPermission(android.Manifest.permission.ACCESS_BACKGROUND_LOCATION, pkg) == PackageManager.PERMISSION_GRANTED
            } catch (_: Exception) {
                false
            }
            if (bgGranted) "allow" else "foreground"
        } else {
            "foreground"
        }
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

            // Filter runtime ops to only those currently granted (never touch denied/missing permissions)
            val effectiveOps = ops.filter { op ->
                !isRuntimeOp(op) || resolveGrantedRuntimeUidMode(context, pkg, op) != null
            }
            if (effectiveOps.isEmpty()) continue

            val opsToSnapshot = effectiveOps.filter { !prefs.contains("orig_op_${pkg}_$it") }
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
                        val pkgMode = parseAppOpMode(rawLine, op, isUid = false)
                        val uidMode = parseAppOpMode(rawLine, op, isUid = true)
                        val grantedRuntimeUidMode = resolveGrantedRuntimeUidMode(context, pkg, op)
                        if (grantedRuntimeUidMode != null) {
                            // Never poison snapshots with stale `ignore`/`default` from prior locks
                            val safePkg = if (pkgMode == "ignore" || pkgMode == "deny") "allow" else pkgMode
                            val safeUid = if (uidMode == "allow" || uidMode == "foreground") uidMode else grantedRuntimeUidMode
                            editor.putString("orig_op_${pkg}_$op", safePkg)
                            editor.putString("orig_uid_op_${pkg}_$op", safeUid)
                        } else {
                            // Non-runtime op: avoid persisting a stale lock as original state
                            val safePkg = if (pkgMode == "ignore") "default" else pkgMode
                            val safeUid = if (uidMode == "ignore") "default" else uidMode
                            editor.putString("orig_op_${pkg}_$op", safePkg)
                            editor.putString("orig_uid_op_${pkg}_$op", safeUid)
                        }
                    }
                }
            }

            for (op in effectiveOps) {
                val grantedRuntimeUidMode = resolveGrantedRuntimeUidMode(context, pkg, op)
                if (grantedRuntimeUidMode != null) {
                    // Only restrict package mode; never set `--uid ignore` on runtime-permission ops
                    // (avoids Android 17 REVOKED_COMPAT permanent camera/mic/location lockouts).
                    sb.append("cmd appops set $qPkg $op ignore; ")
                } else {
                    sb.append("cmd appops set $qPkg $op ignore; cmd appops set --uid $qPkg $op ignore; ")
                }
            }
            currentlyLockedApps.add(pkg)
        }
        editor.apply()
        if (sb.isNotEmpty()) {
            ShellUtils.fastCmd(sb.toString())
        }
    }

    private fun restoreAndUnlockOps(context: Context, pkgs: Collection<String>, ops: List<String>, sync: Boolean = false, clearLockedFlag: Boolean = true): Boolean {
        if (pkgs.isEmpty() || ops.isEmpty()) return true
        val prefs = getPrefs(context)
        val editor = prefs.edit()
        val pkgCommands = mutableListOf<String>()

        for (pkg in pkgs) {
            if (!ShellUtils.isValidPackageName(pkg)) continue
            val qPkg = ShellUtils.shellQuote(pkg)
            val pkgSb = StringBuilder()
            for (op in ops) {
                val savedPkgMode = prefs.getString("orig_op_${pkg}_$op", null)?.lowercase()
                val savedUidMode = prefs.getString("orig_uid_op_${pkg}_$op", null)?.lowercase()
                val grantedRuntimeUidMode = resolveGrantedRuntimeUidMode(context, pkg, op)

                if (isRuntimeOp(op)) {
                    if (grantedRuntimeUidMode != null) {
                        val safePkgMode = when (savedPkgMode) {
                            "allow", "default", "foreground" -> savedPkgMode
                            else -> "allow"
                        }
                        val safeUidMode = when (savedUidMode) {
                            "allow", "foreground" -> savedUidMode
                            else -> grantedRuntimeUidMode
                        }
                        pkgSb.append("cmd appops set --uid $qPkg $op $safeUidMode; cmd appops set $qPkg $op $safePkgMode; ")
                    }
                    // If permission is not granted, do not touch/escalate it
                } else {
                    val safePkgMode = if (savedPkgMode != null && ALLOWED_OP_MODES.contains(savedPkgMode) && savedPkgMode != "ignore") savedPkgMode else "default"
                    val safeUidMode = if (savedUidMode != null && ALLOWED_OP_MODES.contains(savedUidMode) && savedUidMode != "ignore") savedUidMode else "default"
                    pkgSb.append("cmd appops set $qPkg $op $safePkgMode; cmd appops set --uid $qPkg $op $safeUidMode; ")
                }
                editor.remove("orig_op_${pkg}_$op")
                editor.remove("orig_uid_op_${pkg}_$op")
            }
            if (pkgSb.isNotEmpty()) {
                pkgCommands.add(pkgSb.toString())
            }
            if (clearLockedFlag) {
                currentlyLockedApps.remove(pkg)
            }
        }
        editor.apply()
        if (pkgCommands.isEmpty()) return true

        return if (sync) {
            var allOk = true
            for (chunk in pkgCommands.chunked(5)) {
                val res = ShellUtils.runAsRoot(chunk.joinToString(""), 15000)
                if (!res.isSuccess) allOk = false
            }
            allOk
        } else {
            for (chunk in pkgCommands.chunked(5)) {
                ShellUtils.fastCmd(chunk.joinToString(""))
            }
            true
        }
    }

    /**
     * One-time self-healing repair for devices upgraded from prior versions where
     * `Uid mode: <OP>: ignore` (and Android 17 REVOKED_COMPAT) got poisoned into
     * `orig_uid_op_*` / `orig_op_*` preferences and locked out Camera/Mic/Location/Clipboard.
     */
    fun healPoisonedAppOpsIfNeeded(context: Context) {
        val prefs = getPrefs(context)
        if (prefs.getBoolean(PREF_POISONED_APPOPS_HEALED_V1, false)) return

        val allOps = OP_LOCATION + OP_CAMERA + OP_MIC + OP_CLIPBOARD
        val editor = prefs.edit()
        val pkgsFromSaved = mutableSetOf<String>()
        for ((key, value) in prefs.all) {
            if (key.startsWith("orig_op_") || key.startsWith("orig_uid_op_")) {
                val strVal = (value as? String)?.lowercase()
                if (strVal == "ignore" || (strVal == "default" && RUNTIME_OP_PERMISSIONS.keys.any { key.endsWith("_$it") })) {
                    editor.remove(key)
                }
                val prefix = if (key.startsWith("orig_uid_op_")) "orig_uid_op_" else "orig_op_"
                val remainder = key.removePrefix(prefix)
                allOps.firstOrNull { remainder.endsWith("_$it") }?.let { op ->
                    pkgsFromSaved.add(remainder.removeSuffix("_$op"))
                }
            }
        }
        editor.apply()

        val pm = context.packageManager
        val targets = (getGuardedPackages(context) +
            MultitaskingManager.protectedApps +
            MultitaskingManager.getUserWhitelist(context) +
            pkgsFromSaved)
            .filter { pkg ->
                pkg != context.packageName &&
                    ShellUtils.isValidPackageName(pkg) &&
                    try { pm.getApplicationInfo(pkg, 0); true } catch (_: Exception) { false }
            }
            .toSet()

        val ok = if (targets.isNotEmpty()) {
            restoreAndUnlockOps(context, targets, allOps, sync = true, clearLockedFlag = true)
        } else {
            true
        }

        if (ok) {
            Log.i(TAG, "🩺 Healed poisoned AppOps across ${targets.size} packages")
            prefs.edit().putBoolean(PREF_POISONED_APPOPS_HEALED_V1, true).apply()
        } else {
            Log.w(TAG, "⚠️ Partial failure healing poisoned AppOps across ${targets.size} packages; will retry next startup")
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
