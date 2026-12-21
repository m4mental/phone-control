package com.example.phonecontrol

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.*

object AppBackupManager {

    const val DEFAULT_VAULT_PATH = "/sdcard/PHONE_CONTROL/App_Vault"

    /**
     * Data class to hold backup information.
     */
    data class BackupInfo(
        val packageName: String,
        val appName: String,
        val version: String,
        val versionCode: Long,
        val date: String,
        val notes: String,
        val hasData: Boolean,
        val hasApk: Boolean,
        val hasObb: Boolean = false
    ) {
        fun toJson(): String {
            val json = JSONObject()
            json.put("package_name", packageName)
            json.put("app_name", appName)
            json.put("version", version)
            json.put("version_code", versionCode)
            json.put("date", date)
            json.put("notes", notes)
            json.put("has_data", hasData)
            json.put("has_apk", hasApk)
            json.put("has_obb", hasObb)
            return json.toString(4)
        }
    }

    /**
     * Extracts App Info (Version, Name, etc.)
     */
    fun getAppInfo(context: Context, packageName: String): BackupInfo? {
        return try {
            val pm = context.packageManager
            val info = pm.getPackageInfo(packageName, 0)
            val appInfo = pm.getApplicationInfo(packageName, 0)
            val appName = pm.getApplicationLabel(appInfo).toString()
            val date = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date())
            
            val verCode = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
            BackupInfo(
                packageName,
                appName,
                info.versionName ?: "Unknown",
                verCode,
                date,
                "",
                hasData = true,
                hasApk = true
            )
        } catch (e: Exception) {
            null
        }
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

    /**
     * Core Backup Engine: Runs in background via Service.
     */
    fun performBackup(
        context: Context,
        info: BackupInfo,
        masterPath: String,
        includeApk: Boolean,
        includeData: Boolean,
        includeObb: Boolean,
        onProgress: (Int, String) -> Unit
    ): Boolean {
        if (!ShellUtils.isValidPackageName(info.packageName)) return false
        if (!ShellUtils.isPathContained(masterPath, "/sdcard/PHONE_CONTROL")) return false

        val backupDir = "$masterPath/${info.packageName}_${System.currentTimeMillis()}"
        if (!ShellUtils.isPathContained(backupDir, masterPath)) return false

        val qPkg = ShellUtils.shellQuote(info.packageName)
        val qBackupDir = ShellUtils.shellQuote(backupDir)
        var actualHasApk = false
        var actualHasData = false
        var actualHasObb = false

        try {
            if (!ShellUtils.runAsRoot("mkdir -p $qBackupDir", 15000).isSuccess) return false

            // 1. APK Backup (supports standalone and split APKs)
            if (includeApk) {
                onProgress(15, "Extracting APK files...")
                val pmPathRes = ShellUtils.runAsRootUntruncated("pm path $qPkg", 15000)
                if (!pmPathRes.isSuccess) return false
                val apkPaths = pmPathRes.output.lines()
                    .map { it.trim() }
                    .filter { it.startsWith("package:") }
                    .map { it.removePrefix("package:").trim() }
                    .filter { it.isNotBlank() }

                if (apkPaths.isEmpty()) return false

                if (apkPaths.size == 1) {
                    val qSrc = ShellUtils.shellQuote(apkPaths[0])
                    val qDst = ShellUtils.shellQuote("$backupDir/base.apk")
                    if (!ShellUtils.runAsRoot("cp $qSrc $qDst", 180000).isSuccess) return false
                } else {
                    val apksDir = "$backupDir/apks"
                    val qApksDir = ShellUtils.shellQuote(apksDir)
                    if (!ShellUtils.runAsRoot("mkdir -p $qApksDir", 15000).isSuccess) return false
                    for ((index, apkPath) in apkPaths.withIndex()) {
                        val safeName = File(apkPath).name.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                        val qSrc = ShellUtils.shellQuote(apkPath)
                        val qDst = ShellUtils.shellQuote("$apksDir/${index}_$safeName")
                        if (!ShellUtils.runAsRoot("cp $qSrc $qDst", 180000).isSuccess) return false
                    }
                }
                actualHasApk = true
            }

            // 2. Data Backup (tar.gz)
            if (includeData) {
                onProgress(45, "Flushing and archiving app data...")
                ShellUtils.runAsRoot("am force-stop $qPkg && sync", 15000)
                val dataPath = "/data/data/${info.packageName}"
                val qDataPath = ShellUtils.shellQuote(dataPath)
                val qDataOutput = ShellUtils.shellQuote("$backupDir/data.tar.gz")

                if (!ShellUtils.runAsRoot("test -d $qDataPath", 10000).isSuccess) return false

                // Toybox tar requires --exclude before -C <dir> .
                val tarCmd = "tar --exclude='cache' --exclude='code_cache' -czf $qDataOutput -C $qDataPath ."
                var tarResult = ShellUtils.runAsRoot(tarCmd, 240000)

                if (!tarResult.isSuccess) {
                    onProgress(55, "Data compression fallback...")
                    tarResult = ShellUtils.runAsRoot("tar -czf $qDataOutput -C $qDataPath .", 240000)
                }
                if (!tarResult.isSuccess || !ShellUtils.runAsRoot("test -s $qDataOutput", 10000).isSuccess) {
                    return false
                }
                actualHasData = true
            }

            // 3. OBB Backup
            if (includeObb) {
                onProgress(75, "Compressing OBB game data...")
                val obbPath = "/sdcard/Android/obb/${info.packageName}"
                val qObbPath = ShellUtils.shellQuote(obbPath)
                val qObbOutput = ShellUtils.shellQuote("$backupDir/obb.tar.gz")

                if (ShellUtils.runAsRoot("test -d $qObbPath", 10000).isSuccess) {
                    val obbRes = ShellUtils.runAsRoot("tar -czf $qObbOutput -C $qObbPath .", 300000)
                    if (!obbRes.isSuccess) return false
                    actualHasObb = true
                }
            }

            // 4. Metadata
            onProgress(90, "Saving metadata...")
            val finalInfo = info.copy(hasApk = actualHasApk, hasData = actualHasData, hasObb = actualHasObb)
            val metadataFile = File.createTempFile("metadata_", ".json", context.cacheDir)
            try {
                metadataFile.writeText(finalInfo.toJson())
                val qMetaSrc = ShellUtils.shellQuote(metadataFile.absolutePath)
                val qMetaDst = ShellUtils.shellQuote("$backupDir/info.json")
                if (!ShellUtils.runAsRoot("cp $qMetaSrc $qMetaDst", 30000).isSuccess) return false
            } finally {
                if (metadataFile.exists()) metadataFile.delete()
            }

            onProgress(100, "Backup Complete!")
            return true
        } catch (e: Exception) {
            return false
        }
    }

    /**
     * Restore Engine: Granularly restores APK, Data, and/or OBB based on user selection.
     */
    fun performRestore(
        context: Context,
        backupPath: String,
        restoreApk: Boolean = true,
        restoreData: Boolean = true,
        restoreObb: Boolean = true,
        onProgress: (Int, String) -> Unit
    ): Boolean {
        if (!ShellUtils.isPathContained(backupPath, "/sdcard/PHONE_CONTROL") ||
            backupPath == "/sdcard/PHONE_CONTROL" ||
            backupPath == DEFAULT_VAULT_PATH
        ) {
            return false
        }

        try {
            val qInfoPath = ShellUtils.shellQuote("$backupPath/info.json")
            val infoRes = ShellUtils.runAsRoot("cat $qInfoPath", 15000)
            if (!infoRes.isSuccess || infoRes.output.isBlank()) return false

            val infoJson = JSONObject(infoRes.output)
            val pkg = infoJson.getString("package_name")
            if (!ShellUtils.isValidPackageName(pkg)) return false

            val hasApk = infoJson.optBoolean("has_apk", true)
            val hasData = infoJson.optBoolean("has_data", true)
            val hasObb = infoJson.optBoolean("has_obb", false)

            val qPkg = ShellUtils.shellQuote(pkg)
            val dataTarPath = "$backupPath/data.tar.gz"
            val qDataTar = ShellUtils.shellQuote(dataTarPath)
            val obbTarPath = "$backupPath/obb.tar.gz"
            val qObbTar = ShellUtils.shellQuote(obbTarPath)

            // Validate archive integrity & guard against Tar Slip BEFORE modifying or deleting any live data
            if (restoreData && hasData) {
                if (!ShellUtils.runAsRoot("test -f $qDataTar", 10000).isSuccess) return false
                onProgress(10, "Verifying data archive integrity...")
                if (!isTarArchiveSafe(qDataTar, 120000)) return false
            }
            if (restoreObb && hasObb) {
                if (!ShellUtils.runAsRoot("test -f $qObbTar", 10000).isSuccess) return false
                onProgress(15, "Verifying OBB archive integrity...")
                if (!isTarArchiveSafe(qObbTar, 120000)) return false
            }

            // 1. Install APK(s) if selected & available (supports split APK sessions)
            if (restoreApk && hasApk) {
                val apksDir = "$backupPath/apks"
                val qApksDir = ShellUtils.shellQuote(apksDir)
                val splitListRes = ShellUtils.runAsRootUntruncated("find $qApksDir -maxdepth 1 -type f -name '*.apk' 2>/dev/null", 15000)
                val splitApks = if (splitListRes.isSuccess) {
                    splitListRes.output.lines().map { it.trim() }.filter { it.isNotBlank() }
                } else {
                    emptyList()
                }

                if (splitApks.size > 1) {
                    onProgress(20, "Installing ${splitApks.size} split APKs...")
                    val createRes = ShellUtils.runAsRoot("pm install-create -r", 20000)
                    val sessionId = Regex("\\[(\\d+)\\]").find(createRes.output)?.groupValues?.get(1)
                    if (!createRes.isSuccess || sessionId == null) return false

                    for ((index, apkPath) in splitApks.withIndex()) {
                        if (!ShellUtils.isPathContained(apkPath, apksDir)) {
                            ShellUtils.runAsRoot("pm install-abandon $sessionId 2>/dev/null", 10000)
                            return false
                        }
                        val qApkPath = ShellUtils.shellQuote(apkPath)
                        val splitName = "split_${index}_" + File(apkPath).name.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                        val qSplitName = ShellUtils.shellQuote(splitName)
                        val size = ShellUtils.runAsRoot("stat -c%s $qApkPath 2>/dev/null || wc -c < $qApkPath", 10000)
                            .output.trim().toLongOrNull() ?: return false
                        val writeRes = ShellUtils.runAsRoot("pm install-write -S $size $sessionId $qSplitName $qApkPath", 180000)
                        if (!writeRes.isSuccess || writeRes.output.contains("Failure", ignoreCase = true)) {
                            ShellUtils.runAsRoot("pm install-abandon $sessionId 2>/dev/null", 10000)
                            return false
                        }
                    }

                    val commitRes = ShellUtils.runAsRoot("pm install-commit $sessionId", 180000)
                    if (!commitRes.isSuccess || !commitRes.output.contains("Success", ignoreCase = true)) return false
                } else {
                    val singleApk = splitApks.firstOrNull() ?: "$backupPath/base.apk"
                    val qSingleApk = ShellUtils.shellQuote(singleApk)
                    if (!ShellUtils.runAsRoot("test -f $qSingleApk", 10000).isSuccess) return false
                    onProgress(20, "Installing APK...")
                    val installRes = ShellUtils.runAsRoot("pm install -r $qSingleApk", 180000)
                    if (!installRes.isSuccess || !installRes.output.contains("Success", ignoreCase = true)) return false
                }
            }

            // 2. Restore Data if selected & available
            if (restoreData && hasData) {
                onProgress(50, "Restoring app data folders...")
                val uid = try {
                    context.packageManager.getApplicationInfo(pkg, 0).uid
                } catch (_: Exception) {
                    return false
                }
                if (uid <= 0) return false

                ShellUtils.runAsRoot("am force-stop $qPkg", 15000)

                val dataPath = "/data/data/$pkg"
                val qDataPath = ShellUtils.shellQuote(dataPath)
                if (!ShellUtils.runAsRoot("test -d $qDataPath", 10000).isSuccess) return false
                if (!ShellUtils.runAsRoot("find $qDataPath -mindepth 1 -delete", 120000).isSuccess) return false
                if (!ShellUtils.runAsRoot("tar -xzf $qDataTar -C $qDataPath", 300000).isSuccess) return false

                // Fix UID Permissions & SELinux Context
                onProgress(70, "Fixing data permissions & SELinux...")
                if (!ShellUtils.runAsRoot("chown -R $uid:$uid $qDataPath", 60000).isSuccess) return false
                if (!ShellUtils.runAsRoot("restorecon -R $qDataPath", 60000).isSuccess) return false
            }

            // 3. Restore OBB if selected & available
            if (restoreObb && hasObb) {
                onProgress(85, "Restoring OBB media data...")
                val obbPath = "/sdcard/Android/obb/$pkg"
                val qObbPath = ShellUtils.shellQuote(obbPath)
                if (!ShellUtils.runAsRoot("mkdir -p $qObbPath", 15000).isSuccess) return false
                if (!ShellUtils.runAsRoot("find $qObbPath -mindepth 1 -delete", 120000).isSuccess) return false
                if (!ShellUtils.runAsRoot("tar -xzf $qObbTar -C $qObbPath", 300000).isSuccess) return false
            }

            onProgress(100, "Restore Complete!")
            return true
        } catch (e: Exception) {
            return false
        }
    }
}
