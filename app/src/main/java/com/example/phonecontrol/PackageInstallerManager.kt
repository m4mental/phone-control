package com.example.phonecontrol

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipInputStream

object PackageInstallerManager {

    data class InstallResult(
        val success: Boolean,
        val message: String,
        val rawOutput: String,
        val isSignatureConflict: Boolean = false,
        val isDowngradeConflict: Boolean = false,
        val isBackupFailed: Boolean = false,
        val conflictPackage: String? = null,
        val installedPackage: String? = null,
        val backupPath: String? = null,
        val failureTitle: String? = null,
        val failureExplanation: String? = null
    )

    data class ApkInspection(
        val appName: String,
        val packageName: String,
        val sharedUserId: String?,
        val splitNames: List<String>,
        val incomingVersionName: String,
        val incomingVersionCode: Long,
        val installedVersionName: String?,
        val installedVersionCode: Long?,
        val minSdk: Int,
        val minSdkLabel: String,
        val targetSdk: Int,
        val targetSdkLabel: String,
        val maxSdk: Int?,
        val maxSdkLabel: String,
        val packageTypeLabel: String,
        val fileSizeFormatted: String,
        val icon: Drawable?,
        val sensitivePermissions: List<String>,
        val trackers: List<String>,
        val isInstalled: Boolean,
        val isDowngrade: Boolean,
        val isSameVersion: Boolean,
        val isGhostPackage: Boolean = false,
        val isSignatureMismatch: Boolean = false,
        val isRootModule: Boolean = false,
        val moduleAuthor: String? = null,
        val moduleDescription: String? = null,
        val hasHighRiskPermissions: Boolean = false,
        val totalPermissionsCount: Int = 0,
        val allPermissions: List<String> = emptyList()
    )

    data class DeviceUser(
        val id: Int,
        val name: String,
        val isRunning: Boolean
    )

    fun getDeviceUsers(): List<DeviceUser> {
        val list = mutableListOf<DeviceUser>()
        val res = ShellUtils.runAsRoot("pm list users", 5000)
        if (res.isSuccess) {
            val regex = Regex("""UserInfo\{(\d+):([^:]+):[0-9a-fA-F]+\}(\s+running)?""")
            for (match in regex.findAll(res.output)) {
                val id = match.groupValues[1].toIntOrNull() ?: continue
                val name = match.groupValues[2].trim()
                val isRunning = match.groupValues[3].isNotBlank()
                list.add(DeviceUser(id, name, isRunning))
            }
        }
        if (list.isEmpty()) {
            list.add(DeviceUser(0, "Owner", true))
        }
        return list
    }

    /**
     * Checks if a split APK matches current device architecture (ABI) and display density.
     */
    fun isSplitRecommended(splitName: String, context: Context): Boolean {
        val lower = splitName.lowercase()
        // 1. Base / master APKs are mandatory
        if (lower.startsWith("base") || lower == "base" || lower.contains("master")) return true

        // 2. ABI / CPU Architecture matching
        val supportedAbis = android.os.Build.SUPPORTED_ABIS.map { it.lowercase().replace("-", "_") }
        val primaryAbi = supportedAbis.firstOrNull() ?: "arm64_v8a"
        val allKnownAbis = listOf("arm64_v8a", "armeabi_v7a", "armeabi", "x86_64", "x86", "mips", "mips64")
        val foundAbi = allKnownAbis.firstOrNull { lower.contains(it) || lower.contains(it.replace("_", "-")) }
        if (foundAbi != null) {
            return supportedAbis.contains(foundAbi) && (foundAbi == primaryAbi || !supportedAbis.contains(primaryAbi))
        }

        // 3. Screen density matching
        val densityDpi = context.resources.displayMetrics.densityDpi
        val densityMap = mapOf(
            "ldpi" to 120, "mdpi" to 160, "tvdpi" to 213, "hdpi" to 240,
            "xhdpi" to 320, "xxhdpi" to 480, "xxxhdpi" to 640
        )
        val foundDensity = densityMap.keys.firstOrNull { lower.contains(it) }
        if (foundDensity != null) {
            val splitDpi = densityMap[foundDensity] ?: 480
            return Math.abs(densityDpi - splitDpi) <= 160
        }

        // 4. Languages, features, etc. remain included by default
        return true
    }

    fun createFallbackInspection(fileName: String): ApkInspection {
        val cleanName = fileName.substringBeforeLast(".")
        return ApkInspection(
            appName = cleanName,
            packageName = cleanName,
            sharedUserId = null,
            splitNames = emptyList(),
            incomingVersionName = "1.0",
            incomingVersionCode = 1L,
            installedVersionName = null,
            installedVersionCode = null,
            minSdk = 21,
            minSdkLabel = "API 21+",
            targetSdk = 34,
            targetSdkLabel = "API 34",
            maxSdk = null,
            maxSdkLabel = "No Limit",
            packageTypeLabel = "Direct Package",
            fileSizeFormatted = "--",
            icon = null,
            sensitivePermissions = emptyList(),
            trackers = emptyList(),
            isInstalled = false,
            isDowngrade = false,
            isSameVersion = false,
            isGhostPackage = false,
            isSignatureMismatch = false,
            isRootModule = false,
            moduleAuthor = null,
            moduleDescription = null
        )
    }

    /**
     * Extracts signature cert hashes from an APK file.
     */
    fun getSignaturesFromApk(context: Context, apkFile: File): List<String> {
        return try {
            val pm = context.packageManager
            val pi = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES)
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.GET_SIGNATURES)
            }
            val sigs = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                val signers = pi?.signingInfo?.apkContentsSigners
                if (!signers.isNullOrEmpty()) {
                    signers.map { it.toCharsString() }
                } else {
                    pi?.signingInfo?.signingCertificateHistory?.map { it.toCharsString() }
                }
            } else {
                @Suppress("DEPRECATION")
                pi?.signatures?.map { it.toCharsString() }
            }
            sigs ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * Extracts signature cert hashes from an already installed package.
     */
    fun getSignaturesFromInstalled(context: Context, packageName: String): List<String> {
        return try {
            val pm = context.packageManager
            val pi = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(packageName, PackageManager.GET_SIGNATURES)
            }
            val sigs = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                val signers = pi.signingInfo?.apkContentsSigners
                if (!signers.isNullOrEmpty()) {
                    signers.map { it.toCharsString() }
                } else {
                    pi.signingInfo?.signingCertificateHistory?.map { it.toCharsString() }
                }
            } else {
                @Suppress("DEPRECATION")
                pi.signatures?.map { it.toCharsString() }
            }
            sigs ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * Completely uninstalls a package across all system user profiles (User 0, work profile, private space),
     * clears data, and cleans residual caches to prevent signature mismatch loops.
     */
    fun purgePackageCompletely(packageName: String): Boolean {
        if (!ShellUtils.isValidPackageName(packageName)) return false
        val qPkg = ShellUtils.shellQuote(packageName)
        try {
            // 1. Force-stop running processes
            ShellUtils.runAsRoot("am force-stop $qPkg 2>/dev/null", 5000)
            // 2. Clear application data & cache
            ShellUtils.runAsRoot("pm clear $qPkg 2>/dev/null", 10000)
            // 3. Uninstall default user package
            ShellUtils.runAsRoot("pm uninstall $qPkg 2>/dev/null", 20000)
            // 4. Uninstall across all discovered user profiles (user 0, work profile, private space)
            val userListRes = ShellUtils.runAsRoot("pm list users 2>/dev/null", 5000).output
            val userIds = Regex("UserInfo\\{(\\d+)").findAll(userListRes).map { it.groupValues[1] }.toList()
            for (uid in userIds) {
                ShellUtils.runAsRoot("pm uninstall --user $uid $qPkg 2>/dev/null", 15000)
            }
            // 5. Sweep any leftover data/code directories in /data/data and /data/user
            ShellUtils.runAsRoot("rm -rf /data/data/$qPkg /data/user/*/$qPkg /data/user_de/*/$qPkg 2>/dev/null", 10000)
            // 6. Verify if package still exists in system package registry
            val verifyRes = ShellUtils.runAsRoot("pm list packages -u $qPkg 2>/dev/null", 5000).output
            val stillExists = verifyRes.lines().any { it.trim() == "package:$packageName" }
            return !stillExists
        } catch (e: Exception) {
            Log.e("PackageInstaller", "purgePackageCompletely error for $packageName", e)
            return false
        }
    }

    fun getAndroidCodename(sdk: Int): String {
        return when (sdk) {
            36 -> "Android 16"
            35 -> "Android 15"
            34 -> "Android 14"
            33 -> "Android 13"
            32 -> "Android 12L"
            31 -> "Android 12"
            30 -> "Android 11"
            29 -> "Android 10"
            28 -> "Android 9.0 Pie"
            27 -> "Android 8.1 Oreo"
            26 -> "Android 8.0 Oreo"
            25 -> "Android 7.1 Nougat"
            24 -> "Android 7.0 Nougat"
            23 -> "Android 6.0 Marshmallow"
            22 -> "Android 5.1 Lollipop"
            21 -> "Android 5.0 Lollipop"
            else -> if (sdk > 36) "Android API $sdk" else "API $sdk"
        }
    }

    private val TRACKER_PATTERNS by lazy {
        mapOf(
            "Google AdMob" to listOf("Y29tL2dvb2dsZS9hbmRyb2lkL2dtcy9hZHM=", "Y29tLmdvb2dsZS5hbmRyb2lkLmdtcy5hZHM="),
            "Firebase Analytics" to listOf("Y29tL2dvb2dsZS9maXJlYmFzZS9hbmFseXRpY3M=", "Y29tLmdvb2dsZS5maXJlYmFzZS5hbmFseXRpY3M="),
            "Meta / Facebook Ads" to listOf("Y29tL2ZhY2Vib29rL2Fkcw==", "Y29tL2ZhY2Vib29rL2FwcGV2ZW50cw=="),
            "AppsFlyer" to listOf("Y29tL2FwcHNmbHllcg=="),
            "Adjust" to listOf("Y29tL2FkanVzdC9zZGs="),
            "Unity Ads" to listOf("Y29tL3VuaXR5M2QvYWRz", "Y29tL3VuaXR5M2Qvc2VydmljZXM="),
            "AppLovin" to listOf("Y29tL2FwcGxvdmlu"),
            "IronSource" to listOf("Y29tL2lyb25zb3VyY2U="),
            "ByteDance / Pangle" to listOf("Y29tL2J5dGVkYW5jZS9zZGsvb3BlbmFkc2Rr", "Y29tL2J5dGVkYW5jZS9zZGs="),
            "InMobi" to listOf("Y29tL2lubW9iaQ=="),
            "Vungle" to listOf("Y29tL3Z1bmdsZQ=="),
            "Branch Metrics" to listOf("aW8vYnJhbmNo"),
            "Flurry" to listOf("Y29tL2ZsdXJyeQ=="),
            "Chartboost" to listOf("Y29tL2NoYXJ0Ym9vc3Q=")
        ).mapValues { (_, b64List) ->
            b64List.map { String(android.util.Base64.decode(it, android.util.Base64.DEFAULT), Charsets.UTF_8) }
        }
    }

    val SENSITIVE_PERMISSION_MAP = mapOf(
        // High-Risk Privileged & System
        "android.permission.BIND_ACCESSIBILITY_SERVICE" to "♿ Accessibility Service",
        "android.permission.WRITE_SECURE_SETTINGS" to "⚙️ Write Secure Settings",
        "android.permission.INTERACT_ACROSS_USERS" to "👤 Cross-User Control",
        "android.permission.INTERACT_ACROSS_USERS_FULL" to "👤 Full Cross-User Control",
        "android.permission.BIND_NOTIFICATION_LISTENER_SERVICE" to "🔔 Notification Listener",
        "android.permission.ACCESS_NOTIFICATION_POLICY" to "🔕 Do Not Disturb Control",
        "android.permission.BIND_DEVICE_ADMIN" to "🛡️ Device Admin Rights",
        "android.permission.DEVICE_POWER" to "⚡ Device Power Control",
        "android.permission.REBOOT" to "🔄 Device Reboot",
        "android.permission.REQUEST_INSTALL_PACKAGES" to "📦 Install Other Apps",
        "android.permission.DUMP" to "🧠 System Memory Dump",
        "android.permission.READ_LOGS" to "📜 System Logs (Logcat)",
        "com.termux.permission.RUN_COMMAND" to "💻 Run Termux Commands",
        "rikka.shizuku.permission.USE_SHIZUKU" to "⚡ Shizuku Privileged API",
        "moe.shizuku.manager.permission.API_V23" to "⚡ Shizuku Service Access",

        // Privacy & Device Sensors
        "android.permission.CAMERA" to "📷 Camera",
        "android.permission.RECORD_AUDIO" to "🎙️ Microphone",
        "android.permission.ACCESS_FINE_LOCATION" to "📍 Precise Location",
        "android.permission.ACCESS_COARSE_LOCATION" to "📍 Coarse Location",
        "android.permission.ACCESS_BACKGROUND_LOCATION" to "📍 Background Location",
        "android.permission.READ_CONTACTS" to "👥 Contacts (Read)",
        "android.permission.WRITE_CONTACTS" to "👥 Contacts (Write)",
        "android.permission.READ_CALL_LOG" to "📞 Call Log (Read)",
        "android.permission.WRITE_CALL_LOG" to "📞 Call Log (Write)",
        "android.permission.READ_SMS" to "💬 SMS (Read)",
        "android.permission.SEND_SMS" to "💬 SMS (Send)",
        "android.permission.RECEIVE_SMS" to "💬 SMS (Receive)",

        // Storage & Device State
        "android.permission.READ_EXTERNAL_STORAGE" to "📁 Storage (Read)",
        "android.permission.WRITE_EXTERNAL_STORAGE" to "📁 Storage (Write)",
        "android.permission.MANAGE_EXTERNAL_STORAGE" to "📁 Full Storage Access",
        "android.permission.READ_MEDIA_IMAGES" to "🖼️ Photos & Images",
        "android.permission.READ_MEDIA_VIDEO" to "🎬 Videos",
        "android.permission.READ_MEDIA_AUDIO" to "🎵 Audio Files",
        "android.permission.SYSTEM_ALERT_WINDOW" to "🪟 Draw Over Apps",
        "android.permission.PACKAGE_USAGE_STATS" to "📊 Usage Statistics",
        "android.permission.QUERY_ALL_PACKAGES" to "🔍 Query All Apps"
    )

    val HIGH_RISK_PERMISSIONS = setOf(
        "android.permission.BIND_ACCESSIBILITY_SERVICE",
        "android.permission.WRITE_SECURE_SETTINGS",
        "android.permission.INTERACT_ACROSS_USERS",
        "android.permission.INTERACT_ACROSS_USERS_FULL",
        "android.permission.BIND_NOTIFICATION_LISTENER_SERVICE",
        "android.permission.BIND_DEVICE_ADMIN",
        "android.permission.REQUEST_INSTALL_PACKAGES",
        "android.permission.DUMP",
        "android.permission.READ_LOGS",
        "android.permission.DEVICE_POWER",
        "android.permission.REBOOT",
        "com.termux.permission.RUN_COMMAND",
        "rikka.shizuku.permission.USE_SHIZUKU",
        "moe.shizuku.manager.permission.API_V23",
        "android.permission.RECORD_AUDIO",
        "android.permission.CAMERA",
        "android.permission.ACCESS_BACKGROUND_LOCATION",
        "android.permission.READ_SMS",
        "android.permission.SEND_SMS",
        "android.permission.RECEIVE_SMS",
        "android.permission.MANAGE_EXTERNAL_STORAGE"
    )

    data class StoppageDiagnostic(
        val title: String,
        val explanation: String,
        val isSignatureConflict: Boolean = false,
        val isDowngradeConflict: Boolean = false
    )

    fun diagnoseStoppage(rawOutput: String, incomingCode: Long, installedCode: Long): StoppageDiagnostic {
        val out = rawOutput.lowercase()
        return when {
            out.contains("install_failed_update_incompatible") -> {
                StoppageDiagnostic(
                    title = "Signature Mismatch Conflict",
                    explanation = "The APK signature does not match the app currently installed on your device (e.g. Play Store vs Modded/Debug build). Android's package manager blocks overwriting differing certificates.",
                    isSignatureConflict = true
                )
            }
            out.contains("install_failed_shared_user_incompatible") -> {
                StoppageDiagnostic(
                    title = "Shared User ID Incompatibility",
                    explanation = "This app declares a sharedUserId that conflicts with another application already installed using a different signing certificate.",
                    isSignatureConflict = true
                )
            }
            out.contains("install_failed_version_downgrade") || (incomingCode > 0 && installedCode > 0 && incomingCode < installedCode) -> {
                StoppageDiagnostic(
                    title = "Version Downgrade Blocked",
                    explanation = "The incoming package (Build $incomingCode) is an older version than currently installed (Build $installedCode). Android strictly blocks downgrades to prevent internal database corruption.",
                    isDowngradeConflict = true
                )
            }
            out.contains("install_failed_deprecated_sdk_version") || out.contains("requires higher sdk") -> {
                StoppageDiagnostic(
                    title = "Target SDK Too Low (Blocked by Android 14+)",
                    explanation = "This application targets an obsolete Android version. Modern Android blocks installing apps with targetSdk below minimum platform security requirements.",
                    isDowngradeConflict = false
                )
            }
            out.contains("install_failed_no_matching_abis") -> {
                StoppageDiagnostic(
                    title = "CPU Architecture Incompatible",
                    explanation = "The native C/C++ libraries inside this APK were compiled for an incompatible CPU architecture (e.g. 32-bit ARM on a 64-bit device).",
                    isDowngradeConflict = false
                )
            }
            out.contains("install_failed_conflicting_provider") -> {
                val match = Regex("already published by ([a-zA-Z0-9_.]+)", RegexOption.IGNORE_CASE).find(rawOutput)
                val conflictPkg = match?.groupValues?.get(1)
                StoppageDiagnostic(
                    title = "Content Provider Conflict",
                    explanation = if (!conflictPkg.isNullOrBlank()) {
                        "This app declares a ContentProvider authority already published by '$conflictPkg'. Android blocks co-existence unless '$conflictPkg' is replaced."
                    } else {
                        "Another app installed on your phone already owns the ContentProvider authority declared in this APK's manifest."
                    },
                    isSignatureConflict = true,
                    isDowngradeConflict = false
                )
            }
            out.contains("install_failed_duplicate_permission") -> {
                val match = Regex("already owned by ([a-zA-Z0-9_.]+)", RegexOption.IGNORE_CASE).find(rawOutput)
                val conflictPkg = match?.groupValues?.get(1)
                StoppageDiagnostic(
                    title = "Duplicate Permission Conflict",
                    explanation = if (!conflictPkg.isNullOrBlank()) {
                        "This package attempts to redeclare a signature permission already owned by '$conflictPkg'. Android blocks installing them together because their signatures differ. '$conflictPkg' must be uninstalled first."
                    } else {
                        "This package attempts to redeclare a permission already owned by another installed application with a different signature."
                    },
                    isSignatureConflict = true,
                    isDowngradeConflict = false
                )
            }
            out.contains("install_parse_failed") -> {
                StoppageDiagnostic(
                    title = "Corrupt or Malformed APK",
                    explanation = "Android was unable to parse the AndroidManifest.xml. The APK file may be incomplete, corrupted during download, or encrypted.",
                    isDowngradeConflict = false
                )
            }
            else -> {
                StoppageDiagnostic(
                    title = "Installation Stoppage Detected",
                    explanation = if (rawOutput.isNotBlank()) rawOutput.trim() else "The package installer encountered an unexpected system rejection.",
                    isSignatureConflict = false,
                    isDowngradeConflict = false
                )
            }
        }
    }

    fun openPackageStream(context: Context, uri: Uri): java.io.InputStream? {
        return try {
            if (uri.scheme == "file" || uri.scheme == null) {
                val filePath = uri.path ?: uri.toString().removePrefix("file://")
                val f = File(filePath)
                if (f.exists() && f.canRead()) {
                    java.io.FileInputStream(f)
                } else {
                    context.contentResolver.openInputStream(uri)
                        ?: if (f.exists()) java.io.FileInputStream(f) else null
                }
            } else {
                context.contentResolver.openInputStream(uri)
                    ?: if (uri.path != null) java.io.FileInputStream(File(uri.path!!)) else null
            }
        } catch (e: Exception) {
            Log.e("PackageInstaller", "Error in openPackageStream: ${e.message}")
            if (uri.path != null) {
                try { java.io.FileInputStream(File(uri.path!!)) } catch (ex: Exception) { null }
            } else null
        }
    }

    /**
     * Inspects an APK or bundle before installation.
     * Extracts package identity, sharedUserId, split modules, SDK levels, dangerous permissions, and scans for tracking SDKs.
     */
    fun inspectApk(context: Context, uri: Uri, fileName: String): ApkInspection? {
        val lowerName = fileName.lowercase()
        val tempInspect = File(context.cacheDir, "temp_inspect_${System.currentTimeMillis()}.apk")
        val detectedSplits = mutableListOf<String>()

        val directFile = if (uri.scheme == "file" || uri.scheme == null) {
            val filePath = uri.path ?: uri.toString().removePrefix("file://")
            val f = File(filePath)
            if (f.exists() && f.canRead() && f.length() > 0) f else null
        } else null

        val inspectFile = if (directFile != null && lowerName.endsWith(".apk")) {
            directFile
        } else {
            tempInspect
        }

        try {
            if (lowerName.endsWith(".apk")) {
                if (inspectFile === tempInspect) {
                    openPackageStream(context, uri)?.use { input ->
                        FileOutputStream(tempInspect).use { output ->
                            input.copyTo(output)
                        }
                    }
                }
            } else {
                // Zip bundle (.apks, .xapk, .apkm, .aab, or Magisk/KernelSU/APatch root module .zip)
                val inspectExtractDir = File(context.cacheDir, "inspect_bundle_${System.currentTimeMillis()}")
                inspectExtractDir.mkdirs()
                var hasDirectManifest = false
                var modulePropText: String? = null
                var moduleIconDrawable: Drawable? = null
                val totalBytesCounter = longArrayOf(0L)
                var entryCount = 0
                try {
                    openPackageStream(context, uri)?.use { stream ->
                        ZipInputStream(stream).use { zis ->
                            var entry = zis.nextEntry
                            while (entry != null) {
                                entryCount++
                                if (entryCount > 2000) {
                                    throw java.io.IOException("Archive exceeds maximum entry count")
                                }
                                val name = entry.name.lowercase()
                                val cleanEntryName = entry.name.trimStart('/')
                                if (!entry.isDirectory) {
                                    if (cleanEntryName.equals("module.prop", ignoreCase = true) ||
                                        (cleanEntryName.endsWith("/module.prop", ignoreCase = true) && cleanEntryName.count { it == '/' } == 1)) {
                                        val propBytes = readStreamBounded(zis, 64L * 1024L)
                                        if (propBytes != null) {
                                            modulePropText = String(propBytes, Charsets.UTF_8)
                                        }
                                    } else if (cleanEntryName.equals("icon.png", ignoreCase = true) ||
                                        (cleanEntryName.endsWith("/icon.png", ignoreCase = true) && cleanEntryName.count { it == '/' } == 1)) {
                                        try {
                                            val iconBytes = readStreamBounded(zis, 2L * 1024L * 1024L)
                                            val bmp = if (iconBytes != null) decodeBoundedBitmap(iconBytes, 256) else null
                                            if (bmp != null) {
                                                moduleIconDrawable = BitmapDrawable(context.resources, bmp)
                                            }
                                        } catch (_: Exception) {}
                                    } else if (name == "androidmanifest.xml") {
                                        hasDirectManifest = true
                                    } else if (name.endsWith(".apk")) {
                                        val cleanName = File(entry.name).nameWithoutExtension
                                        detectedSplits.add(cleanName)
                                        val out = File(inspectExtractDir, File(entry.name).name)
                                        FileOutputStream(out).use { fos ->
                                            copyStreamBounded(
                                                zis,
                                                fos,
                                                maxEntryBytes = 1024L * 1024L * 1024L,
                                                maxTotalBytes = 2L * 1024L * 1024L * 1024L,
                                                totalCounter = totalBytesCounter
                                            )
                                        }
                                    }
                                }
                                zis.closeEntry()
                                entry = zis.nextEntry
                            }
                        }
                    }

                    // If module.prop was found, this is a Magisk / KernelSU / APatch Root Module!
                    if (!modulePropText.isNullOrBlank()) {
                        val props = mutableMapOf<String, String>()
                        modulePropText?.lines()?.forEach { line ->
                            val trimmed = line.trim()
                            if (trimmed.isNotBlank() && !trimmed.startsWith("#") && trimmed.contains("=")) {
                                val key = trimmed.substringBefore("=").trim()
                                val value = trimmed.substringAfter("=").trim()
                                props[key] = value
                            }
                        }

                        val modId = props["id"] ?: fileName.substringBeforeLast(".")
                        val modName = props["name"] ?: modId
                        val modVersion = props["version"] ?: "1.0"
                        val modVersionCode = props["versionCode"]?.toLongOrNull() ?: 1L
                        val modAuthor = props["author"] ?: "Unknown"
                        val modDesc = props["description"] ?: "Magisk / KernelSU / APatch Root Module"

                        val sizeBytes = try {
                            context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: 0L
                        } catch (_: Exception) { 0L }
                        val sizeFormatted = String.format(java.util.Locale.US, "%.1f MB", sizeBytes / (1024.0 * 1024.0))

                        // Check if module is currently installed in /data/adb/modules/<modId>
                        val qModId = ShellUtils.shellQuote(modId)
                        val installedCheck = ShellUtils.runAsRoot("[ -d /data/adb/modules/$qModId ] && echo 'installed'", 3000)
                        val isModInstalled = installedCheck.output.contains("installed")
                        var installedModVer: String? = null
                        var installedModVerCode: Long? = null
                        if (isModInstalled) {
                            val readModProp = ShellUtils.runAsRoot("cat /data/adb/modules/$qModId/module.prop 2>/dev/null", 3000)
                            readModProp.output.lines().forEach { l ->
                                if (l.startsWith("version=")) installedModVer = l.substringAfter("version=").trim()
                                if (l.startsWith("versionCode=")) installedModVerCode = l.substringAfter("versionCode=").trim().toLongOrNull()
                            }
                        }

                        return ApkInspection(
                            appName = modName,
                            packageName = modId,
                            sharedUserId = null,
                            splitNames = emptyList(),
                            incomingVersionName = modVersion,
                            incomingVersionCode = modVersionCode,
                            installedVersionName = installedModVer,
                            installedVersionCode = installedModVerCode,
                            minSdk = 0,
                            minSdkLabel = "Magisk / KSU",
                            targetSdk = 0,
                            targetSdkLabel = "Root System",
                            maxSdk = null,
                            maxSdkLabel = "APatch / Any",
                            packageTypeLabel = "🔥 Root Module (.zip)",
                            fileSizeFormatted = sizeFormatted,
                            icon = moduleIconDrawable,
                            sensitivePermissions = listOf("⚡ Root Execution", "🗂️ System Overlay/Hooks"),
                            trackers = emptyList(),
                            isInstalled = isModInstalled,
                            isDowngrade = isModInstalled && installedModVerCode != null && modVersionCode < installedModVerCode!!,
                            isSameVersion = isModInstalled && installedModVerCode != null && modVersionCode == installedModVerCode!!,
                            isGhostPackage = false,
                            isSignatureMismatch = false,
                            isRootModule = true,
                            moduleAuthor = modAuthor,
                            moduleDescription = modDesc
                        )
                    }

                    val extractedApks = inspectExtractDir.listFiles { _, name -> name.endsWith(".apk", ignoreCase = true) } ?: emptyArray()
                    if (extractedApks.isNotEmpty()) {
                        // Select true base APK:
                        // 1. Explicitly base.apk
                        // 2. Non-config/non-split standalone APK
                        // 3. Largest APK size (base APK contains majority of dex code/resources)
                        val bestBase = extractedApks.firstOrNull { it.name.equals("base.apk", ignoreCase = true) }
                            ?: extractedApks.firstOrNull { !it.name.contains("config", ignoreCase = true) && !it.name.contains("split", ignoreCase = true) }
                            ?: extractedApks.maxByOrNull { it.length() }

                        if (bestBase != null && bestBase.exists() && bestBase.length() > 0) {
                            bestBase.copyTo(tempInspect, overwrite = true)
                        }
                    } else if (hasDirectManifest) {
                        openPackageStream(context, uri)?.use { input ->
                            FileOutputStream(tempInspect).use { output ->
                                input.copyTo(output)
                            }
                        }
                    }
                } finally {
                    inspectExtractDir.deleteRecursively()
                }
            }

            Log.d("PackageInstaller", "inspectApk: file=${fileName}, tempLen=${inspectFile.length()}")
            if (!inspectFile.exists() || inspectFile.length() == 0L) {
                Log.e("PackageInstaller", "inspectApk: inspectFile is empty or missing")
                return null
            }

            val pm = context.packageManager
            var pkgInfo = try {
                pm.getPackageArchiveInfo(inspectFile.absolutePath, PackageManager.GET_PERMISSIONS)
            } catch (e: Exception) { null }
            if (pkgInfo == null) {
                pkgInfo = try {
                    pm.getPackageArchiveInfo(inspectFile.absolutePath, 0)
                } catch (e: Exception) { null }
            }
            if (pkgInfo == null) {
                Log.e("PackageInstaller", "inspectApk: getPackageArchiveInfo returned null for ${inspectFile.absolutePath}")
                return null
            }
            pkgInfo.applicationInfo?.sourceDir = inspectFile.absolutePath
            pkgInfo.applicationInfo?.publicSourceDir = inspectFile.absolutePath

            val appName = try {
                pkgInfo.applicationInfo?.loadLabel(pm)?.toString() ?: pkgInfo.packageName
            } catch (e: Exception) {
                pkgInfo.packageName
            }
            val icon = try {
                pkgInfo.applicationInfo?.loadIcon(pm)
            } catch (e: Exception) {
                null
            }

            val packageName = pkgInfo.packageName
            val sharedUserId = pkgInfo.sharedUserId

            // Also check splitNames inside pkgInfo
            val manifestSplits = pkgInfo.splitNames?.filterNotNull() ?: emptyList()
            for (s in manifestSplits) {
                if (!detectedSplits.contains(s)) detectedSplits.add(s)
            }

            val incomingVersionName = pkgInfo.versionName ?: "1.0"
            val incomingVersionCode = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                pkgInfo.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                pkgInfo.versionCode.toLong()
            }

            val minSdk = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
                pkgInfo.applicationInfo?.minSdkVersion ?: 21
            } else 21
            val targetSdk = pkgInfo.applicationInfo?.targetSdkVersion ?: 33

            val minSdkLabel = "API $minSdk\n(${getAndroidCodename(minSdk)})"
            val targetSdkLabel = "API $targetSdk\n(${getAndroidCodename(targetSdk)})"

            val sizeBytes = try {
                context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: inspectFile.length()
            } catch (e: Exception) {
                inspectFile.length()
            }
            val sizeFormatted = String.format(java.util.Locale.US, "%.1f MB", sizeBytes / (1024.0 * 1024.0))

            // Check if installed on device
            val installedPkgInfo = try {
                pm.getPackageInfo(packageName, 0)
            } catch (e: Exception) {
                null
            }

            val isInstalled = installedPkgInfo != null
            val isGhostPackage = if (!isInstalled && ShellUtils.isValidPackageName(packageName)) {
                try {
                    val qPkg = ShellUtils.shellQuote(packageName)
                    val res = ShellUtils.runAsRoot("pm list packages -u $qPkg 2>/dev/null", 3000).output
                    res.lines().any { it.trim() == "package:$packageName" }
                } catch (e: Exception) {
                    false
                }
            } else false
            val installedVersionName = installedPkgInfo?.versionName
            val installedVersionCode = if (installedPkgInfo != null) {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                    installedPkgInfo.longVersionCode
                } else {
                    @Suppress("DEPRECATION")
                    installedPkgInfo.versionCode.toLong()
                }
            } else null

            val isDowngrade = isInstalled && (installedVersionCode != null && incomingVersionCode < installedVersionCode)
            val isSameVersion = isInstalled && (installedVersionCode != null && incomingVersionCode == installedVersionCode)

            // Signature Mismatch Pre-detection
            val installedSignatures = if (isInstalled) {
                getSignaturesFromInstalled(context, packageName)
            } else emptyList()
            val incomingSignatures = getSignaturesFromApk(context, inspectFile)
            val isSignatureMismatch = isInstalled && installedSignatures.isNotEmpty() && incomingSignatures.isNotEmpty() &&
                    !installedSignatures.any { instSig -> incomingSignatures.contains(instSig) }

            // Permissions
            val requestedPerms = pkgInfo.requestedPermissions ?: emptyArray()
            val sensitiveList = mutableListOf<String>()
            var hasHighRisk = false
            for (perm in requestedPerms) {
                val label = SENSITIVE_PERMISSION_MAP[perm]
                if (label != null && !sensitiveList.contains(label)) {
                    sensitiveList.add(label)
                }
                if (HIGH_RISK_PERMISSIONS.contains(perm)) {
                    hasHighRisk = true
                }
            }

            // Max SDK extraction from AndroidManifest.xml
            val maxSdk = extractMaxSdkVersion(inspectFile.absolutePath)
            val maxSdkLabel = if (maxSdk != null && maxSdk > 0) {
                "API $maxSdk\n(${getAndroidCodename(maxSdk)})"
            } else {
                "No Limit\n(All Versions)"
            }
            val packageTypeLabel = if (detectedSplits.isNotEmpty()) {
                "Split Bundle (${detectedSplits.size} Splits)"
            } else {
                "Single APK"
            }

            // Trackers detection from classes*.dex (PhoneControl itself has zero ads/trackers)
            val detectedTrackers = if (packageName == context.packageName) {
                emptyList()
            } else {
                scanApkForTrackers(inspectFile)
            }

            return ApkInspection(
                appName = appName,
                packageName = packageName,
                sharedUserId = sharedUserId,
                splitNames = detectedSplits,
                incomingVersionName = incomingVersionName,
                incomingVersionCode = incomingVersionCode,
                installedVersionName = installedVersionName,
                installedVersionCode = installedVersionCode,
                minSdk = minSdk,
                minSdkLabel = minSdkLabel,
                targetSdk = targetSdk,
                targetSdkLabel = targetSdkLabel,
                maxSdk = maxSdk,
                maxSdkLabel = maxSdkLabel,
                packageTypeLabel = packageTypeLabel,
                fileSizeFormatted = sizeFormatted,
                icon = icon,
                sensitivePermissions = sensitiveList,
                trackers = detectedTrackers,
                isInstalled = isInstalled,
                isDowngrade = isDowngrade,
                isSameVersion = isSameVersion,
                isGhostPackage = isGhostPackage,
                isSignatureMismatch = isSignatureMismatch,
                isRootModule = false,
                moduleAuthor = null,
                moduleDescription = null,
                hasHighRiskPermissions = hasHighRisk,
                totalPermissionsCount = requestedPerms.size,
                allPermissions = requestedPerms.toList()
            )
        } catch (e: Exception) {
            Log.e("PackageInstaller", "Error inspecting APK", e)
            return null
        } finally {
            if (tempInspect.exists()) {
                tempInspect.delete()
            }
        }
    }

    private fun extractMaxSdkVersion(apkPath: String): Int? {
        return try {
            val assetManagerClass = android.content.res.AssetManager::class.java
            val assetManager = assetManagerClass.getDeclaredConstructor().newInstance()
            val addAssetPathMethod = assetManagerClass.getMethod("addAssetPath", String::class.java)
            val cookie = addAssetPathMethod.invoke(assetManager, apkPath) as? Int ?: 0
            if (cookie == 0) return null

            val parser = assetManager.openXmlResourceParser(cookie, "AndroidManifest.xml")
            var eventType = parser.eventType
            var maxSdk: Int? = null
            while (eventType != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                if (eventType == org.xmlpull.v1.XmlPullParser.START_TAG && parser.name == "uses-sdk") {
                    for (i in 0 until parser.attributeCount) {
                        val name = parser.getAttributeName(i)
                        if (name == "maxSdkVersion") {
                            val value = parser.getAttributeIntValue(i, -1)
                            if (value > 0) {
                                maxSdk = value
                            } else {
                                val strVal = parser.getAttributeValue(i)
                                maxSdk = strVal?.toIntOrNull()
                            }
                            break
                        }
                    }
                    break
                }
                eventType = parser.next()
            }
            parser.close()
            if (maxSdk != null && maxSdk > 0) maxSdk else null
        } catch (e: Exception) {
            Log.w("PackageInstaller", "extractMaxSdkVersion note: ${e.message}")
            null
        }
    }

    private fun scanApkForTrackers(apkFile: File): List<String> {
        val foundTrackers = mutableSetOf<String>()
        try {
            val trackerBytePatterns = TRACKER_PATTERNS.mapValues { (_, patterns) ->
                patterns.map { it.toByteArray(Charsets.UTF_8) }
            }

            java.util.zip.ZipFile(apkFile).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (entry.name.startsWith("classes") && entry.name.endsWith(".dex")) {
                        zip.getInputStream(entry).use { stream ->
                            val buffer = ByteArray(65536)
                            var overlap = ByteArray(0)
                            var bytesRead = stream.read(buffer)
                            var totalRead = 0
                            while (bytesRead != -1 && totalRead < 8 * 1024 * 1024) {
                                totalRead += bytesRead
                                val combined = if (overlap.isNotEmpty()) {
                                    val merged = ByteArray(overlap.size + bytesRead)
                                    System.arraycopy(overlap, 0, merged, 0, overlap.size)
                                    System.arraycopy(buffer, 0, merged, overlap.size, bytesRead)
                                    merged
                                } else {
                                    buffer.copyOf(bytesRead)
                                }

                                for ((trackerName, patternList) in trackerBytePatterns) {
                                    if (foundTrackers.contains(trackerName)) continue
                                    for (pat in patternList) {
                                        if (containsSubarray(combined, pat)) {
                                            foundTrackers.add(trackerName)
                                            break
                                        }
                                    }
                                }

                                val maxPatLen = 64
                                val keep = Math.min(combined.size, maxPatLen)
                                overlap = combined.copyOfRange(combined.size - keep, combined.size)
                                bytesRead = stream.read(buffer)
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.w("PackageInstaller", "Tracker scan error", e)
        }
        return foundTrackers.toList()
    }

    private fun readStreamBounded(input: java.io.InputStream, maxBytes: Long): ByteArray? {
        val baos = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            total += read
            if (total > maxBytes) return null
            baos.write(buffer, 0, read)
        }
        return baos.toByteArray()
    }

    private fun copyStreamBounded(
        input: java.io.InputStream,
        output: java.io.OutputStream,
        maxEntryBytes: Long,
        maxTotalBytes: Long,
        totalCounter: LongArray
    ) {
        val buffer = ByteArray(64 * 1024)
        var entryBytes = 0L
        while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            entryBytes += read
            totalCounter[0] += read
            if (entryBytes > maxEntryBytes || totalCounter[0] > maxTotalBytes) {
                throw java.io.IOException("Archive exceeds maximum allowed uncompressed size")
            }
            output.write(buffer, 0, read)
        }
    }

    private fun decodeBoundedBitmap(bytes: ByteArray, maxDim: Int = 256): android.graphics.Bitmap? {
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, boundsOpts)
        val w = boundsOpts.outWidth
        val h = boundsOpts.outHeight
        if (w <= 0 || h <= 0) return null
        var sampleSize = 1
        while (w / sampleSize > maxDim * 2 || h / sampleSize > maxDim * 2) {
            sampleSize *= 2
        }
        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
    }

    private fun isTarArchiveSafe(qArchivePath: String, timeoutMs: Long = 120000): Boolean {
        val listRes = ShellUtils.runAsRootUntruncated("tar -tzf $qArchivePath", timeoutMs)
        if (!listRes.isSuccess) return false
        for (rawLine in listRes.output.lines()) {
            val entry = rawLine.trim()
            if (entry.isEmpty()) continue
            if (entry.startsWith("/") || entry.startsWith("\\")) return false
            if (entry.split('/', '\\').any { it == ".." }) return false
        }
        return true
    }

    private fun isPackageInstalled(context: Context, pkg: String): Boolean {
        return try {
            context.packageManager.getPackageInfo(pkg, 0)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun containsSubarray(haystack: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty() || haystack.size < needle.size) return false
        val max = haystack.size - needle.size
        for (i in 0..max) {
            var match = true
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) {
                    match = false
                    break
                }
            }
            if (match) return true
        }
        return false
    }

    /**
     * Backs up app data (/data/data/<pkg>) into /sdcard/PHONE_CONTROL/installer_backups/<pkg>/ before clean re-install.
     * Returns the created archive path if successful, or null.
     */
    fun backupAppData(packageName: String): String? {
        if (!ShellUtils.isValidPackageName(packageName)) return null
        try {
            val baseBackupDir = "/sdcard/PHONE_CONTROL/installer_backups"
            val backupDir = "$baseBackupDir/$packageName"
            if (!ShellUtils.isPathContained(backupDir, baseBackupDir)) return null
            val qBackupDir = ShellUtils.shellQuote(backupDir)
            val qPackageName = ShellUtils.shellQuote(packageName)
            ShellUtils.runAsRoot("mkdir -p $qBackupDir", 10000)
            ShellUtils.runAsRoot("am force-stop $qPackageName && sync", 10000)

            val dataPath = "/data/data/$packageName"
            val qDataPath = ShellUtils.shellQuote(dataPath)
            val checkData = ShellUtils.runAsRoot("ls -d $qDataPath 2>/dev/null", 10000)
            if (checkData.exitCode != 0) {
                return null
            }

            val dataOutput = "$backupDir/data_${System.currentTimeMillis()}.tar.gz"
            if (!ShellUtils.isPathContained(dataOutput, backupDir)) return null
            val qDataOutput = ShellUtils.shellQuote(dataOutput)
            val tarCmd = "tar --exclude='cache' --exclude='code_cache' -czf $qDataOutput -C $qDataPath ."
            val res = ShellUtils.runAsRoot(tarCmd, 60000)
            if (res.exitCode == 0) {
                val checkStat = ShellUtils.runAsRoot("test -s $qDataOutput", 5000)
                if (checkStat.exitCode == 0) {
                    val qLatest = ShellUtils.shellQuote("$backupDir/data_latest.tar.gz")
                    ShellUtils.runAsRoot("cp $qDataOutput $qLatest 2>/dev/null", 15000)
                    return dataOutput
                }
            }
        } catch (e: Exception) {
            Log.e("PackageInstaller", "Backup app data failed for $packageName", e)
        }
        return null
    }

    /**
     * Restores backed up app data from archive back into /data/data/<pkg> and fixes UID and SELinux contexts.
     */
    fun restoreAppData(context: Context, packageName: String, backupPath: String): Boolean {
        if (!ShellUtils.isValidPackageName(packageName)) return false
        if (!ShellUtils.isPathContained(backupPath, "/sdcard/PHONE_CONTROL") || !backupPath.endsWith(".tar.gz")) {
            return false
        }
        try {
            val qBackupPath = ShellUtils.shellQuote(backupPath)
            if (!isTarArchiveSafe(qBackupPath, 120000)) return false

            val qPackageName = ShellUtils.shellQuote(packageName)
            var uid = try {
                context.packageManager.getApplicationInfo(packageName, 0).uid
            } catch (e: Exception) { -1 }

            if (uid <= 0) {
                val uidOut = ShellUtils.runAsRoot("pm list packages -U $qPackageName 2>/dev/null", 5000).output
                val match = Regex("uid:(\\d+)").find(uidOut)
                uid = match?.groupValues?.get(1)?.toIntOrNull() ?: -1
            }

            if (uid <= 0) {
                return false
            }

            val dataPath = "/data/data/$packageName"
            val qDataPath = ShellUtils.shellQuote(dataPath)
            ShellUtils.runAsRoot("am force-stop $qPackageName && sync", 10000)
            val checkData = ShellUtils.runAsRoot("ls -d $qDataPath 2>/dev/null", 10000)
            if (checkData.exitCode != 0) {
                val mkdirRes = ShellUtils.runAsRoot("mkdir -p $qDataPath", 10000)
                if (mkdirRes.exitCode != 0) return false
            }

            // Extract backup
            val extractCmd = "tar -xzf $qBackupPath -C $qDataPath"
            val res = ShellUtils.runAsRoot(extractCmd, 60000)
            if (res.exitCode == 0) {
                val chownRes = ShellUtils.runAsRoot("chown -R $uid:$uid $qDataPath", 15000)
                val selinuxRes = ShellUtils.runAsRoot("restorecon -R $qDataPath", 15000)
                return chownRes.exitCode == 0 && selinuxRes.exitCode == 0
            }
        } catch (e: Exception) {
            Log.e("PackageInstaller", "Restore app data failed for $packageName", e)
        }
        return false
    }

    /**
     * Flashes a Magisk / KernelSU / APatch root module (.zip).
     * Automatically detects available root manager CLI (ksud, apd, magisk) and executes flashing.
     */
    fun flashRootModule(
        context: Context,
        uri: Uri,
        fileName: String,
        onProgress: (String, Int) -> Unit
    ): InstallResult {
        val opId = "${System.currentTimeMillis()}_${java.util.UUID.randomUUID().toString().take(8)}"
        val stagingDir = File("/data/local/tmp/pc_module_$opId")
        val qStagingDir = ShellUtils.shellQuote(stagingDir.absolutePath)
        ShellUtils.runAsRoot("mkdir -p $qStagingDir && chmod 755 $qStagingDir", 10000)

        val tempZip = File(context.cacheDir, "temp_mod_${System.currentTimeMillis()}.zip")
        try {
            onProgress("📥 Reading root module archive: $fileName...", 15)
            openPackageStream(context, uri)?.use { input ->
                FileOutputStream(tempZip).use { output ->
                    input.copyTo(output)
                }
            } ?: return InstallResult(false, "Could not read module file stream", "")

            val stagedZip = File(stagingDir, "module.zip")
            val qStagedZip = ShellUtils.shellQuote(stagedZip.absolutePath)
            val qTempZip = ShellUtils.shellQuote(tempZip.absolutePath)
            onProgress("📦 Staging module archive in root partition...", 35)
            ShellUtils.runAsRoot("cp $qTempZip $qStagedZip && chmod 644 $qStagedZip", 30000)
            tempZip.delete()

            onProgress("🔥 Detecting root manager (KernelSU / APatch / Magisk)...", 50)
            val flashScript = """
                if command -v ksud >/dev/null 2>&1; then
                    echo "[PhoneControl] Flashing with KernelSU (ksud)..."
                    ksud module install $qStagedZip
                elif [ -x /data/adb/ksu/bin/ksud ]; then
                    echo "[PhoneControl] Flashing with /data/adb/ksu/bin/ksud..."
                    /data/adb/ksu/bin/ksud module install $qStagedZip
                elif [ -x /data/adb/ksud ]; then
                    echo "[PhoneControl] Flashing with /data/adb/ksud..."
                    /data/adb/ksud module install $qStagedZip
                elif command -v apd >/dev/null 2>&1; then
                    echo "[PhoneControl] Flashing with APatch (apd)..."
                    apd module install $qStagedZip
                elif [ -x /data/adb/apd/bin/apd ]; then
                    echo "[PhoneControl] Flashing with /data/adb/apd/bin/apd..."
                    /data/adb/apd/bin/apd module install $qStagedZip
                elif [ -x /data/adb/apd ]; then
                    echo "[PhoneControl] Flashing with /data/adb/apd..."
                    /data/adb/apd module install $qStagedZip
                elif [ -x /data/adb/ap/bin/apd ]; then
                    echo "[PhoneControl] Flashing with /data/adb/ap/bin/apd..."
                    /data/adb/ap/bin/apd module install $qStagedZip
                elif command -v magisk >/dev/null 2>&1; then
                    echo "[PhoneControl] Flashing with Magisk..."
                    magisk --install-module $qStagedZip
                elif [ -x /data/adb/magisk/magisk ]; then
                    echo "[PhoneControl] Flashing with /data/adb/magisk/magisk..."
                    /data/adb/magisk/magisk --install-module $qStagedZip
                else
                    echo "[PhoneControl] Falling back to magisk --install-module..."
                    magisk --install-module $qStagedZip
                fi
            """.trimIndent()

            onProgress("⚡ Executing module installation script...", 70)
            val result = ShellUtils.runAsRoot(flashScript, 120000)
            val output = result.output

            val isSuccess = result.exitCode == 0 && (
                output.contains("success", ignoreCase = true) ||
                output.contains("done", ignoreCase = true) ||
                output.contains("reboot", ignoreCase = true) ||
                output.contains("installed", ignoreCase = true) ||
                (!output.contains("fail", ignoreCase = true) && !output.contains("abort", ignoreCase = true))
            )

            if (isSuccess) {
                onProgress("✅ Module flashed successfully! (Reboot required)", 100)
                return InstallResult(
                    success = true,
                    message = "Module installed successfully!\nPlease reboot your device to apply module changes.",
                    rawOutput = output
                )
            } else {
                return InstallResult(
                    success = false,
                    message = "Module flashing failed with exit code ${result.exitCode}",
                    rawOutput = output,
                    failureTitle = "Module Flash Failed",
                    failureExplanation = if (output.isNotBlank()) output else "The root manager returned exit code ${result.exitCode}"
                )
            }
        } catch (e: Exception) {
            Log.e("PackageInstaller", "flashRootModule failed", e)
            return InstallResult(false, "Module flashing exception: ${e.message}", e.stackTraceToString())
        } finally {
            try { if (tempZip.exists()) tempZip.delete() } catch (_: Exception) {}
            ShellUtils.runAsRoot("rm -rf $qStagingDir", 10000)
        }
    }

    private fun applyPostInstallOptimizations(
        result: InstallResult,
        autoGrantPermissions: Boolean,
        enableDexOpt: Boolean,
        bypassRestrictedSettings: Boolean,
        onProgress: (String, Int) -> Unit
    ) {
        if (!result.success || result.installedPackage.isNullOrBlank() || !ShellUtils.isValidPackageName(result.installedPackage)) return
        val pkg = result.installedPackage
        val qPkg = ShellUtils.shellQuote(pkg)

        // 1. Bypass Android 13+ Restricted Settings via AppOps (InstallerX Root Feature)
        if (bypassRestrictedSettings) {
            onProgress("🛡️ Permitting Restricted Settings (Accessibility & Notifications)...", 96)
            try {
                ShellUtils.runAsRoot("appops set $qPkg ACCESS_RESTRICTED_SETTINGS allow 2>/dev/null", 5000)
            } catch (e: Exception) {
                Log.w("PackageInstaller", "Failed to bypass restricted settings: ${e.message}")
            }
        }

        // 2. Dex2Oat speed-profile compilation (InstallerX Root Feature)
        if (enableDexOpt) {
            onProgress("⚡ Optimizing dex bytecode (speed-profile compilation)...", 98)
            try {
                ShellUtils.runAsRoot("cmd package compile -m speed-profile $qPkg 2>/dev/null", 20000)
            } catch (e: Exception) {
                Log.w("PackageInstaller", "DexOpt compilation failed: ${e.message}")
            }
        }

        // 3. Fallback runtime permission grant
        if (autoGrantPermissions) {
            try {
                val dumpRes = ShellUtils.runAsRoot("dumpsys package $qPkg | grep -A 200 'requested permissions:'", 5000).output
                Regex("android\\.permission\\.[A-Z0-9_]+").findAll(dumpRes).forEach { match ->
                    val perm = match.value
                    ShellUtils.runAsRoot("pm grant $qPkg $perm 2>/dev/null", 2000)
                }
            } catch (e: Exception) {
                Log.w("PackageInstaller", "Fallback permission grant failed: ${e.message}")
            }
        }
    }

    fun installPackage(
        context: Context,
        uri: Uri,
        fileName: String,
        forceReinstall: Boolean = false,
        autoBackup: Boolean = true,
        onProgress: (String) -> Unit
    ): InstallResult {
        return installPackage(
            context = context,
            uri = uri,
            fileName = fileName,
            forceReinstall = forceReinstall,
            autoBackup = autoBackup,
            selectedSplits = null,
            autoGrantPermissions = false,
            enableDexOpt = true,
            bypassRestrictedSettings = true,
            dontKillApp = false
        ) { text, _ ->
            onProgress(text)
        }
    }

    fun installPackage(
        context: Context,
        uri: Uri,
        fileName: String,
        forceReinstall: Boolean = false,
        autoBackup: Boolean = true,
        selectedSplits: Set<String>? = null,
        onProgress: (String, Int) -> Unit
    ): InstallResult {
        return installPackage(
            context = context,
            uri = uri,
            fileName = fileName,
            forceReinstall = forceReinstall,
            autoBackup = autoBackup,
            selectedSplits = selectedSplits,
            autoGrantPermissions = false,
            enableDexOpt = true,
            bypassRestrictedSettings = true,
            dontKillApp = false,
            targetUserId = "0",
            installerSource = "com.android.vending",
            onProgress = onProgress
        )
    }

    fun installPackage(
        context: Context,
        uri: Uri,
        fileName: String,
        forceReinstall: Boolean = false,
        autoBackup: Boolean = true,
        selectedSplits: Set<String>? = null,
        autoGrantPermissions: Boolean = false,
        enableDexOpt: Boolean = true,
        bypassRestrictedSettings: Boolean = true,
        dontKillApp: Boolean = false,
        targetUserId: String = "0",
        spoofPlayStore: Boolean,
        onProgress: (String, Int) -> Unit
    ): InstallResult {
        return installPackage(
            context = context,
            uri = uri,
            fileName = fileName,
            forceReinstall = forceReinstall,
            autoBackup = autoBackup,
            selectedSplits = selectedSplits,
            autoGrantPermissions = autoGrantPermissions,
            enableDexOpt = enableDexOpt,
            bypassRestrictedSettings = bypassRestrictedSettings,
            dontKillApp = dontKillApp,
            targetUserId = targetUserId,
            installerSource = if (spoofPlayStore) "com.android.vending" else null,
            onProgress = onProgress
        )
    }

    /**
     * Universal Root Force Package & Bundle Installer.
     * Supports: .apk, .apks, .apkm, .xapk, .aab, and split .zip bundles.
     * When forceReinstall = true, automatically backs up previous app data before pm uninstall.
     * Allows selecting specific splits to save device storage.
     * Incorporates Pro Root Features (auto-grant permissions, restricted settings bypass, Dex2Oat speed-profile, Play Store spoofing, multi-user targeting).
     */
    fun installPackage(
        context: Context,
        uri: Uri,
        fileName: String,
        forceReinstall: Boolean = false,
        autoBackup: Boolean = true,
        selectedSplits: Set<String>? = null,
        autoGrantPermissions: Boolean = false,
        enableDexOpt: Boolean = true,
        bypassRestrictedSettings: Boolean = true,
        dontKillApp: Boolean = false,
        targetUserId: String = "0",
        installerSource: String? = "com.android.vending",
        onProgress: (String, Int) -> Unit
    ): InstallResult {
        val opId = "${System.currentTimeMillis()}_${java.util.UUID.randomUUID().toString().take(8)}"
        val stagingDir = File("/data/local/tmp/pc_install_$opId")
        val qStagingDir = ShellUtils.shellQuote(stagingDir.absolutePath)
        ShellUtils.runAsRoot("mkdir -p $qStagingDir && chmod 755 $qStagingDir", 10000)

        val lowerName = fileName.lowercase()
        val tempInput = File(context.cacheDir, "temp_installer_input_${System.currentTimeMillis()}")
        var localExtractDir: File? = null
        var autoBackupPath: String? = null

        try {
            onProgress("📥 Reading package stream: $fileName...", 10)
            openPackageStream(context, uri)?.use { input ->
                FileOutputStream(tempInput).use { output ->
                    input.copyTo(output)
                }
            } ?: return InstallResult(false, "Could not open file stream", "")

            val stagedInput = File(stagingDir, if (lowerName.endsWith(".apk")) "package_payload.apk" else "package_payload")
            onProgress("📦 Staging package in root partition...", 25)
            val qTempInput = ShellUtils.shellQuote(tempInput.absolutePath)
            val qStagedInput = ShellUtils.shellQuote(stagedInput.absolutePath)
            ShellUtils.runAsRoot("cp $qTempInput $qStagedInput && chmod 644 $qStagedInput", 30000)

            // Extract package name and version info for conflict auto-recovery
            val parsedPkgInfo = try {
                context.packageManager.getPackageArchiveInfo(tempInput.absolutePath, PackageManager.GET_PERMISSIONS)
                    ?: context.packageManager.getPackageArchiveInfo(tempInput.absolutePath, 0)
            } catch (e: Exception) { null }
            val detectedPkg = parsedPkgInfo?.packageName

            val installedPkgInfo = if (!detectedPkg.isNullOrBlank()) {
                try {
                    context.packageManager.getPackageInfo(detectedPkg, 0)
                } catch (e: Exception) { null }
            } else null

            val incomingCode = if (parsedPkgInfo != null) {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                    parsedPkgInfo.longVersionCode
                } else {
                    @Suppress("DEPRECATION")
                    parsedPkgInfo.versionCode.toLong()
                }
            } else 0L

            val currentCode = if (installedPkgInfo != null) {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                    installedPkgInfo.longVersionCode
                } else {
                    @Suppress("DEPRECATION")
                    installedPkgInfo.versionCode.toLong()
                }
            } else 0L

            val isVersionLower = incomingCode > 0 && currentCode > 0 && incomingCode < currentCode

            tempInput.delete()

            val grantFlag = if (autoGrantPermissions) "-g " else ""
            val dontKillFlag = if (dontKillApp) "--dont-kill " else ""
            if (!installerSource.isNullOrBlank() && installerSource != "none" && !ShellUtils.isValidPackageName(installerSource)) {
                return InstallResult(false, "Invalid installer source package name", "")
            }
            val spoofFlag = if (!installerSource.isNullOrBlank() && installerSource != "none") {
                "-i ${ShellUtils.shellQuote(installerSource)} "
            } else ""
            val numericTargetUser = targetUserId.toIntOrNull()
            val userFlag = when {
                targetUserId == "all" -> "--user all "
                targetUserId.isBlank() || targetUserId == "current" -> ""
                numericTargetUser != null && numericTargetUser >= 0 -> "--user $numericTargetUser "
                else -> return InstallResult(false, "Invalid target user ID: $targetUserId", "")
            }
            val baseInstallFlags = "-r -d -t --bypass-low-target-sdk-block $grantFlag$dontKillFlag$spoofFlag$userFlag"

            // 1. Single APK Direct Install
            if (lowerName.endsWith(".apk")) {
                onProgress("⚡ Executing root force install (APK)...", 60)
                val cmd = "pm install $baseInstallFlags" + ShellUtils.shellQuote(stagedInput.absolutePath)
                var result = ShellUtils.runAsRoot(cmd, 60000)

                val dupPermMatch = Regex("already owned by ([a-zA-Z0-9_.]+)", RegexOption.IGNORE_CASE).find(result.output)
                val providerMatch = Regex("already published by ([a-zA-Z0-9_.]+)", RegexOption.IGNORE_CASE).find(result.output)
                val sigMismatchMatch = Regex("(?:Existing package|Package)\\s+([a-zA-Z0-9_.]+)\\s+signatures", RegexOption.IGNORE_CASE).find(result.output)
                val downgradePkgMatch = Regex("Package\\s+([a-zA-Z0-9_.]+)\\s+new version code", RegexOption.IGNORE_CASE).find(result.output)
                val attemptedPkgMatch = Regex("Package ([a-zA-Z0-9_.]+) attempting", RegexOption.IGNORE_CASE).find(result.output)

                val isDupPermConflict = result.output.contains("INSTALL_FAILED_DUPLICATE_PERMISSION", ignoreCase = true)
                val isProviderConflict = result.output.contains("INSTALL_FAILED_CONFLICTING_PROVIDER", ignoreCase = true)

                val conflictPkg = dupPermMatch?.groupValues?.get(1)
                    ?: providerMatch?.groupValues?.get(1)
                    ?: sigMismatchMatch?.groupValues?.get(1)
                    ?: downgradePkgMatch?.groupValues?.get(1)
                    ?: detectedPkg

                val targetPkg = if (!detectedPkg.isNullOrBlank()) detectedPkg
                    else attemptedPkgMatch?.groupValues?.get(1)
                    ?: sigMismatchMatch?.groupValues?.get(1)
                    ?: downgradePkgMatch?.groupValues?.get(1)

                val isSigConflict = result.output.contains("INSTALL_FAILED_UPDATE_INCOMPATIBLE", ignoreCase = true) ||
                    result.output.contains("INSTALL_FAILED_SHARED_USER_INCOMPATIBLE", ignoreCase = true) ||
                    isDupPermConflict ||
                    isProviderConflict
                val isDowngrade = result.output.contains("INSTALL_FAILED_VERSION_DOWNGRADE", ignoreCase = true) || (isSigConflict && isVersionLower)

                val effectiveTarget = targetPkg ?: conflictPkg

                // ⚡ Auto-healing for Ghost Packages (Only with explicit user confirmation via forceReinstall)
                if (isSigConflict && installedPkgInfo == null && !effectiveTarget.isNullOrBlank() && ShellUtils.isValidPackageName(effectiveTarget)) {
                    if (forceReinstall) {
                        onProgress("🧹 Ghost signature conflict detected from system cache. Purging leftover across all users...", 70)
                        if (!purgePackageCompletely(effectiveTarget)) {
                            return InstallResult(
                                success = false,
                                message = "Failed to purge ghost package ($effectiveTarget). Installation aborted.",
                                rawOutput = result.output,
                                conflictPackage = effectiveTarget,
                                installedPackage = effectiveTarget,
                                failureTitle = "Cleanup Failed",
                                failureExplanation = "Could not completely remove residual package '$effectiveTarget' across all users."
                            )
                        }
                        onProgress("🔄 Cleanly re-installing requested package...", 85)
                        result = ShellUtils.runAsRoot(cmd, 60000)
                    }
                }

                val isStillSigConflict = result.output.contains("INSTALL_FAILED_UPDATE_INCOMPATIBLE", ignoreCase = true) ||
                    result.output.contains("INSTALL_FAILED_SHARED_USER_INCOMPATIBLE", ignoreCase = true) ||
                    result.output.contains("INSTALL_FAILED_DUPLICATE_PERMISSION", ignoreCase = true) ||
                    result.output.contains("INSTALL_FAILED_CONFLICTING_PROVIDER", ignoreCase = true)
                val isStillDowngrade = result.output.contains("INSTALL_FAILED_VERSION_DOWNGRADE", ignoreCase = true) || (isStillSigConflict && isVersionLower)

                if (isStillSigConflict || isStillDowngrade) {
                    if (forceReinstall && (!effectiveTarget.isNullOrBlank() || !conflictPkg.isNullOrBlank())) {
                        val targetToPurge = if (!effectiveTarget.isNullOrBlank()) effectiveTarget else conflictPkg!!
                        val isSeparateConflictingApp = (isDupPermConflict || isProviderConflict) &&
                            !conflictPkg.isNullOrBlank() && conflictPkg != targetToPurge && ShellUtils.isValidPackageName(conflictPkg)
                        val reason = if (isDupPermConflict) "duplicate permission conflict (owned by $conflictPkg)" else if (isProviderConflict) "provider authority conflict (published by $conflictPkg)" else if (isStillSigConflict && isStillDowngrade) "signature conflict & downgrade" else if (isStillDowngrade) "downgrade" else "signature conflict"

                        if (autoBackup && !targetToPurge.isNullOrBlank() && installedPkgInfo != null) {
                            onProgress("🛡️ Auto-backing up app data before clean reinstall...", 70)
                            autoBackupPath = backupAppData(targetToPurge)
                            if (autoBackupPath == null) {
                                return InstallResult(
                                    success = false,
                                    message = "App data backup failed for $targetToPurge. Re-installation stopped to prevent data loss.",
                                    rawOutput = "Backup failed for $targetToPurge",
                                    isBackupFailed = true,
                                    conflictPackage = targetToPurge,
                                    installedPackage = targetToPurge,
                                    failureTitle = "Data Backup Failed",
                                    failureExplanation = "Automatic backup of previous app data failed. Forced re-installation was stopped to prevent permanent data loss. You can choose to continue without backup (clean install) or cancel."
                                )
                            }
                            onProgress("✅ App data safely backed up: $autoBackupPath", 75)
                        } else if (!isSeparateConflictingApp) {
                            onProgress("⚡ Skipping backup (Clean install requested)...", 75)
                        }

                        if (isSeparateConflictingApp) {
                            if (autoBackup && isPackageInstalled(context, conflictPkg!!)) {
                                onProgress("🛡️ Auto-backing up conflicting app ($conflictPkg)...", 76)
                                val conflictBackupPath = backupAppData(conflictPkg)
                                if (conflictBackupPath == null) {
                                    return InstallResult(
                                        success = false,
                                        message = "App data backup failed for conflicting package $conflictPkg. Re-installation stopped to prevent data loss.",
                                        rawOutput = "Backup failed for $conflictPkg",
                                        isBackupFailed = true,
                                        conflictPackage = conflictPkg,
                                        installedPackage = targetToPurge,
                                        failureTitle = "Data Backup Failed",
                                        failureExplanation = "Automatic backup of conflicting app '$conflictPkg' failed. Forced re-installation was stopped to prevent permanent data loss."
                                    )
                                }
                                if (autoBackupPath == null) autoBackupPath = conflictBackupPath
                            }
                            onProgress("⚠️ Auto-uninstalling conflicting package ($conflictPkg)...", 78)
                            if (!purgePackageCompletely(conflictPkg!!)) {
                                return InstallResult(
                                    success = false,
                                    message = "Failed to uninstall conflicting package ($conflictPkg). Re-installation aborted.",
                                    rawOutput = result.output,
                                    conflictPackage = conflictPkg,
                                    installedPackage = targetToPurge,
                                    failureTitle = "Uninstall Failed",
                                    failureExplanation = "Could not completely remove conflicting package '$conflictPkg' across all users."
                                )
                            }
                        }

                        if (ShellUtils.isValidPackageName(targetToPurge)) {
                            onProgress("⚠️ Auto-uninstalling previous build ($targetToPurge) for $reason...", 80)
                            if (!purgePackageCompletely(targetToPurge)) {
                                return InstallResult(
                                    success = false,
                                    message = "Failed to uninstall previous build ($targetToPurge). Re-installation aborted.",
                                    rawOutput = result.output,
                                    conflictPackage = targetToPurge,
                                    installedPackage = targetToPurge,
                                    failureTitle = "Uninstall Failed",
                                    failureExplanation = "Could not completely remove '$targetToPurge' across all users before re-installing."
                                )
                            }
                        }
                        onProgress("🔄 Cleanly re-installing requested package...", 85)
                        result = ShellUtils.runAsRoot(cmd, 60000)
                    } else {
                        val diag = diagnoseStoppage(result.output, incomingCode, currentCode)
                        return InstallResult(
                            success = false,
                            message = "${diag.title}: ${diag.explanation}",
                            rawOutput = result.output,
                            isSignatureConflict = isStillSigConflict,
                            isDowngradeConflict = isStillDowngrade,
                            conflictPackage = if ((isDupPermConflict || isProviderConflict) && !conflictPkg.isNullOrBlank()) conflictPkg else effectiveTarget,
                            installedPackage = effectiveTarget,
                            failureTitle = diag.title,
                            failureExplanation = diag.explanation
                        )
                    }
                }

                onProgress("✅ Installation finished!", 100)
                val installRes = handleInstallOutput(context, result, stagedInput.absolutePath, isSplit = false, installedPackage = detectedPkg, backupPath = autoBackupPath, incomingCode = incomingCode, installedCode = currentCode, targetUserId = targetUserId)
                applyPostInstallOptimizations(installRes, autoGrantPermissions, enableDexOpt, bypassRestrictedSettings, onProgress)
                return installRes
            }

            // 2. Split APKs / Bundles (.apks, .apkm, .xapk, .aab, .zip)
            onProgress("📦 Extracting bundle components (.apks / .xapk / .aab)...", 30)
            val extractDir = File(stagingDir, "extracted")
            val extractTarget = File(context.cacheDir, "bundle_extract_${System.currentTimeMillis()}")
            localExtractDir = extractTarget
            extractTarget.mkdirs()

            var bundlePkg: String? = null
            var bundleIncomingCode = incomingCode
            val totalBytesCounter = longArrayOf(0L)
            var entryCount = 0

            try {
                openPackageStream(context, uri)?.use { stream ->
                    ZipInputStream(stream).use { zis ->
                        var entry = zis.nextEntry
                        while (entry != null) {
                            entryCount++
                            if (entryCount > 2000) {
                                throw java.io.IOException("Bundle exceeds maximum entry count")
                            }
                            val entryName = entry.name
                            if (!entry.isDirectory && (entryName.endsWith(".apk", ignoreCase = true) || entryName.endsWith(".obb", ignoreCase = true))) {
                                val outFile = File(localExtractDir, File(entryName).name)
                                FileOutputStream(outFile).use { fos ->
                                    copyStreamBounded(
                                        zis,
                                        fos,
                                        maxEntryBytes = 3L * 1024L * 1024L * 1024L,
                                        maxTotalBytes = 4L * 1024L * 1024L * 1024L,
                                        totalCounter = totalBytesCounter
                                    )
                                }
                            }
                            zis.closeEntry()
                            entry = zis.nextEntry
                        }
                    }
                }

                val localApks = localExtractDir.listFiles { _, name -> name.endsWith(".apk", ignoreCase = true) } ?: emptyArray()
                if (localApks.isEmpty()) {
                    return InstallResult(false, "No APK files found inside the package bundle.", "")
                }

                // If split selection is provided, remove unselected splits to save storage
                if (selectedSplits != null && selectedSplits.isNotEmpty()) {
                    for (apk in localApks) {
                        val nameNoExt = apk.nameWithoutExtension
                        val isBase = apk.name.equals("base.apk", ignoreCase = true) ||
                                     (!apk.name.contains("config", ignoreCase = true) && !apk.name.contains("split", ignoreCase = true))
                        val isSelected = isBase || selectedSplits.contains(nameNoExt) || selectedSplits.any { nameNoExt.contains(it, ignoreCase = true) }
                        if (!isSelected) {
                            apk.delete()
                        }
                    }
                }

                val remainingApks = localExtractDir.listFiles { _, name -> name.endsWith(".apk", ignoreCase = true) } ?: emptyArray()

                // Parse package name and version code directly from extracted local APKs
                for (apk in remainingApks) {
                    try {
                        val pi = context.packageManager.getPackageArchiveInfo(apk.absolutePath, 0)
                        if (!pi?.packageName.isNullOrBlank()) {
                            bundlePkg = pi.packageName
                            val c = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                                pi.longVersionCode
                            } else {
                                @Suppress("DEPRECATION")
                                pi.versionCode.toLong()
                            }
                            if (c > bundleIncomingCode) {
                                bundleIncomingCode = c
                            }
                        }
                    } catch (_: Exception) {}
                }
                if (bundlePkg.isNullOrBlank()) {
                    bundlePkg = detectedPkg
                }

                val qExtractDir = ShellUtils.shellQuote(extractDir.absolutePath)
                val qLocalExtractDir = ShellUtils.shellQuote(localExtractDir.absolutePath)
                ShellUtils.runAsRoot("rm -rf $qExtractDir && mkdir -p $qExtractDir", 10000)
                onProgress("📦 Staging bundle in root partition...", 45)
                ShellUtils.runAsRoot("cp -r $qLocalExtractDir/. $qExtractDir/ && chmod 755 $qExtractDir && chmod -R 644 $qExtractDir/*.apk 2>/dev/null", 30000)
            } finally {
                localExtractDir.deleteRecursively()
            }

            val qExtractDir = ShellUtils.shellQuote(extractDir.absolutePath)
            val apkFilesOutput = ShellUtils.runAsRoot("find $qExtractDir -type f -name '*.apk'", 15000).output
            val apkFiles = apkFilesOutput.split("\n").map { it.trim() }.filter { it.isNotBlank() }

            if (apkFiles.isEmpty()) {
                return InstallResult(false, "No APK files found inside the package bundle.", apkFilesOutput)
            }

            // Recompute installed package info & version comparison AFTER extraction using bundlePkg
            val bundleInstalledPkgInfo = if (!bundlePkg.isNullOrBlank()) {
                try {
                    context.packageManager.getPackageInfo(bundlePkg!!, 0)
                } catch (_: Exception) { null }
            } else null
            val bundleCurrentCode = if (bundleInstalledPkgInfo != null) {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                    bundleInstalledPkgInfo.longVersionCode
                } else {
                    @Suppress("DEPRECATION")
                    bundleInstalledPkgInfo.versionCode.toLong()
                }
            } else 0L
            val bundleIsVersionLower = bundleIncomingCode > 0 && bundleCurrentCode > 0 && bundleIncomingCode < bundleCurrentCode

            // If only 1 APK inside the bundle
            if (apkFiles.size == 1) {
                onProgress("⚡ Installing single APK from bundle...", 70)
                val cmd = "pm install $baseInstallFlags" + ShellUtils.shellQuote(apkFiles[0])
                var result = ShellUtils.runAsRoot(cmd, 60000)

                val singlePkg = bundlePkg ?: try {
                    context.packageManager.getPackageArchiveInfo(apkFiles[0], 0)?.packageName
                } catch (e: Exception) { detectedPkg } ?: "existing package"

                val isSigConflict = result.output.contains("INSTALL_FAILED_UPDATE_INCOMPATIBLE", ignoreCase = true) ||
                    result.output.contains("INSTALL_FAILED_SHARED_USER_INCOMPATIBLE", ignoreCase = true)
                val isDowngrade = result.output.contains("INSTALL_FAILED_VERSION_DOWNGRADE", ignoreCase = true) || (isSigConflict && bundleIsVersionLower)

                // ⚡ Auto-healing for Ghost Packages (Only with explicit user confirmation via forceReinstall)
                if (isSigConflict && bundleInstalledPkgInfo == null && singlePkg != "existing package" && ShellUtils.isValidPackageName(singlePkg)) {
                    if (forceReinstall) {
                        onProgress("🧹 Ghost signature conflict detected. Purging leftover across all users...", 75)
                        if (!purgePackageCompletely(singlePkg)) {
                            return InstallResult(
                                success = false,
                                message = "Failed to purge ghost package ($singlePkg). Installation aborted.",
                                rawOutput = result.output,
                                conflictPackage = singlePkg,
                                installedPackage = singlePkg,
                                failureTitle = "Cleanup Failed",
                                failureExplanation = "Could not completely remove residual package '$singlePkg' across all users."
                            )
                        }
                        onProgress("🔄 Cleanly re-installing package...", 85)
                        result = ShellUtils.runAsRoot(cmd, 60000)
                    }
                }

                val isStillSigConflict = result.output.contains("INSTALL_FAILED_UPDATE_INCOMPATIBLE", ignoreCase = true) ||
                    result.output.contains("INSTALL_FAILED_SHARED_USER_INCOMPATIBLE", ignoreCase = true)
                val isStillDowngrade = result.output.contains("INSTALL_FAILED_VERSION_DOWNGRADE", ignoreCase = true) || (isStillSigConflict && bundleIsVersionLower)

                if (isStillSigConflict || isStillDowngrade) {
                    if (forceReinstall && singlePkg != "existing package") {
                        val reason = if (isStillSigConflict && isStillDowngrade) "signature conflict & downgrade" else if (isStillDowngrade) "downgrade" else "signature conflict"

                        if (autoBackup && bundleInstalledPkgInfo != null) {
                            onProgress("🛡️ Auto-backing up app data before clean reinstall...", 75)
                            autoBackupPath = backupAppData(singlePkg)
                            if (autoBackupPath == null) {
                                return InstallResult(
                                    success = false,
                                    message = "App data backup failed for $singlePkg. Re-installation stopped to prevent data loss.",
                                    rawOutput = "Backup failed for $singlePkg",
                                    isBackupFailed = true,
                                    conflictPackage = singlePkg,
                                    installedPackage = singlePkg,
                                    failureTitle = "Data Backup Failed",
                                    failureExplanation = "Automatic backup of previous app data failed. Forced re-installation was stopped to prevent permanent data loss. You can choose to continue without backup (clean install) or cancel."
                                )
                            }
                            onProgress("✅ App data safely backed up: $autoBackupPath", 80)
                        } else {
                            onProgress("⚡ Skipping backup (Clean install requested)...", 80)
                        }

                        onProgress("⚠️ Auto-uninstalling previous build ($singlePkg) for $reason...", 85)
                        if (ShellUtils.isValidPackageName(singlePkg) && !purgePackageCompletely(singlePkg)) {
                            return InstallResult(
                                success = false,
                                message = "Failed to uninstall previous build ($singlePkg). Re-installation aborted.",
                                rawOutput = result.output,
                                conflictPackage = singlePkg,
                                installedPackage = singlePkg,
                                failureTitle = "Uninstall Failed",
                                failureExplanation = "Could not completely remove '$singlePkg' across all users before re-installing."
                            )
                        }
                        onProgress("🔄 Cleanly re-installing package...", 90)
                        result = ShellUtils.runAsRoot(cmd, 60000)
                    } else {
                        val diag = diagnoseStoppage(result.output, bundleIncomingCode, bundleCurrentCode)
                        return InstallResult(
                            success = false,
                            message = "${diag.title}: ${diag.explanation}",
                            rawOutput = result.output,
                            isSignatureConflict = isStillSigConflict,
                            isDowngradeConflict = isStillDowngrade,
                            conflictPackage = if (singlePkg != "existing package") singlePkg else detectedPkg,
                            installedPackage = if (singlePkg != "existing package") singlePkg else detectedPkg,
                            failureTitle = diag.title,
                            failureExplanation = diag.explanation
                        )
                    }
                }

                val finalSinglePkg = if (singlePkg != "existing package") singlePkg else detectedPkg
                if (result.output.contains("Success", ignoreCase = true)) {
                    setupObbFiles(extractDir, finalSinglePkg, onProgress)
                }
                onProgress("✅ Installation finished!", 100)
                val installRes = handleInstallOutput(context, result, apkFiles[0], isSplit = false, installedPackage = finalSinglePkg, backupPath = autoBackupPath, incomingCode = bundleIncomingCode, installedCode = bundleCurrentCode, targetUserId = targetUserId)
                applyPostInstallOptimizations(installRes, autoGrantPermissions, enableDexOpt, bypassRestrictedSettings, onProgress)
                return installRes
            }

            // Multiple Split APKs -> Use pm install-create session API
            onProgress("🔄 Creating Android package install session for ${apkFiles.size} splits...", 55)
            val createSessionResult = ShellUtils.runAsRoot("pm install-create $baseInstallFlags", 20000)
            val sessionOutput = createSessionResult.output.trim()

            val sessionRegex = "\\[(\\d+)\\]".toRegex()
            val match = sessionRegex.find(sessionOutput)
            val sessionId = match?.groupValues?.get(1)?.toLongOrNull()?.toString()

            if (sessionId == null) {
                return InstallResult(false, "Failed to create install session: $sessionOutput", sessionOutput)
            }

            onProgress("📤 Streaming ${apkFiles.size} split APKs into session [$sessionId]...", 60)
            for ((index, apkPath) in apkFiles.withIndex()) {
                val splitFile = File(apkPath)
                val splitName = "split_${index}_" + splitFile.name.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                val qApkPath = ShellUtils.shellQuote(apkPath)
                val qSplitName = ShellUtils.shellQuote(splitName)
                val sizeResult = ShellUtils.runAsRoot("stat -c%s $qApkPath 2>/dev/null || wc -c < $qApkPath", 10000).output.trim()
                val size = sizeResult.toLongOrNull() ?: splitFile.length()

                val streamProgress = 60 + ((index + 1) * 30 / apkFiles.size)
                onProgress("Writing split ${index + 1}/${apkFiles.size}: ${splitFile.name} (${size / 1024} KB)...", streamProgress)
                val writeCmd = "pm install-write -S $size $sessionId $qSplitName $qApkPath"
                val writeResult = ShellUtils.runAsRoot(writeCmd, 60000)

                if (writeResult.exitCode != 0 || writeResult.output.contains("Failure", ignoreCase = true)) {
                    ShellUtils.runAsRoot("pm install-abandon $sessionId 2>/dev/null", 10000)
                    return InstallResult(false, "Failed writing split ${splitFile.name}: ${writeResult.output}", writeResult.output)
                }
            }

            onProgress("✅ Committing split session [$sessionId]...", 92)
            var commitResult = ShellUtils.runAsRoot("pm install-commit $sessionId", 60000)

            val splitPkg = bundlePkg ?: detectedPkg

            val splitDupPermMatch = Regex("already owned by ([a-zA-Z0-9_.]+)", RegexOption.IGNORE_CASE).find(commitResult.output)
            val splitProviderMatch = Regex("already published by ([a-zA-Z0-9_.]+)", RegexOption.IGNORE_CASE).find(commitResult.output)
            val splitSigMismatchMatch = Regex("(?:Existing package|Package)\\s+([a-zA-Z0-9_.]+)\\s+signatures", RegexOption.IGNORE_CASE).find(commitResult.output)
            val splitDowngradePkgMatch = Regex("Package\\s+([a-zA-Z0-9_.]+)\\s+new version code", RegexOption.IGNORE_CASE).find(commitResult.output)

            val isSplitDupPermConflict = commitResult.output.contains("INSTALL_FAILED_DUPLICATE_PERMISSION", ignoreCase = true)
            val isSplitProviderConflict = commitResult.output.contains("INSTALL_FAILED_CONFLICTING_PROVIDER", ignoreCase = true)

            val splitConflictPkg = splitDupPermMatch?.groupValues?.get(1)
                ?: splitProviderMatch?.groupValues?.get(1)
                ?: splitSigMismatchMatch?.groupValues?.get(1)
                ?: splitDowngradePkgMatch?.groupValues?.get(1)
                ?: splitPkg

            val isSplitSigConflict = commitResult.output.contains("INSTALL_FAILED_UPDATE_INCOMPATIBLE", ignoreCase = true) ||
                commitResult.output.contains("INSTALL_FAILED_SHARED_USER_INCOMPATIBLE", ignoreCase = true) ||
                isSplitDupPermConflict ||
                isSplitProviderConflict
            val isSplitDowngrade = commitResult.output.contains("INSTALL_FAILED_VERSION_DOWNGRADE", ignoreCase = true) || (isSplitSigConflict && bundleIsVersionLower)
            val isSplitSuccess = commitResult.isSuccess && commitResult.output.contains("Success", ignoreCase = true)

            val splitTarget = splitPkg ?: splitConflictPkg

            // ⚡ Auto-healing for ghost packages in split sessions (Only with explicit user confirmation via forceReinstall)
            var retryNeeded = false
            if (!isSplitSuccess && isSplitSigConflict && bundleInstalledPkgInfo == null && !splitTarget.isNullOrBlank() && ShellUtils.isValidPackageName(splitTarget)) {
                if (forceReinstall) {
                    onProgress("🧹 Ghost signature conflict detected in split install. Purging leftover across all users...", 90)
                    if (!purgePackageCompletely(splitTarget)) {
                        return InstallResult(
                            success = false,
                            message = "Failed to purge ghost package ($splitTarget). Installation aborted.",
                            rawOutput = commitResult.output,
                            conflictPackage = splitTarget,
                            installedPackage = splitTarget,
                            failureTitle = "Cleanup Failed",
                            failureExplanation = "Could not completely remove residual package '$splitTarget' across all users."
                        )
                    }
                    retryNeeded = true
                }
            }

            if (!isSplitSuccess && ((forceReinstall && (isSplitSigConflict || isSplitDowngrade)) || retryNeeded) && (!splitPkg.isNullOrBlank() || !splitConflictPkg.isNullOrBlank())) {
                val targetToBackup = if (!splitPkg.isNullOrBlank()) splitPkg else splitConflictPkg!!
                val isSeparateConflictingApp = (isSplitDupPermConflict || isSplitProviderConflict) &&
                    !splitConflictPkg.isNullOrBlank() && splitConflictPkg != targetToBackup && ShellUtils.isValidPackageName(splitConflictPkg)
                val reason = if (retryNeeded) "purging leftover ghost package" else if (isSplitDupPermConflict) "duplicate permission conflict (owned by $splitConflictPkg)" else if (isSplitProviderConflict) "provider authority conflict (published by $splitConflictPkg)" else if (isSplitSigConflict && isSplitDowngrade) "signature conflict & downgrade" else if (isSplitDowngrade) "downgrade" else "signature conflict"

                if (!retryNeeded && autoBackup && !targetToBackup.isNullOrBlank() && bundleInstalledPkgInfo != null) {
                    onProgress("🛡️ Auto-backing up app data before clean reinstall...", 93)
                    autoBackupPath = backupAppData(targetToBackup)
                    if (autoBackupPath == null) {
                        return InstallResult(
                            success = false,
                            message = "App data backup failed for $targetToBackup. Re-installation stopped to prevent data loss.",
                            rawOutput = "Backup failed for $targetToBackup",
                            isBackupFailed = true,
                            conflictPackage = targetToBackup,
                            installedPackage = targetToBackup,
                            failureTitle = "Data Backup Failed",
                            failureExplanation = "Automatic backup of previous app data failed. Forced re-installation was stopped to prevent permanent data loss. You can choose to continue without backup (clean install) or cancel."
                        )
                    }
                    onProgress("✅ App data safely backed up: $autoBackupPath", 94)
                } else if (!isSeparateConflictingApp) {
                    onProgress("⚡ Skipping backup (Clean install requested)...", 94)
                }

                if (isSeparateConflictingApp) {
                    if (autoBackup && isPackageInstalled(context, splitConflictPkg!!)) {
                        onProgress("🛡️ Auto-backing up conflicting app ($splitConflictPkg)...", 94)
                        val conflictBackupPath = backupAppData(splitConflictPkg)
                        if (conflictBackupPath == null) {
                            return InstallResult(
                                success = false,
                                message = "App data backup failed for conflicting package $splitConflictPkg. Re-installation stopped to prevent data loss.",
                                rawOutput = "Backup failed for $splitConflictPkg",
                                isBackupFailed = true,
                                conflictPackage = splitConflictPkg,
                                installedPackage = targetToBackup,
                                failureTitle = "Data Backup Failed",
                                failureExplanation = "Automatic backup of conflicting app '$splitConflictPkg' failed. Forced re-installation was stopped to prevent permanent data loss."
                            )
                        }
                        if (autoBackupPath == null) autoBackupPath = conflictBackupPath
                    }
                    onProgress("⚠️ Auto-uninstalling conflicting package ($splitConflictPkg)...", 94)
                    if (!purgePackageCompletely(splitConflictPkg!!)) {
                        return InstallResult(
                            success = false,
                            message = "Failed to uninstall conflicting package ($splitConflictPkg). Re-installation aborted.",
                            rawOutput = commitResult.output,
                            conflictPackage = splitConflictPkg,
                            installedPackage = targetToBackup,
                            failureTitle = "Uninstall Failed",
                            failureExplanation = "Could not completely remove conflicting package '$splitConflictPkg' across all users."
                        )
                    }
                }

                if (!retryNeeded && ShellUtils.isValidPackageName(targetToBackup)) {
                    onProgress("⚠️ Auto-uninstalling previous build ($targetToBackup) for $reason...", 95)
                    if (!purgePackageCompletely(targetToBackup)) {
                        return InstallResult(
                            success = false,
                            message = "Failed to uninstall previous build ($targetToBackup). Re-installation aborted.",
                            rawOutput = commitResult.output,
                            conflictPackage = targetToBackup,
                            installedPackage = targetToBackup,
                            failureTitle = "Uninstall Failed",
                            failureExplanation = "Could not completely remove '$targetToBackup' across all users before re-installing."
                        )
                    }
                }
                onProgress("🔄 Re-creating session for clean installation...", 96)
                val retrySession = ShellUtils.runAsRoot("pm install-create $baseInstallFlags", 20000).output.trim()
                val retrySessionId = sessionRegex.find(retrySession)?.groupValues?.get(1)?.toLongOrNull()?.toString()
                if (retrySessionId != null) {
                    for ((index, apkPath) in apkFiles.withIndex()) {
                        val sFile = File(apkPath)
                        val sName = "split_${index}_" + sFile.name.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                        val qApkPath = ShellUtils.shellQuote(apkPath)
                        val qSName = ShellUtils.shellQuote(sName)
                        val sSize = ShellUtils.runAsRoot("stat -c%s $qApkPath 2>/dev/null || wc -c < $qApkPath", 10000).output.trim().toLongOrNull() ?: sFile.length()
                        val writeRes = ShellUtils.runAsRoot("pm install-write -S $sSize $retrySessionId $qSName $qApkPath", 60000)
                        if (!writeRes.isSuccess || writeRes.output.contains("Failure", ignoreCase = true)) {
                            ShellUtils.runAsRoot("pm install-abandon $retrySessionId 2>/dev/null", 10000)
                            return InstallResult(false, "Failed writing split ${sFile.name}: ${writeRes.output}", writeRes.output)
                        }
                    }
                    commitResult = ShellUtils.runAsRoot("pm install-commit $retrySessionId", 60000)
                }
            } else if (!isSplitSuccess && (isSplitSigConflict || isSplitDowngrade)) {
                val diag = diagnoseStoppage(commitResult.output, bundleIncomingCode, bundleCurrentCode)
                return InstallResult(
                    success = false,
                    message = "${diag.title}: ${diag.explanation}",
                    rawOutput = commitResult.output,
                    isSignatureConflict = isSplitSigConflict,
                    isDowngradeConflict = isSplitDowngrade,
                    conflictPackage = if ((isSplitDupPermConflict || isSplitProviderConflict) && !splitConflictPkg.isNullOrBlank()) splitConflictPkg else splitPkg,
                    installedPackage = splitPkg,
                    failureTitle = diag.title,
                    failureExplanation = diag.explanation
                )
            }

            val finalSplitPkg = splitPkg ?: detectedPkg
            if (commitResult.output.contains("Success", ignoreCase = true)) {
                setupObbFiles(extractDir, finalSplitPkg, onProgress)
            }

            onProgress("✅ Installation finished!", 100)
            val installRes = handleInstallOutput(context, commitResult, "", isSplit = true, installedPackage = finalSplitPkg, backupPath = autoBackupPath, incomingCode = bundleIncomingCode, installedCode = bundleCurrentCode, targetUserId = targetUserId)
            applyPostInstallOptimizations(installRes, autoGrantPermissions, enableDexOpt, bypassRestrictedSettings, onProgress)
            return installRes
        } catch (e: Exception) {
            Log.e("PackageInstaller", "Install failed", e)
            return InstallResult(false, "Installation exception: ${e.message}", e.stackTraceToString())
        } finally {
            try { if (tempInput.exists()) tempInput.delete() } catch (_: Exception) {}
            try { localExtractDir?.deleteRecursively() } catch (_: Exception) {}
            ShellUtils.runAsRoot("rm -rf " + ShellUtils.shellQuote(stagingDir.absolutePath), 10000)
        }
    }

    /**
     * Automatically deploys extracted game OBB data files to /sdcard/Android/obb/<pkg>/ with proper permissions.
     */
    private fun setupObbFiles(extractDir: File, targetPkg: String?, onProgress: (String, Int) -> Unit) {
        try {
            val qExtractDir = ShellUtils.shellQuote(extractDir.absolutePath)
            val obbFilesOutput = ShellUtils.runAsRoot("find $qExtractDir -type f -name '*.obb'", 15000).output
            val obbFiles = obbFilesOutput.split("\n").map { it.trim() }.filter { it.isNotBlank() }
            if (obbFiles.isEmpty()) return

            val pkg = if (!targetPkg.isNullOrBlank() && targetPkg != "existing package") {
                targetPkg
            } else {
                val firstName = File(obbFiles[0]).name
                val regex = Regex("(?:main|patch)\\.[0-9]+\\.([a-zA-Z0-9_.]+)\\.obb")
                regex.find(firstName)?.groupValues?.get(1) ?: ""
            }

            if (ShellUtils.isValidPackageName(pkg)) {
                onProgress("🎮 Setting up ${obbFiles.size} game OBB file(s) for $pkg...", 96)
                val baseObbDir = "/sdcard/Android/obb"
                val targetObbDir = "$baseObbDir/$pkg"
                if (!ShellUtils.isPathContained(targetObbDir, baseObbDir)) return
                val qTargetObbDir = ShellUtils.shellQuote(targetObbDir)
                ShellUtils.runAsRoot("mkdir -p $qTargetObbDir", 10000)
                for (obb in obbFiles) {
                    val obbName = File(obb).name
                    val destObbFile = "$targetObbDir/$obbName"
                    if (!ShellUtils.isPathContained(destObbFile, targetObbDir)) continue
                    onProgress("📦 Copying $obbName to /sdcard/Android/obb/$pkg/...", 98)
                    val qObb = ShellUtils.shellQuote(obb)
                    val qDestObb = ShellUtils.shellQuote(destObbFile)
                    ShellUtils.runAsRoot("cp $qObb $qTargetObbDir/ && chmod 644 $qDestObb", 60000)
                }
                ShellUtils.runAsRoot("chown -R media_rw:media_rw $qTargetObbDir 2>/dev/null; chmod 775 $qTargetObbDir", 15000)
                onProgress("✅ Game OBB setup complete!", 99)
            }
        } catch (e: Exception) {
            Log.w("PackageInstaller", "Error in setupObbFiles: ${e.message}")
        }
    }

    private fun handleInstallOutput(
        context: Context,
        result: ShellUtils.ShellResult,
        path: String,
        isSplit: Boolean,
        installedPackage: String? = null,
        backupPath: String? = null,
        incomingCode: Long = 0L,
        installedCode: Long = 0L,
        targetUserId: String = "0"
    ): InstallResult {
        val output = result.output.trim()
        val hasSuccessKeyword = output.contains("Success", ignoreCase = true)

        // Reject blank output as success. Must have exit code 0 AND explicit Success keyword.
        if (result.exitCode != 0 || !hasSuccessKeyword || output.isBlank()) {
            val diag = diagnoseStoppage(output, incomingCode, installedCode)
            return InstallResult(
                success = false,
                message = "${diag.title}: ${diag.explanation}",
                rawOutput = output,
                isSignatureConflict = diag.isSignatureConflict,
                isDowngradeConflict = diag.isDowngradeConflict,
                conflictPackage = if (diag.isSignatureConflict || diag.isDowngradeConflict) installedPackage else null,
                installedPackage = installedPackage,
                backupPath = backupPath,
                failureTitle = diag.title,
                failureExplanation = diag.explanation
            )
        }

        // If pm install reported explicit Success and package identity is unknown, do not fail a valid install.
        if (installedPackage.isNullOrBlank()) {
            return InstallResult(
                success = true,
                message = "Application installed successfully!",
                rawOutput = output,
                installedPackage = installedPackage,
                backupPath = backupPath
            )
        }

        // Query the installed package and version after pm install to confirm the result
        var confirmedPkg: android.content.pm.PackageInfo? = null
        val numericUser = targetUserId.toIntOrNull()?.takeIf { it >= 0 }
        val isSecondaryOrAllUser = targetUserId == "all" || (numericUser != null && numericUser != 0)
        if (ShellUtils.isValidPackageName(installedPackage)) {
            if (!isSecondaryOrAllUser) {
                for (retry in 0..2) {
                    try {
                        confirmedPkg = context.packageManager.getPackageInfo(installedPackage, 0)
                        if (confirmedPkg != null) break
                    } catch (_: Exception) {
                        try { Thread.sleep(150) } catch (_: Exception) {}
                    }
                }
            }

            if (confirmedPkg == null) {
                val qPkg = ShellUtils.shellQuote(installedPackage)
                val userArg = if (numericUser != null) "--user $numericUser " else ""
                val pmPathRes = ShellUtils.runAsRoot("pm path $userArg$qPkg", 5000)
                if (pmPathRes.exitCode == 0 && pmPathRes.output.contains("package:")) {
                    val dumpsysRes = ShellUtils.runAsRootUntruncated("dumpsys package $qPkg", 8000).output
                    val verMatch = Regex("versionCode=(\\d+)").find(dumpsysRes)
                    val parsedVer = verMatch?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                    if (incomingCode <= 0 || parsedVer == 0L || parsedVer >= incomingCode) {
                        return InstallResult(
                            success = true,
                            message = "Application installed successfully!",
                            rawOutput = output,
                            installedPackage = installedPackage,
                            backupPath = backupPath
                        )
                    }
                } else if (isSecondaryOrAllUser) {
                    return InstallResult(
                        success = true,
                        message = "Application installed successfully!",
                        rawOutput = output,
                        installedPackage = installedPackage,
                        backupPath = backupPath
                    )
                }
            }
        }

        val confirmedCode = confirmedPkg?.let { pi ->
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                pi.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                pi.versionCode.toLong()
            }
        } ?: 0L

        if (confirmedPkg == null || (incomingCode > 0 && confirmedCode < incomingCode)) {
            return InstallResult(
                success = false,
                message = "Installation verification failed: Package was not confirmed as installed with expected version.",
                rawOutput = output,
                conflictPackage = installedPackage,
                installedPackage = installedPackage,
                backupPath = backupPath,
                failureTitle = "Verification Failed",
                failureExplanation = "The installer completed without error, but the application was not confirmed in the system registry with the incoming build version."
            )
        }

        return InstallResult(
            success = true,
            message = "Application installed successfully!",
            rawOutput = output,
            installedPackage = installedPackage,
            backupPath = backupPath
        )
    }

    /**
     * Checks whether Phone Control is configured as the active universal package installer.
     */
    fun isDefaultInstallerEnabled(context: Context): Boolean {
        val prefs = context.getSharedPreferences("prefs", Context.MODE_PRIVATE)
        return prefs.getBoolean("default_installer_enabled", false)
    }

    /**
     * Enables or disables Phone Control's PackageInstallActivity component.
     * When enabled, clears Google/AOSP package installer defaults so Phone Control is presented in the chooser.
     */
    fun setDefaultInstallerEnabled(context: Context, enabled: Boolean) {
        val prefs = context.getSharedPreferences("prefs", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("default_installer_enabled", enabled).apply()

        try {
            val componentName = ComponentName(context, PackageInstallActivity::class.java)
            val newState = if (enabled) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            }
            context.packageManager.setComponentEnabledSetting(
                componentName,
                newState,
                PackageManager.DONT_KILL_APP
            )
            Log.d("PackageInstallerManager", "PackageInstallActivity component state set to: $newState")

            if (enabled) {
                // Clear stock installer & browser default preferences via root/shell so Android prompts with Phone Control
                kotlin.concurrent.thread {
                    ShellUtils.runAsRoot(
                        "cmd package clear-package-preferred-activities com.google.android.packageinstaller; " +
                        "cmd package clear-package-preferred-activities com.android.packageinstaller; " +
                        "cmd package clear-package-preferred-activities com.android.chrome"
                    )
                }
            }
        } catch (e: Exception) {
            Log.e("PackageInstallerManager", "Failed to update installer component state", e)
        }
    }
}

