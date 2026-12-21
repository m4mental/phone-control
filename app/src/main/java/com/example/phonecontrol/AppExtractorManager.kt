package com.example.phonecontrol

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

object AppExtractorManager {
    private const val TAG = "AppExtractorManager"
    const val EXTRACT_DIR = "/sdcard/PHONE_CONTROL/extracted_apks"
    const val BACKUP_DIR = "/sdcard/PHONE_CONTROL/backups"

    data class AppItem(
        val appName: String,
        val packageName: String,
        val versionName: String,
        val versionCode: Long,
        val icon: Drawable?,
        val apkPaths: List<String>,
        val totalSize: Long,
        val isSystemApp: Boolean,
        val isSplit: Boolean
    )

    data class ExtractResult(
        val success: Boolean,
        val outputPath: String?,
        val message: String
    )

    /**
     * Lists all installed apps with APK paths, split detection, and size calculation.
     */
    fun getInstalledApps(context: Context, includeSystem: Boolean = false): List<AppItem> {
        val pm = context.packageManager
        val packages = pm.getInstalledPackages(0)
        val list = mutableListOf<AppItem>()

        for (pkg in packages) {
            val appInfo = pkg.applicationInfo ?: continue
            val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0

            if (!includeSystem && isSystem) {
                // Skip core system apps unless requested
                continue
            }

            val appName = try {
                pm.getApplicationLabel(appInfo).toString()
            } catch (e: Exception) {
                pkg.packageName
            }

            val apkPaths = mutableListOf<String>()
            val sourceDir = appInfo.sourceDir
            if (!sourceDir.isNullOrBlank()) {
                apkPaths.add(sourceDir)
            }
            appInfo.splitSourceDirs?.forEach { splitPath ->
                if (!splitPath.isNullOrBlank() && !apkPaths.contains(splitPath)) {
                    apkPaths.add(splitPath)
                }
            }

            // Fallback to pm path via root if split dirs not accessible
            if (apkPaths.isEmpty() && ShellUtils.isValidPackageName(pkg.packageName)) {
                val res = ShellUtils.runAsRootUntruncated("pm path ${ShellUtils.shellQuote(pkg.packageName)}", 5000)
                if (res.exitCode == 0) {
                    res.output.split("\n").forEach { line ->
                        val clean = line.trim().removePrefix("package:").trim()
                        if (clean.isNotBlank()) apkPaths.add(clean)
                    }
                }
            }

            var totalSize = 0L
            for (p in apkPaths) {
                val f = File(p)
                if (f.exists()) {
                    totalSize += f.length()
                }
            }

            val icon = try {
                pm.getApplicationIcon(appInfo)
            } catch (e: Exception) {
                null
            }

            list.add(
                AppItem(
                    appName = appName,
                    packageName = pkg.packageName,
                    versionName = pkg.versionName ?: "1.0",
                    versionCode = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                        pkg.longVersionCode
                    } else {
                        @Suppress("DEPRECATION")
                        pkg.versionCode.toLong()
                    },
                    icon = icon,
                    apkPaths = apkPaths,
                    totalSize = totalSize,
                    isSystemApp = isSystem,
                    isSplit = apkPaths.size > 1
                )
            )
        }

        return list.sortedBy { it.appName.lowercase() }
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
     * Extracts an installed app into a standalone .apk or bundle .apks archive in /sdcard/PHONE_CONTROL/extracted_apks/.
     */
    fun extractApp(context: Context, app: AppItem, onProgress: (String) -> Unit): ExtractResult {
        if (!ShellUtils.isValidPackageName(app.packageName)) {
            return ExtractResult(false, null, "Invalid package name.")
        }
        try {
            val qExtractDir = ShellUtils.shellQuote(EXTRACT_DIR)
            onProgress("📁 Preparing extraction destination...")
            ShellUtils.runAsRoot("mkdir -p $qExtractDir && chmod 755 $qExtractDir", 5000)

            val safeName = app.appName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
            val safeVersion = app.versionName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
            val baseFileName = "${safeName}_v${safeVersion}_${app.packageName}"

            // 1. Single APK extraction
            if (!app.isSplit && app.apkPaths.isNotEmpty()) {
                val outPath = "$EXTRACT_DIR/$baseFileName.apk"
                onProgress("📤 Copying base APK (${formatSize(app.totalSize)})...")
                val qSrc = ShellUtils.shellQuote(app.apkPaths[0])
                val qOutPath = ShellUtils.shellQuote(outPath)
                val copyCmd = "cp $qSrc $qOutPath && chmod 644 $qOutPath"
                val res = ShellUtils.runAsRoot(copyCmd, 60000)

                val exists = File(outPath).exists() || ShellUtils.runAsRoot("test -f $qOutPath", 5000).isSuccess
                if (res.isSuccess && exists) {
                    return ExtractResult(true, outPath, "Exported successfully as standalone APK.")
                } else {
                    return ExtractResult(false, null, "Failed to copy APK: ${res.output}")
                }
            }

            // 2. Multi-Split APK bundle extraction (.apks)
            val outApks = "$EXTRACT_DIR/$baseFileName.apks"
            val qOutApks = ShellUtils.shellQuote(outApks)
            onProgress("📦 Packaging ${app.apkPaths.size} split APKs into .apks bundle...")

            // Stage in app cache directory (owned by app UID, mode 700/600) then zip natively using Java ZipOutputStream
            val staging = File(context.cacheDir, "extractor_staging_${System.currentTimeMillis()}")
            if (!staging.mkdirs()) {
                return ExtractResult(false, null, "Failed to create staging directory.")
            }
            val appUid = android.os.Process.myUid()
            val qStaging = ShellUtils.shellQuote(staging.absolutePath)
            var zipSuccess = false
            val localZip = File(context.cacheDir, "temp_bundle_${System.currentTimeMillis()}.apks")
            try {
                ShellUtils.runAsRoot("chown $appUid:$appUid $qStaging && chmod 700 $qStaging", 5000)

                for ((i, apkPath) in app.apkPaths.withIndex()) {
                    val fileName = File(apkPath).name
                    onProgress("Adding split [${i + 1}/${app.apkPaths.size}]: $fileName...")
                    val qSrc = ShellUtils.shellQuote(apkPath)
                    val qDst = ShellUtils.shellQuote("${staging.absolutePath}/$fileName")
                    val cpRes = ShellUtils.runAsRoot("cp $qSrc $qDst && chown $appUid:$appUid $qDst && chmod 600 $qDst", 30000)
                    if (!cpRes.isSuccess) {
                        return ExtractResult(false, null, "Failed copying split $fileName: ${cpRes.output}")
                    }
                }

                onProgress("🗜️ Compressing splits into standard .apks bundle...")
                val stagingFiles = staging.listFiles()?.filter { it.isFile } ?: emptyList()
                if (stagingFiles.isNotEmpty()) {
                    ZipOutputStream(java.io.BufferedOutputStream(FileOutputStream(localZip))).use { zos ->
                        val buffer = ByteArray(64 * 1024)
                        for (f in stagingFiles) {
                            val entry = ZipEntry(f.name)
                            zos.putNextEntry(entry)
                            FileInputStream(f).use { fis ->
                                var len: Int
                                while (fis.read(buffer).also { len = it } > 0) {
                                    zos.write(buffer, 0, len)
                                }
                            }
                            zos.closeEntry()
                        }
                    }
                    if (localZip.exists() && localZip.length() > 0) {
                        val qLocal = ShellUtils.shellQuote(localZip.absolutePath)
                        val copyRes = ShellUtils.runAsRoot("cp $qLocal $qOutApks && chmod 644 $qOutApks", 60000)
                        val outExists = File(outApks).exists() || ShellUtils.runAsRoot("test -f $qOutApks", 5000).isSuccess
                        zipSuccess = copyRes.isSuccess && outExists
                    }
                }
            } catch (ze: Exception) {
                Log.e(TAG, "Zip creation failed", ze)
            } finally {
                try { if (localZip.exists()) localZip.delete() } catch (_: Exception) {}
                // Cleanup staging
                ShellUtils.runAsRoot("rm -rf $qStaging", 10000)
            }

            if (zipSuccess) {
                return ExtractResult(true, outApks, "Successfully bundled ${app.apkPaths.size} splits into .apks.")
            } else {
                // Fallback: copy individual splits to a folder
                val outFolder = "$EXTRACT_DIR/$baseFileName"
                val qOutFolder = ShellUtils.shellQuote(outFolder)
                if (!ShellUtils.runAsRoot("mkdir -p $qOutFolder", 5000).isSuccess) {
                    return ExtractResult(false, null, "Failed to create output folder.")
                }
                for (p in app.apkPaths) {
                    val qSrc = ShellUtils.shellQuote(p)
                    if (!ShellUtils.runAsRoot("cp $qSrc $qOutFolder/", 30000).isSuccess) {
                        return ExtractResult(false, null, "Failed copying split APK to folder.")
                    }
                }
                ShellUtils.runAsRoot("chmod 755 $qOutFolder && chmod 644 $qOutFolder/*.apk 2>/dev/null", 5000)
                return ExtractResult(true, outFolder, "Exported ${app.apkPaths.size} splits to directory.")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Extraction failed for ${app.packageName}", e)
            return ExtractResult(false, null, "Extraction error: ${e.message}")
        }
    }

    /**
     * Backs up complete app APKs (including all splits) and /data/data app data into .backup.tar.gz
     */
    fun backupAppWithData(context: Context, app: AppItem, onProgress: (String) -> Unit): ExtractResult {
        if (!ShellUtils.isValidPackageName(app.packageName)) {
            return ExtractResult(false, null, "Invalid package name.")
        }
        val staging = File(context.cacheDir, "backup_staging_${System.currentTimeMillis()}")
        val qStaging = ShellUtils.shellQuote(staging.absolutePath)
        try {
            val qBackupDir = ShellUtils.shellQuote(BACKUP_DIR)
            onProgress("📁 Preparing backup directory...")
            if (!ShellUtils.runAsRoot("mkdir -p $qBackupDir && chmod 755 $qBackupDir", 5000).isSuccess) {
                return ExtractResult(false, null, "Failed to prepare backup directory.")
            }

            val safeName = app.appName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
            val safeVersion = app.versionName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
            val baseFileName = "${safeName}_v${safeVersion}_${app.packageName}"
            val outArchive = "$BACKUP_DIR/$baseFileName.backup.tar.gz"
            val qOutArchive = ShellUtils.shellQuote(outArchive)
            val qPkg = ShellUtils.shellQuote(app.packageName)

            onProgress("⏸️ Pausing application session...")
            ShellUtils.runAsRoot("am force-stop $qPkg", 10000)

            val qStageApks = ShellUtils.shellQuote("${staging.absolutePath}/apks")
            val qStageData = ShellUtils.shellQuote("${staging.absolutePath}/data")
            if (!ShellUtils.runAsRoot("mkdir -p $qStageApks $qStageData && chmod 700 $qStaging $qStageApks $qStageData", 5000).isSuccess) {
                return ExtractResult(false, null, "Failed to create staging directory.")
            }

            // 1. Copy APKs
            onProgress("📤 Archiving application APKs (${app.apkPaths.size} files)...")
            for (p in app.apkPaths) {
                val fName = File(p).name
                val qSrc = ShellUtils.shellQuote(p)
                val qDst = ShellUtils.shellQuote("${staging.absolutePath}/apks/$fName")
                if (!ShellUtils.runAsRoot("cp $qSrc $qDst && chmod 600 $qDst", 30000).isSuccess) {
                    return ExtractResult(false, null, "Failed to archive APK: $fName")
                }
            }

            // 2. Archive data directory excluding caches (preserving permissions via cp -a)
            onProgress("💾 Archiving application data (/data/data/${app.packageName})...")
            val dataPath = "/data/data/${app.packageName}"
            val qDataPath = ShellUtils.shellQuote(dataPath)
            val qStagedPkgCache = ShellUtils.shellQuote("${staging.absolutePath}/data/${app.packageName}/cache")
            val qStagedPkgCodeCache = ShellUtils.shellQuote("${staging.absolutePath}/data/${app.packageName}/code_cache")
            val copyDataCmd = "if [ -d $qDataPath ]; then cp -a $qDataPath $qStageData/ && rm -rf $qStagedPkgCache $qStagedPkgCodeCache; fi"
            if (!ShellUtils.runAsRoot(copyDataCmd, 120000).isSuccess) {
                return ExtractResult(false, null, "Failed to copy app data directory.")
            }

            // 3. Compress into .backup.tar.gz
            onProgress("🗜️ Compressing complete application bundle...")
            val tarCmd = "tar -czf $qOutArchive -C $qStaging apks data && chmod 644 $qOutArchive"
            val res = ShellUtils.runAsRoot(tarCmd, 240000)

            val exists = File(outArchive).exists() || ShellUtils.runAsRoot("test -f $qOutArchive", 5000).isSuccess
            if (res.isSuccess && exists) {
                val localSize = File(outArchive).takeIf { it.exists() }?.length() ?: 0L
                val bSize = if (localSize > 0L) localSize else {
                    ShellUtils.runAsRoot("stat -c %s $qOutArchive 2>/dev/null || wc -c < $qOutArchive", 5000)
                        .output.trim().toLongOrNull() ?: 0L
                }
                return ExtractResult(true, outArchive, "Complete backup created (${formatSize(bSize)}).")
            } else {
                return ExtractResult(false, null, "Failed to create backup archive: ${res.output}")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Backup failed for ${app.packageName}", e)
            return ExtractResult(false, null, "Backup error: ${e.message}")
        } finally {
            ShellUtils.runAsRoot("rm -rf $qStaging", 10000)
        }
    }

    /**
     * Restores application APKs and /data/data state from a .backup.tar.gz archive.
     */
    fun restoreAppWithData(context: Context, packageName: String, backupFilePath: String, onProgress: (String) -> Unit): Boolean {
        if (!ShellUtils.isValidPackageName(packageName)) return false
        if (!ShellUtils.isPathContained(backupFilePath, "/sdcard/PHONE_CONTROL") || !backupFilePath.endsWith(".tar.gz")) {
            return false
        }
        val staging = File(context.cacheDir, "restore_staging_${System.currentTimeMillis()}")
        val qStaging = ShellUtils.shellQuote(staging.absolutePath)
        val qBackupFile = ShellUtils.shellQuote(backupFilePath)
        val qPkg = ShellUtils.shellQuote(packageName)

        try {
            // Tar Slip & integrity guard before root extraction
            onProgress("🔍 Verifying backup archive integrity...")
            if (!isTarArchiveSafe(qBackupFile, 120000)) {
                return false
            }

            onProgress("📦 Unpacking backup archive...")
            if (!ShellUtils.runAsRoot("mkdir -p $qStaging && chmod 700 $qStaging", 5000).isSuccess) {
                return false
            }

            val untarCmd = "tar -xzpf $qBackupFile -C $qStaging"
            val res = ShellUtils.runAsRoot(untarCmd, 240000)
            if (!res.isSuccess) {
                return false
            }

            // 1. Install APKs if present
            onProgress("📲 Installing application APKs...")
            val apksFolder = "${staging.absolutePath}/apks"
            val qApksFolder = ShellUtils.shellQuote(apksFolder)
            val apkListRes = ShellUtils.runAsRootUntruncated("find $qApksFolder -maxdepth 1 -type f -name '*.apk' 2>/dev/null", 15000)
            val apkFiles = if (apkListRes.isSuccess) {
                apkListRes.output.lines().map { it.trim() }.filter { it.isNotBlank() }
            } else emptyList()

            if (apkFiles.isNotEmpty()) {
                if (apkFiles.size == 1) {
                    val qApk = ShellUtils.shellQuote(apkFiles[0])
                    val installRes = ShellUtils.runAsRoot("pm install -r -d -g $qApk", 180000)
                    if (!installRes.isSuccess || !installRes.output.contains("Success", ignoreCase = true)) {
                        return false
                    }
                } else {
                    val sessionRes = ShellUtils.runAsRoot("pm install-create -r -t -d -g", 20000)
                    val sessionId = Regex("\\[(\\d+)\\]").find(sessionRes.output)?.groupValues?.get(1)
                    if (!sessionRes.isSuccess || sessionId == null) return false

                    for ((idx, apkPath) in apkFiles.withIndex()) {
                        if (!ShellUtils.isPathContained(apkPath, apksFolder)) {
                            ShellUtils.runAsRoot("pm install-abandon $sessionId 2>/dev/null", 10000)
                            return false
                        }
                        val qApk = ShellUtils.shellQuote(apkPath)
                        val splitName = "split_${idx}_" + File(apkPath).name.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                        val qSplitName = ShellUtils.shellQuote(splitName)
                        val size = ShellUtils.runAsRoot("stat -c %s $qApk 2>/dev/null || wc -c < $qApk", 10000)
                            .output.trim().toLongOrNull() ?: run {
                                ShellUtils.runAsRoot("pm install-abandon $sessionId 2>/dev/null", 10000)
                                return false
                            }
                        val writeRes = ShellUtils.runAsRoot("pm install-write -S $size $sessionId $qSplitName $qApk", 180000)
                        if (!writeRes.isSuccess || writeRes.output.contains("Failure", ignoreCase = true)) {
                            ShellUtils.runAsRoot("pm install-abandon $sessionId 2>/dev/null", 10000)
                            return false
                        }
                    }

                    val commitRes = ShellUtils.runAsRoot("pm install-commit $sessionId", 180000)
                    if (!commitRes.isSuccess || !commitRes.output.contains("Success", ignoreCase = true)) {
                        return false
                    }
                }
            }

            // 2. Restore app data
            onProgress("📥 Restoring app data & fixing permissions...")
            ShellUtils.runAsRoot("am force-stop $qPkg", 10000)

            var uid = try {
                context.packageManager.getApplicationInfo(packageName, 0).uid
            } catch (_: Exception) {
                -1
            }
            if (uid <= 0) {
                val uidRes = ShellUtils.runAsRoot("dumpsys package $qPkg | grep -m 5 userId=", 5000)
                uid = Regex("userId=(\\d+)").find(uidRes.output)?.groupValues?.get(1)?.toIntOrNull() ?: -1
            }
            if (uid <= 0) {
                return false
            }

            val stagedDataPath = "${staging.absolutePath}/data/$packageName"
            val qStagedDataPath = ShellUtils.shellQuote(stagedDataPath)
            val targetDataPath = "/data/data/$packageName"
            val qTargetDataPath = ShellUtils.shellQuote(targetDataPath)

            if (ShellUtils.runAsRoot("test -d $qStagedDataPath", 5000).isSuccess) {
                if (!ShellUtils.runAsRoot("test -d $qTargetDataPath", 5000).isSuccess) return false
                if (!ShellUtils.runAsRoot("cp -a $qStagedDataPath/. $qTargetDataPath/", 180000).isSuccess) return false
                if (!ShellUtils.runAsRoot("chown -R $uid:$uid $qTargetDataPath", 60000).isSuccess) return false
                if (!ShellUtils.runAsRoot("restorecon -R $qTargetDataPath", 60000).isSuccess) return false
            }

            return true
        } catch (e: Exception) {
            Log.e(TAG, "Restore failed for $packageName", e)
            return false
        } finally {
            ShellUtils.runAsRoot("rm -rf $qStaging", 10000)
        }
    }

    fun getFolderSize(dir: File): Long {
        var size: Long = 0
        dir.listFiles()?.forEach { file ->
            size += if (file.isDirectory) getFolderSize(file) else file.length()
        }
        return size
    }

    fun formatSize(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1024) {
            String.format("%.2f GB", mb / 1024.0)
        } else {
            String.format("%.1f MB", mb)
        }
    }
}
