package com.example.phonecontrol

import android.app.ProgressDialog
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.switchmaterial.SwitchMaterial
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

class SettingsActivity : AppCompatActivity() {

    private lateinit var layoutToggleContainer: LinearLayout
    private lateinit var tvDiagRoot: TextView
    private lateinit var tvDiagSelinux: TextView
    private lateinit var tvDiagKernel: TextView
    private lateinit var tvDiagEventEngine: TextView
    private lateinit var btnToggleExpandAll: MaterialButton
    private lateinit var etSearchFeatures: EditText

    private val expandedCategoryKeys = mutableSetOf<String>()
    private var hasInitializedExpansion = false
    private val categoryHolders = mutableListOf<CategoryViewHolder>()
    private var refreshWirelessAdbUiCallback: ((Boolean) -> Unit)? = null

    data class SubFeature(
        val title: String,
        val prefKey: String,
        val summary: String,
        val defaultEnabled: Boolean,
        val iconRes: Int
    )

    data class MasterCategory(
        val title: String,
        val masterKey: String,
        val accentColor: String,
        val iconRes: Int,
        val subFeatures: List<SubFeature>,
        val description: String = ""
    )

    private class SubFeatureViewItem(
        val sub: SubFeature,
        val view: View,
        val sw: SwitchMaterial
    )

    private class CategoryViewHolder(
        val category: MasterCategory,
        val cardView: MaterialCardView,
        val containerSub: LinearLayout,
        val divider: View,
        val ivChevron: ImageView,
        val tvSubtitle: TextView,
        val tvBadge: TextView,
        val swMaster: SwitchMaterial,
        var subItems: List<SubFeatureViewItem> = emptyList()
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        thread { BackupManager.ensureStorageStructure() }

        findViewById<MaterialToolbar>(R.id.toolbarSettings).setNavigationOnClickListener { finish() }
        layoutToggleContainer = findViewById(R.id.layoutToggleContainer)

        tvDiagRoot = findViewById(R.id.tvDiagRoot)
        tvDiagSelinux = findViewById(R.id.tvDiagSelinux)
        tvDiagKernel = findViewById(R.id.tvDiagKernel)
        tvDiagEventEngine = findViewById(R.id.tvDiagEventEngine)

        // Setup Diagnostics
        loadDiagnosticsAsync()

        // 1-Click Presets
        findViewById<Button>(R.id.btnPresetGaming).setOnClickListener { applyPreset("Gaming") }
        findViewById<Button>(R.id.btnPresetBattery).setOnClickListener { applyPreset("Battery") }
        findViewById<Button>(R.id.btnPresetBalance).setOnClickListener { applyPreset("Balance") }

        // Maintenance & Actions
        findViewById<Button>(R.id.btnKillSwitch).setOnClickListener { showKillSwitchDialog() }
        findViewById<Button>(R.id.btnSafeUninstall).setOnClickListener { showSafeUninstallDialog() }
        
        findViewById<Button>(R.id.btnBackup).setOnClickListener {
            thread {
                val success = BackupManager.saveBackupAuto(this)
                runOnUiThread { Toast.makeText(this, if (success) "Backup Saved to /sdcard/PHONE_CONTROL!" else "Backup Failed!", Toast.LENGTH_SHORT).show() }
            }
        }
        findViewById<Button>(R.id.btnRestore).setOnClickListener {
            thread {
                val success = BackupManager.restoreLatestAuto(this)
                runOnUiThread {
                    if (success) { 
                        Toast.makeText(this, "Configuration Restored!", Toast.LENGTH_SHORT).show()
                        refreshToggles() 
                    } else {
                        Toast.makeText(this, "No Backup Found!", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        // Share & Import
        findViewById<Button>(R.id.btnShareConfig).setOnClickListener { shareConfiguration() }
        findViewById<Button>(R.id.btnImportConfig).setOnClickListener { showImportDialog() }

        btnToggleExpandAll = findViewById(R.id.btnToggleExpandAll)
        etSearchFeatures = findViewById(R.id.etSearchFeatures)

        btnToggleExpandAll.setOnClickListener {
            val willExpandAll = expandedCategoryKeys.size < categoryHolders.size
            for (holder in categoryHolders) {
                if (willExpandAll) {
                    if (holder.subItems.isEmpty()) {
                        renderSubFeatures(holder, holder.swMaster.isChecked)
                    }
                    holder.containerSub.visibility = View.VISIBLE
                    holder.divider.visibility = View.VISIBLE
                    holder.ivChevron.animate().rotation(180f).setDuration(220).start()
                    expandedCategoryKeys.add(holder.category.masterKey)
                } else {
                    holder.containerSub.visibility = View.GONE
                    holder.divider.visibility = View.GONE
                    holder.ivChevron.animate().rotation(0f).setDuration(220).start()
                    expandedCategoryKeys.remove(holder.category.masterKey)
                }
            }
            updateExpandAllButtonText()
        }

        etSearchFeatures.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                filterFeatures(s?.toString() ?: "")
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        setupIndependentWirelessAdbCard()
        setupAboutCard()
        refreshToggles()
    }

    private val adbUiReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: android.content.Intent?) {
            refreshWirelessAdbUiCallback?.invoke(WirelessAdbManager.isEnabled(this@SettingsActivity))
        }
    }

    override fun onStart() {
        super.onStart()
        val filter = android.content.IntentFilter("com.example.phonecontrol.UPDATE_UI")
        androidx.core.content.ContextCompat.registerReceiver(
            this,
            adbUiReceiver,
            filter,
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    override fun onStop() {
        try { unregisterReceiver(adbUiReceiver) } catch (e: Exception) {}
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        if (categoryHolders.isEmpty()) {
            setupIndependentWirelessAdbCard()
            setupAboutCard()
            refreshToggles()
        } else {
            syncToggleStates()
        }
        refreshWirelessAdbUiCallback?.invoke(WirelessAdbManager.isEnabled(this))
    }

    private fun setupAboutCard() {
        val tvVersion = findViewById<TextView>(R.id.tvAboutVersion) ?: return
        val tvArch = findViewById<TextView>(R.id.tvAboutArch) ?: return
        val tvRoot = findViewById<TextView>(R.id.tvAboutRootStatus) ?: return
        val tvBadge = findViewById<TextView>(R.id.tvAboutChannelBadge)
        val btnGitHub = findViewById<Button>(R.id.btnAboutGitHub) ?: return
        val btnCheckUpdates = findViewById<Button>(R.id.btnCheckUpdates)

        val pkgInfo = try {
            packageManager.getPackageInfo(packageName, 0)
        } catch (e: Exception) { null }

        val verName = pkgInfo?.versionName ?: "1.0"
        val verCode = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            pkgInfo?.longVersionCode ?: 1L
        } else {
            @Suppress("DEPRECATION")
            (pkgInfo?.versionCode ?: 1).toLong()
        }

        tvVersion.text = "v$verName (Dev Beta • Build $verCode)"
        tvBadge?.apply {
            text = "BETA"
            setTextColor(Color.parseColor("#00E5FF"))
            setBackgroundColor(Color.parseColor("#002833"))
        }
        tvArch.text = "Arch: ${android.os.Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a"}"

        tvRoot.text = "Root: Checking..."
        thread {
            val isRooted = ShellUtils.checkRootStandalone()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (isRooted) {
                    tvRoot.text = "Root: Active"
                    tvRoot.setTextColor(Color.parseColor("#00E676"))
                } else {
                    tvRoot.text = "Root: Non-Root"
                    tvRoot.setTextColor(Color.parseColor("#FF5252"))
                }
            }
        }

        btnCheckUpdates?.setOnClickListener {
            checkForAppUpdates(btnCheckUpdates)
        }

        btnGitHub.setOnClickListener {
            try {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/m4mental/phone-control/releases"))
                startActivity(intent)
            } catch (e: Exception) {
                Toast.makeText(this, "Could not open browser", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun checkForAppUpdates(btnCheck: Button) {
        btnCheck.isEnabled = false
        btnCheck.text = "🔍 Checking GitHub Releases (Root)..."

        thread {
            try {
                val (success, responseBody, errorMsg) = RootNetManager.fetchHttps(
                    this@SettingsActivity,
                    "https://api.github.com/repos/m4mental/phone-control/releases/latest"
                )

                if (!success || responseBody.isBlank()) {
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        btnCheck.isEnabled = true
                        btnCheck.text = "⚡ Check for Updates"
                        AlertDialog.Builder(this@SettingsActivity)
                            .setTitle("Update Check via Root")
                            .setMessage("Could not fetch release via Root Shell: $errorMsg\n\nWould you like to open the GitHub Releases page in your browser instead?")
                            .setPositiveButton("🌐 Open in Browser") { _, _ ->
                                try {
                                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/m4mental/phone-control/releases")))
                                } catch (e: Exception) {}
                            }
                            .setNegativeButton("Cancel", null)
                            .show()
                    }
                    return@thread
                }

                val json = JSONObject(responseBody)
                val tagName = json.optString("tag_name", "")
                val releaseName = json.optString("name", tagName)
                val changelog = json.optString("body", "No changelog provided.")
                val assets = json.optJSONArray("assets")

                var apkDownloadUrl: String? = null
                var apkFileName = "phonecontrol-update.apk"
                var apkSizeBytes = 0L

                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val asset = assets.getJSONObject(i)
                        val aName = asset.optString("name", "")
                        if (aName.endsWith(".apk", ignoreCase = true)) {
                            apkDownloadUrl = asset.optString("browser_download_url")
                            apkFileName = aName
                            apkSizeBytes = asset.optLong("size", 0L)
                            break
                        }
                    }
                }

                val currentVersion = packageManager.getPackageInfo(packageName, 0).versionName ?: "1.0.0"
                val cleanRemoteTag = tagName.removePrefix("v").trim()
                val cleanCurrent = currentVersion.removePrefix("v").trim()

                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    btnCheck.isEnabled = true
                    btnCheck.text = "⚡ Check for Updates"

                    if (apkDownloadUrl.isNullOrBlank()) {
                        Toast.makeText(this@SettingsActivity, "Latest release ($tagName) has no APK asset attached.", Toast.LENGTH_LONG).show()
                        return@runOnUiThread
                    }

                    showUpdateAvailableDialog(
                        tagName = tagName,
                        releaseName = releaseName,
                        changelog = changelog,
                        downloadUrl = apkDownloadUrl,
                        fileName = apkFileName,
                        fileSizeBytes = apkSizeBytes,
                        isNewer = cleanRemoteTag != cleanCurrent
                    )
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    btnCheck.isEnabled = true
                    btnCheck.text = "⚡ Check for Updates"
                    Toast.makeText(this@SettingsActivity, "Check failed: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun showUpdateAvailableDialog(
        tagName: String,
        releaseName: String,
        changelog: String,
        downloadUrl: String,
        fileName: String,
        fileSizeBytes: Long,
        isNewer: Boolean
    ) {
        val sizeFormatted = if (fileSizeBytes > 0) String.format(java.util.Locale.US, "%.1f MB", fileSizeBytes / (1024.0 * 1024.0)) else "Unknown Size"
        val dialogView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 36, 48, 20)
            setBackgroundColor(Color.parseColor("#15151A"))
        }

        val tvTitle = TextView(this).apply {
            text = if (isNewer) "🚀 New Update: $tagName" else "ℹ️ Current Version: $tagName"
            setTextColor(if (isNewer) Color.parseColor("#00E676") else Color.parseColor("#00E5FF"))
            textSize = 18f
            setTypeface(null, android.graphics.Typeface.BOLD)
        }
        dialogView.addView(tvTitle)

        val tvMeta = TextView(this).apply {
            text = "Package: $fileName • Size: $sizeFormatted"
            setTextColor(Color.parseColor("#AAAAAA"))
            textSize = 12f
            setPadding(0, 8, 0, 16)
        }
        dialogView.addView(tvMeta)

        val scroll = android.widget.ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 400)
        }
        val tvLog = TextView(this).apply {
            text = changelog
            setTextColor(Color.parseColor("#DDDDDD"))
            textSize = 13f
        }
        scroll.addView(tvLog)
        dialogView.addView(scroll)

        val dialog = AlertDialog.Builder(this)
            .setView(dialogView)
            .setPositiveButton("⚡ Download & Root Install", null)
            .setNeutralButton("🌐 Browser") { _, _ ->
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(downloadUrl)))
                } catch (e: Exception) {
                    Toast.makeText(this, "Could not open browser: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel") { d, _ -> d.dismiss() }
            .create()

        dialog.show()

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            dialog.dismiss()
            startDownloadAndInstallUpdate(downloadUrl, fileName, fileSizeBytes)
        }
    }

    private fun startDownloadAndInstallUpdate(downloadUrl: String, fileName: String, fileSizeBytes: Long = 0L) {
        @Suppress("DEPRECATION")
        val progressDialog = ProgressDialog(this).apply {
            setTitle("📥 Downloading Update (via Root)")
            setMessage("Downloading latest APK via root shell...")
            setProgressStyle(ProgressDialog.STYLE_SPINNER)
            setCancelable(false)
            show()
        }

        thread {
            val safeBaseName = File(fileName).name.ifBlank { "phonecontrol-update.apk" }
            val destination = File(cacheDir, safeBaseName)

            if (!ShellUtils.isPathContained(destination.absolutePath, cacheDir.absolutePath)) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    try { if (progressDialog.isShowing) progressDialog.dismiss() } catch (_: Exception) {}
                    AlertDialog.Builder(this@SettingsActivity)
                        .setTitle("Security Error")
                        .setMessage("Illegal file path detected: Update file must be contained within the cache directory.")
                        .setPositiveButton("OK", null)
                        .show()
                }
                return@thread
            }

            val (downloadSuccess, downloadError) = RootNetManager.downloadFile(
                context = this@SettingsActivity,
                url = downloadUrl,
                destination = destination,
                expectedSizeBytes = if (fileSizeBytes > 0L) fileSizeBytes else null
            )

            if (!downloadSuccess) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    try { if (progressDialog.isShowing) progressDialog.dismiss() } catch (_: Exception) {}
                    AlertDialog.Builder(this@SettingsActivity)
                        .setTitle("Download Failed")
                        .setMessage("Root download failed: $downloadError\n\nWould you like to download directly via your browser?")
                        .setPositiveButton("🌐 Open in Browser") { _, _ ->
                            try {
                                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(downloadUrl)))
                            } catch (e: Exception) {}
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
                return@thread
            }

            // Verify package identity, signer certificates, and higher version code before root install
            val archiveFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                PackageManager.GET_SIGNING_CERTIFICATES
            } else {
                @Suppress("DEPRECATION")
                PackageManager.GET_SIGNATURES
            }

            val archiveInfo = try {
                packageManager.getPackageArchiveInfo(destination.absolutePath, archiveFlags)
            } catch (e: Exception) {
                null
            }

            if (archiveInfo == null) {
                destination.delete()
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    try { if (progressDialog.isShowing) progressDialog.dismiss() } catch (_: Exception) {}
                    AlertDialog.Builder(this@SettingsActivity)
                        .setTitle("Invalid Update Package")
                        .setMessage("Could not parse the downloaded APK file. The archive may be corrupt or invalid.")
                        .setPositiveButton("OK", null)
                        .show()
                }
                return@thread
            }

            if (archiveInfo.packageName != packageName) {
                destination.delete()
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    try { if (progressDialog.isShowing) progressDialog.dismiss() } catch (_: Exception) {}
                    AlertDialog.Builder(this@SettingsActivity)
                        .setTitle("Package Verification Failed")
                        .setMessage("Downloaded update package name ('${archiveInfo.packageName}') does not match expected application ('$packageName'). Installation aborted.")
                        .setPositiveButton("OK", null)
                        .show()
                }
                return@thread
            }

            val installedPkgInfo = try {
                packageManager.getPackageInfo(packageName, archiveFlags)
            } catch (e: Exception) {
                null
            }

            fun extractSignatures(pi: PackageInfo): List<ByteArray> {
                return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    val signingInfo = pi.signingInfo
                    if (signingInfo != null) {
                        if (signingInfo.hasMultipleSigners()) {
                            signingInfo.apkContentsSigners.map { it.toByteArray() }
                        } else {
                            signingInfo.signingCertificateHistory.map { it.toByteArray() }
                        }
                    } else emptyList()
                } else {
                    @Suppress("DEPRECATION")
                    pi.signatures?.map { it.toByteArray() } ?: emptyList()
                }
            }

            val archiveSigs = extractSignatures(archiveInfo)
            val installedSigs = if (installedPkgInfo != null) extractSignatures(installedPkgInfo) else emptyList()

            val signaturesMatch = installedSigs.isNotEmpty() && archiveSigs.isNotEmpty() && installedSigs.any { instSig ->
                archiveSigs.any { archSig -> instSig.contentEquals(archSig) }
            }

            if (!signaturesMatch) {
                destination.delete()
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    try { if (progressDialog.isShowing) progressDialog.dismiss() } catch (_: Exception) {}
                    AlertDialog.Builder(this@SettingsActivity)
                        .setTitle("Signature Mismatch")
                        .setMessage("Downloaded update is signed with an untrusted or mismatched certificate. To protect device security, installation was blocked.")
                        .setPositiveButton("OK", null)
                        .show()
                }
                return@thread
            }

            val incomingCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                archiveInfo.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                archiveInfo.versionCode.toLong()
            }

            val installedCode = if (installedPkgInfo != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    installedPkgInfo.longVersionCode
                } else {
                    @Suppress("DEPRECATION")
                    installedPkgInfo.versionCode.toLong()
                }
            } else 0L

            if (incomingCode <= installedCode) {
                destination.delete()
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    try { if (progressDialog.isShowing) progressDialog.dismiss() } catch (_: Exception) {}
                    AlertDialog.Builder(this@SettingsActivity)
                        .setTitle("Version Downgrade Blocked")
                        .setMessage("Downloaded update version (code $incomingCode) is not higher than the currently installed version (code $installedCode). Installation aborted.")
                        .setPositiveButton("OK", null)
                        .show()
                }
                return@thread
            }

            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                progressDialog.setTitle("⚡ Root Installing Update")
                progressDialog.setMessage("Invoking Universal Root Package Installer...")
            }

            val installResult = PackageInstallerManager.installPackage(
                context = this@SettingsActivity,
                uri = Uri.fromFile(destination),
                fileName = safeBaseName,
                forceReinstall = false,
                autoBackup = true
            ) { progressText, _ ->
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    progressDialog.setMessage(progressText)
                }
            }

            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                try { if (progressDialog.isShowing) progressDialog.dismiss() } catch (_: Exception) {}
                if (installResult.success) {
                    AlertDialog.Builder(this@SettingsActivity)
                        .setTitle("✅ Update Successful")
                        .setMessage("Phone Control has been updated to the latest build!\nRestarting app...")
                        .setPositiveButton("Restart Now") { _, _ ->
                            val restartIntent = packageManager.getLaunchIntentForPackage(packageName)
                            if (restartIntent != null) {
                                restartIntent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
                                startActivity(restartIntent)
                                Runtime.getRuntime().exit(0)
                            }
                        }
                        .setCancelable(false)
                        .show()
                } else {
                    AlertDialog.Builder(this@SettingsActivity)
                        .setTitle("❌ Update Installation Failed")
                        .setMessage("${installResult.message}\n\n${installResult.rawOutput}")
                        .setPositiveButton("OK", null)
                        .show()
                }
            }
        }
    }

    private fun syncToggleStates() {
        val prefs = getSharedPreferences("prefs", MODE_PRIVATE)
        for (holder in categoryHolders) {
            val isMasterOn = prefs.getBoolean(holder.category.masterKey, true)
            if (holder.swMaster.isChecked != isMasterOn) {
                holder.swMaster.isChecked = isMasterOn
            }
            if (holder.subItems.isNotEmpty()) {
                renderSubFeatures(holder, isMasterOn)
            }
            updateCategoryBadge(holder)
        }
    }


    private fun setupIndependentWirelessAdbCard() {
        val cardWirelessAdb = findViewById<MaterialCardView>(R.id.cardWirelessAdb) ?: return
        val sw = findViewById<SwitchMaterial>(R.id.switchWirelessAdbIndependent) ?: return
        val badge = findViewById<TextView>(R.id.tvWirelessAdbBadge) ?: return
        val tvCmd = findViewById<TextView>(R.id.tvWirelessAdbCmd) ?: return
        val layoutCmd = findViewById<LinearLayout>(R.id.layoutWirelessAdbCommand) ?: return
        val btnCopy = findViewById<MaterialButton>(R.id.btnCopyAdbCmd) ?: return
        val tvSubtitle = findViewById<TextView>(R.id.tvWirelessAdbSubtitle) ?: return
        val dividerAutoSleep = findViewById<View>(R.id.dividerWirelessAdbAutoSleep)
        val layoutAutoSleep = findViewById<LinearLayout>(R.id.layoutWirelessAdbAutoSleep)
        val switchAutoSleep = findViewById<SwitchMaterial>(R.id.switchWirelessAdbAutoSleep)
        val dividerPort = findViewById<View>(R.id.dividerWirelessAdbPort)
        val layoutPort = findViewById<LinearLayout>(R.id.layoutWirelessAdbPort)
        val tvPortValue = findViewById<TextView>(R.id.tvWirelessAdbPortValue)

        fun refreshUi(enabled: Boolean) {
            sw.setOnCheckedChangeListener(null)
            sw.isChecked = enabled

            val currentPort = WirelessAdbManager.getPort(this@SettingsActivity)
            val isSuspended = WirelessAdbManager.isSuspended(this@SettingsActivity)
            tvPortValue?.text = ":$currentPort"

            if (enabled) {
                dividerAutoSleep?.visibility = View.VISIBLE
                layoutAutoSleep?.visibility = View.VISIBLE
                dividerPort?.visibility = View.VISIBLE
                layoutPort?.visibility = View.VISIBLE
                switchAutoSleep?.setOnCheckedChangeListener(null)
                switchAutoSleep?.isChecked = WirelessAdbManager.isAutoSleepEnabled(this@SettingsActivity)

                if (isSuspended) {
                    badge.text = "STANDBY"
                    badge.setBackgroundResource(R.drawable.bg_badge_pill_off)
                    badge.setTextColor(Color.parseColor("#FFA000"))
                    cardWirelessAdb.strokeColor = Color.parseColor("#FFA000")
                    layoutCmd.visibility = View.GONE
                    tvSubtitle.text = "Port $currentPort suspended (Offline / Mobile Data). Auto-resumes on Wi-Fi, Hotspot, or USB Tethering."
                } else {
                    badge.text = "ONLINE : $currentPort"
                    badge.setBackgroundResource(R.drawable.bg_badge_pill)
                    badge.setTextColor(Color.parseColor("#00E676"))
                    cardWirelessAdb.strokeColor = Color.parseColor("#00E5FF")
                    layoutCmd.visibility = View.VISIBLE
                    tvSubtitle.text = "Active on Port $currentPort. Auto-starts on boot."
                }
            } else {
                dividerAutoSleep?.visibility = View.GONE
                layoutAutoSleep?.visibility = View.GONE
                dividerPort?.visibility = View.GONE
                layoutPort?.visibility = View.GONE
                badge.text = "OFFLINE"
                badge.setBackgroundResource(R.drawable.bg_badge_pill_off)
                badge.setTextColor(Color.parseColor("#888888"))
                cardWirelessAdb.strokeColor = Color.parseColor("#333333")
                layoutCmd.visibility = View.GONE
                tvSubtitle.text = "Direct Wi-Fi & Hotspot debugging (Port $currentPort). Auto-starts on boot."
            }

            thread {
                val ip = WirelessAdbManager.getDeviceIpAddress()
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    val cmd = WirelessAdbManager.getConnectCommand(this@SettingsActivity)
                    tvCmd.text = cmd
                    if (enabled && !isSuspended) {
                        tvSubtitle.text = "Active on IP $ip (Port $currentPort). Auto-starts on boot."
                    }
                }
            }

            sw.setOnCheckedChangeListener { _, isChecked ->
                thread {
                    val newCmd = if (isChecked) {
                        if (WirelessAdbManager.isAutoSleepEnabled(this@SettingsActivity) && !WirelessAdbManager.isLocalNetworkActive(this@SettingsActivity)) {
                            WirelessAdbManager.suspendPort(this@SettingsActivity)
                            getSharedPreferences("prefs", MODE_PRIVATE).edit().putBoolean("wireless_adb_enabled", true).apply()
                            ""
                        } else {
                            WirelessAdbManager.enable(this@SettingsActivity)
                        }
                    } else {
                        WirelessAdbManager.disable(this@SettingsActivity)
                        ""
                    }
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        refreshUi(isChecked)
                        if (isChecked && newCmd.isNotBlank()) {
                            val clipboard = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                            val clip = android.content.ClipData.newPlainText("ADB Connect", newCmd)
                            clipboard.setPrimaryClip(clip)
                            val port = WirelessAdbManager.getPort(this@SettingsActivity)
                            Toast.makeText(this@SettingsActivity, "⚡ Wireless ADB Active (Port $port)!\nCopied: $newCmd", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }

            switchAutoSleep?.setOnCheckedChangeListener { _, isAutoSleepChecked ->
                WirelessAdbManager.setAutoSleepEnabled(this@SettingsActivity, isAutoSleepChecked)
                thread {
                    val isNetActive = WirelessAdbManager.isLocalNetworkActive(this@SettingsActivity)
                    if (isAutoSleepChecked) {
                        if (!isNetActive) {
                            WirelessAdbManager.suspendPort(this@SettingsActivity)
                        } else if (WirelessAdbManager.isSuspended(this@SettingsActivity)) {
                            WirelessAdbManager.reopenPort(this@SettingsActivity)
                        }
                    } else {
                        if (WirelessAdbManager.isSuspended(this@SettingsActivity)) {
                            WirelessAdbManager.reopenPort(this@SettingsActivity)
                        }
                    }
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        refreshUi(WirelessAdbManager.isEnabled(this@SettingsActivity))
                        val port = WirelessAdbManager.getPort(this@SettingsActivity)
                        val msg = if (isAutoSleepChecked) {
                            "💤 Smart Port Auto-Sleep: Enabled (Active on Wi-Fi/Hotspot/USB Tethering, suspends on Mobile Data)"
                        } else {
                            "⚡ Smart Port Auto-Sleep: Disabled (Port $port stays always active)"
                        }
                        Toast.makeText(this@SettingsActivity, msg, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        layoutPort?.setOnClickListener {
            val currentPort = WirelessAdbManager.getPort(this@SettingsActivity)
            val container = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(50, 24, 50, 10)
            }
            val input = android.widget.EditText(this).apply {
                inputType = android.text.InputType.TYPE_CLASS_NUMBER
                setText(currentPort.toString())
                setSelection(text.length)
                setTextColor(Color.WHITE)
                setHintTextColor(Color.GRAY)
                hint = "1024 - 65535"
            }
            container.addView(input)

            AlertDialog.Builder(this)
                .setTitle("⚙️ Custom ADB Port")
                .setMessage("Configure TCP/IP port for Wireless ADB (1024 - 65535).\nDefault is 5555.")
                .setView(container)
                .setPositiveButton("Save") { _, _ ->
                    val raw = input.text.toString().trim()
                    val portNum = raw.toIntOrNull()
                    if (portNum != null && portNum in 1024..65535) {
                        thread {
                            WirelessAdbManager.setPort(this@SettingsActivity, portNum)
                            runOnUiThread {
                                if (isFinishing || isDestroyed) return@runOnUiThread
                                refreshUi(WirelessAdbManager.isEnabled(this@SettingsActivity))
                                Toast.makeText(this@SettingsActivity, "⚡ Wireless ADB Port set to $portNum", Toast.LENGTH_SHORT).show()
                            }
                        }
                    } else {
                        Toast.makeText(this@SettingsActivity, "⚠️ Invalid Port! Enter a number between 1024 and 65535.", Toast.LENGTH_LONG).show()
                    }
                }
                .setNeutralButton("Reset (5555)") { _, _ ->
                    thread {
                        WirelessAdbManager.setPort(this@SettingsActivity, WirelessAdbManager.DEFAULT_ADB_PORT)
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            refreshUi(WirelessAdbManager.isEnabled(this@SettingsActivity))
                            Toast.makeText(this@SettingsActivity, "⚡ Reset to default port 5555", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        refreshWirelessAdbUiCallback = { enabled -> refreshUi(enabled) }
        val isEnabled = WirelessAdbManager.isEnabled(this)
        refreshUi(isEnabled)

        btnCopy.setOnClickListener {
            val cmd = tvCmd.text.toString()
            val clipboard = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            val clip = android.content.ClipData.newPlainText("ADB Connect", cmd)
            clipboard.setPrimaryClip(clip)
            Toast.makeText(this, "Copied: $cmd", Toast.LENGTH_SHORT).show()
        }

        if (intent.getStringExtra("target_section") == "wireless_adb") {
            cardWirelessAdb.post {
                cardWirelessAdb.parent?.requestChildFocus(cardWirelessAdb, cardWirelessAdb)
            }
        }
    }

    private fun loadDiagnosticsAsync() {
        thread {
            val rootRes = ShellUtils.runAsRoot("id")
            val selinuxRes = ShellUtils.runAsRoot("getenforce")
            val isRootGranted = rootRes.exitCode == 0

            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                tvDiagRoot.text = if (isRootGranted) "Root: Granted (Active)" else "Root: Denied"
                tvDiagRoot.setTextColor(if (isRootGranted) Color.parseColor("#00E676") else Color.RED)
                
                val selinuxMode = selinuxRes.output.trim().ifBlank { "Enforcing" }
                tvDiagSelinux.text = "SELinux: $selinuxMode"
                tvDiagKernel.text = "Kernel: MTK Dimensity (EAS+BBR)"
                tvDiagEventEngine.text = "0ms Events: Active"
            }
        }
    }

    private fun applyPreset(preset: String) {
        val prefs = getSharedPreferences("prefs", MODE_PRIVATE)
        val editor = prefs.edit()

        when (preset) {            "Gaming" -> {
                editor.putBoolean("master_gaming_hub_enabled", true)
                editor.putBoolean("game_turbo_enabled", true)
                editor.putBoolean("per_app_enabled", true)
                editor.putBoolean("master_performance_hub_enabled", true)
                editor.putBoolean("ram_manager_enabled", true)
                editor.putBoolean("adaptive_thermal_enabled", true)
                editor.putBoolean("master_security_hub_enabled", true)
                editor.putBoolean("network_priority_enabled", true)
                editor.putBoolean("update_shield_enabled", true)
            }
            "Battery" -> {
                editor.putBoolean("master_battery_hub_enabled", true)
                editor.putBoolean("force_doze_enabled", true)
                editor.putBoolean("standby_guard_enabled", true)
                editor.putBoolean("battery_lab_enabled", true)
                editor.putBoolean("super_doze_enabled", true)
                editor.putBoolean("smart_switch_enabled", true)
                editor.putBoolean("sensor_firewall_enabled", true)
                editor.putBoolean("master_performance_hub_enabled", true)
                editor.putBoolean("adaptive_thermal_enabled", true)
                editor.putBoolean("update_shield_enabled", true)
            }
            "Balance" -> {
                editor.putBoolean("master_battery_hub_enabled", true)
                editor.putBoolean("force_doze_enabled", true)
                editor.putBoolean("standby_guard_enabled", true)
                editor.putBoolean("battery_lab_enabled", true)
                editor.putBoolean("super_doze_enabled", true)
                editor.putBoolean("master_performance_hub_enabled", true)
                editor.putBoolean("ram_manager_enabled", true)
                editor.putBoolean("storage_boost_enabled", true)
                editor.putBoolean("adaptive_thermal_enabled", true)
                editor.putBoolean("master_gaming_hub_enabled", true)
                editor.putBoolean("game_turbo_enabled", true)
                editor.putBoolean("master_security_hub_enabled", true)
                editor.putBoolean("network_priority_enabled", true)
                editor.putBoolean("master_tools_hub_enabled", true)
                editor.putBoolean("freezer_enabled", true)
                editor.putBoolean("bloatware_enabled", true)
                editor.putBoolean("app_extractor_enabled", true)
                editor.putBoolean("adb_enabled", true)
                editor.putBoolean("update_shield_enabled", true)
            }
        }
        editor.apply()
        Toast.makeText(this, "Preset applied: $preset", Toast.LENGTH_SHORT).show()
        refreshToggles()
    }

    private fun shareConfiguration() {
        thread {
            val json = BackupManager.generateBackupJson(this)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (json != null) {
                    val sendIntent = Intent().apply {
                        action = Intent.ACTION_SEND
                        putExtra(Intent.EXTRA_TEXT, json)
                        type = "text/plain"
                    }
                    startActivity(Intent.createChooser(sendIntent, "Share Phone Control Config"))
                } else {
                    Toast.makeText(this, "Failed to generate config JSON", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun showImportDialog() {
        val input = EditText(this).apply {
            hint = "Paste JSON Configuration here..."
            isSingleLine = false
            setLines(6)
        }

        AlertDialog.Builder(this)
            .setTitle("Import Configuration")
            .setView(input)
            .setPositiveButton("Apply") { _, _ ->
                val json = input.text.toString().trim()
                if (json.isNotEmpty()) {
                    kotlin.concurrent.thread {
                        val success = BackupManager.restoreFromJson(this@SettingsActivity, json)
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            if (success) {
                                Toast.makeText(this@SettingsActivity, "Config Imported Successfully!", Toast.LENGTH_SHORT).show()
                                refreshToggles()
                            } else {
                                Toast.makeText(this@SettingsActivity, "Invalid or Corrupted JSON Configuration!", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun refreshToggles() {
        layoutToggleContainer.removeAllViews()

        val masterCategories = listOf(
            MasterCategory(
                title = "Battery & Power Hub",
                masterKey = "master_battery_hub_enabled",
                accentColor = "#00E676",
                iconRes = R.drawable.ic_hub_battery,
                description = "Force Doze, Super Doze, Bypass Charging & Sensor Shield",
                subFeatures = listOf(
                    SubFeature("Force Doze Mode [OS Level]", "force_doze_enabled", "Instant 0s Doze on screen off, skips Android 60m motion wait.", false, R.drawable.ic_sub_doze),
                    SubFeature("App Standby Buckets [App Level]", "standby_guard_enabled", "Puts background apps into Restricted bucket while protecting Key Mapper.", false, R.drawable.ic_sub_standby),
                    SubFeature("Super Doze Deep Sleep [Kernel]", "super_doze_enabled", "Kernel-level deep sleep engine to minimize overnight standby battery drop to near 0%.", false, R.drawable.ic_sub_super_doze),
                    SubFeature("Charging Protection & Bypass", "battery_lab_enabled", "Direct hardware bypass charging, 80% charge limiter, and USB fast charge.", false, R.drawable.ic_sub_battery_lab),
                    SubFeature("Hardware Sensor Firewall", "sensor_firewall_enabled", "Blocks gyroscope, magnetometer, and motion sensors when screen is off.", false, R.drawable.ic_sub_sensor)
                )
            ),
            MasterCategory(
                title = "Performance & Display Hub",
                masterKey = "master_performance_hub_enabled",
                accentColor = "#00E5FF",
                iconRes = R.drawable.ic_hub_performance,
                description = "ZRAM manager, UFS storage boost & Thermals",
                subFeatures = listOf(
                    SubFeature("Memory & ZRAM Manager", "ram_manager_enabled", "High-speed compressed physical RAM allocation and LMK tuning for fluid multitasking.", false, R.drawable.ic_sub_ram),
                    SubFeature("UFS Storage Boost", "storage_boost_enabled", "Automated weekly FSTRIM maintenance and mq-deadline I/O scheduler tuning.", false, R.drawable.ic_sub_storage),
                    SubFeature("Adaptive Thermal Engine", "adaptive_thermal_enabled", "Monitors battery and CPU temperatures to prevent hardware overheating.", false, R.drawable.ic_sub_thermal),
                    SubFeature("Deep System Optimization", "optimization_enabled", "Suppresses background logd overhead and cleans caches for peak responsiveness.", false, R.drawable.ic_sub_optimization)
                )
            ),
            MasterCategory(
                title = "Gaming & App Turbo Hub",
                masterKey = "master_gaming_hub_enabled",
                accentColor = "#FFD600",
                iconRes = R.drawable.ic_hub_gaming,
                description = "Game Turbo suite & Per-app custom refresh/touch rates",
                subFeatures = listOf(
                    SubFeature("Game Turbo Suite", "game_turbo_enabled", "High-priority CPU/GPU scheduling and network packet prioritization during games.", false, R.drawable.ic_sub_game_turbo),
                    SubFeature("Per-App Profiles", "per_app_enabled", "Set custom refresh rates, touch sampling rates, and CPU power modes per application.", false, R.drawable.ic_sub_per_app)
                )
            ),
            MasterCategory(
                title = "Security & Network Hub",
                masterKey = "master_security_hub_enabled",
                accentColor = "#00C853",
                iconRes = R.drawable.ic_hub_security,
                description = "TCP BBR latency booster, Data Firewall & 5G Tower Lock",
                subFeatures = listOf(
                    SubFeature("Dynamic Privacy Guard", "dynamic_privacy_enabled", "Auto-revokes Camera, Mic, GPS & Clipboard when apps exit foreground.", false, R.drawable.ic_sub_privacy),
                    SubFeature("Network Booster (TCP BBR)", "network_priority_enabled", "Enables TCP BBR congestion control and prioritizes low-latency traffic.", false, R.drawable.ic_sub_network),
                    SubFeature("Per-App Data Firewall", "firewall_enabled", "Restricts background network access for selected applications.", false, R.drawable.ic_sub_firewall),
                    SubFeature("Home 5G Tower Lock", DaemonManager.PREF_TOWER_LOCK_ENABLED, "Locks modem to specific carrier frequency bands to stabilize 5G reception indoors.", false, R.drawable.ic_sub_tower)
                )
            ),
            MasterCategory(
                title = "System Tools Hub",
                masterKey = "master_tools_hub_enabled",
                accentColor = "#FF5252",
                iconRes = R.drawable.ic_hub_tools,
                description = "Package Installer, App Freezer, Update Shield & Extractor",
                subFeatures = listOf(
                    SubFeature("Universal Package Installer", "default_installer_enabled", "Intercept .apk & .apks with pre-install tracker scan, split APK support & silent root install.", false, R.drawable.ic_sub_installer),
                    SubFeature("Play Store Update Shield", "update_shield_enabled", "Detach apps from Play Store to block background auto-updates and 'Update All' sweeps.", true, R.drawable.ic_sub_shield),
                    SubFeature("App Freezer & Hibernation", "freezer_enabled", "Freeze unused applications with a single tap to reclaim 100% background RAM.", false, R.drawable.ic_sub_freezer),
                    SubFeature("Bloatware Remover", "bloatware_enabled", "Force-disable carrier-preinstalled bloatware and unnecessary background telemetry.", false, R.drawable.ic_sub_bloatware),
                    SubFeature("Installed App Extractor", "app_extractor_enabled", "Extract single APKs or split app bundles (.apks) to storage/share with 1-tap.", true, R.drawable.ic_sub_extractor),
                    SubFeature("App & Data Vault", "vault_enabled", "⚠️ [BETA] Local offline compressed backup and restore utility for apps.", false, R.drawable.ic_sub_vault),
                    SubFeature("Root Shell Terminal", "adb_enabled", "Directly execute and test root Linux commands inside a secured terminal.", false, R.drawable.ic_sub_terminal)
                )
            )
        )

        val prefs = getSharedPreferences("prefs", MODE_PRIVATE)
        if (!hasInitializedExpansion) {
            // By default, all categories stay collapsed as requested
            expandedCategoryKeys.clear()
            hasInitializedExpansion = true
        }

        categoryHolders.clear()
        for (category in masterCategories) {
            addCategoryCardView(category)
        }

        updateExpandAllButtonText()
        if (::etSearchFeatures.isInitialized && etSearchFeatures.text.isNotBlank()) {
            filterFeatures(etSearchFeatures.text.toString())
        }
    }

    private fun addCategoryCardView(category: MasterCategory) {
        val prefs = getSharedPreferences("prefs", MODE_PRIVATE)
        val cardView = layoutInflater.inflate(R.layout.item_setting_category_card, layoutToggleContainer, false) as MaterialCardView

        val ivCategoryIcon = cardView.findViewById<ImageView>(R.id.ivCategoryIcon)
        val tvTitle = cardView.findViewById<TextView>(R.id.tvCategoryTitle)
        val tvSubtitle = cardView.findViewById<TextView>(R.id.tvCategorySubtitle)
        val tvBadge = cardView.findViewById<TextView>(R.id.tvCategoryBadge)
        val swMaster = cardView.findViewById<SwitchMaterial>(R.id.switchCategoryMaster)
        val ivChevron = cardView.findViewById<ImageView>(R.id.ivCategoryChevron)
        val divider = cardView.findViewById<View>(R.id.categoryDivider)
        val containerSub = cardView.findViewById<LinearLayout>(R.id.layoutSubFeaturesContainer)
        val layoutHeader = cardView.findViewById<LinearLayout>(R.id.layoutCategoryHeader)

        val accentColorInt = Color.parseColor(category.accentColor)
        ivCategoryIcon.setImageResource(category.iconRes)
        ivCategoryIcon.setColorFilter(accentColorInt)
        cardView.strokeColor = accentColorInt

        tvTitle.text = category.title
        tvTitle.setTextColor(accentColorInt)
        tvSubtitle.text = category.description

        val isMasterOn = prefs.getBoolean(category.masterKey, true)
        val isExpanded = expandedCategoryKeys.contains(category.masterKey)

        swMaster.setOnCheckedChangeListener(null)
        swMaster.isChecked = isMasterOn

        containerSub.visibility = if (isExpanded) View.VISIBLE else View.GONE
        divider.visibility = if (isExpanded) View.VISIBLE else View.GONE
        ivChevron.rotation = if (isExpanded) 180f else 0f

        val holder = CategoryViewHolder(
            category = category,
            cardView = cardView,
            containerSub = containerSub,
            divider = divider,
            ivChevron = ivChevron,
            tvSubtitle = tvSubtitle,
            tvBadge = tvBadge,
            swMaster = swMaster
        )
        categoryHolders.add(holder)

        // Dropdown Accordion Expand / Collapse Header Click
        layoutHeader.setOnClickListener {
            val willBeExpanded = containerSub.visibility != View.VISIBLE
            if (willBeExpanded) {
                if (holder.subItems.isEmpty()) {
                    renderSubFeatures(holder, holder.swMaster.isChecked)
                }
                containerSub.visibility = View.VISIBLE
                divider.visibility = View.VISIBLE
                ivChevron.animate().rotation(180f).setDuration(220).start()
                expandedCategoryKeys.add(category.masterKey)
            } else {
                containerSub.visibility = View.GONE
                divider.visibility = View.GONE
                ivChevron.animate().rotation(0f).setDuration(220).start()
                expandedCategoryKeys.remove(category.masterKey)
            }
            updateExpandAllButtonText()
        }

        // Prevent switch clicks from toggling expand/collapse
        swMaster.setOnClickListener { /* consumed */ }

        // Master Switch Listener
        swMaster.setOnCheckedChangeListener { _, isChecked ->
            val editor = prefs.edit()
            editor.putBoolean(category.masterKey, isChecked)

            if (!isChecked) {
                // When Group Switch is turned OFF:
                // 1. Turn OFF all sub-features in this group
                // 2. Revert all hardware/system tweaks applied by this group
                for (sub in category.subFeatures) {
                    editor.putBoolean(sub.prefKey, false)
                    revertSpecificFeature(sub.prefKey)
                }
            } else {
                // When turned ON, auto-expand dropdown if currently collapsed
                if (containerSub.visibility != View.VISIBLE) {
                    if (holder.subItems.isEmpty()) {
                        renderSubFeatures(holder, true)
                    }
                    containerSub.visibility = View.VISIBLE
                    divider.visibility = View.VISIBLE
                    ivChevron.animate().rotation(180f).setDuration(220).start()
                    expandedCategoryKeys.add(category.masterKey)
                    updateExpandAllButtonText()
                }
            }

            editor.apply()
            // Refresh sub-views inside container
            if (holder.subItems.isNotEmpty() || isChecked) {
                renderSubFeatures(holder, isChecked)
            }
            updateCategoryBadge(holder)
        }

        if (isExpanded) {
            renderSubFeatures(holder, isMasterOn)
        }
        updateCategoryBadge(holder)
        layoutToggleContainer.addView(cardView)
    }

    private fun renderSubFeatures(holder: CategoryViewHolder, isCategoryEnabled: Boolean) {
        val container = holder.containerSub
        val category = holder.category
        container.removeAllViews()
        val prefs = getSharedPreferences("prefs", MODE_PRIVATE)
        val accentColorInt = Color.parseColor(category.accentColor)
        val items = mutableListOf<SubFeatureViewItem>()

        for (sub in category.subFeatures) {
            val subView = layoutInflater.inflate(R.layout.item_setting_toggle, container, false)
            val ivToggleIcon = subView.findViewById<ImageView>(R.id.ivToggleIcon)
            val tvSubTitle = subView.findViewById<TextView>(R.id.tvToggleTitle)
            val tvSubSummary = subView.findViewById<TextView>(R.id.tvToggleSummary)
            val swSub = subView.findViewById<SwitchMaterial>(R.id.switchFeature)

            ivToggleIcon.setImageResource(sub.iconRes)
            ivToggleIcon.setColorFilter(accentColorInt)

            tvSubTitle.text = sub.title
            tvSubSummary.text = sub.summary

            if (sub.summary.contains("BETA")) {
                tvSubSummary.setTextColor(Color.parseColor("#FFAB40"))
            }

            val isSubOn = prefs.getBoolean(sub.prefKey, sub.defaultEnabled)

            swSub.setOnCheckedChangeListener(null)
            swSub.isChecked = isSubOn
            swSub.isEnabled = isCategoryEnabled

            subView.alpha = if (isCategoryEnabled) 1.0f else 0.45f

            subView.setOnClickListener {
                if (isCategoryEnabled) {
                    when (sub.prefKey) {
                        "dynamic_privacy_enabled" -> {
                            startActivity(Intent(this@SettingsActivity, DynamicPrivacyActivity::class.java))
                        }
                        else -> {
                            swSub.isChecked = !swSub.isChecked
                        }
                    }
                }
            }

            subView.setOnLongClickListener {
                when (sub.prefKey) {
                    "dynamic_privacy_enabled" -> {
                        startActivity(Intent(this@SettingsActivity, DynamicPrivacyActivity::class.java))
                        true
                    }
                    "update_shield_enabled" -> {
                        startActivity(Intent(this@SettingsActivity, UpdateShieldActivity::class.java))
                        true
                    }
                    "freezer_enabled" -> {
                        startActivity(Intent(this@SettingsActivity, AppFreezerListActivity::class.java))
                        true
                    }
                    "bloatware_enabled" -> {
                        startActivity(Intent(this@SettingsActivity, BloatwareActivity::class.java))
                        true
                    }
                    "app_extractor_enabled" -> {
                        startActivity(Intent(this@SettingsActivity, AppExtractorActivity::class.java))
                        true
                    }
                    "adb_enabled" -> {
                        startActivity(Intent(this@SettingsActivity, AdbShellActivity::class.java))
                        true
                    }
                    else -> false
                }
            }

            swSub.setOnCheckedChangeListener { _, isChecked ->
                prefs.edit().putBoolean(sub.prefKey, isChecked).apply()
                if (sub.prefKey == "default_installer_enabled") {
                    PackageInstallerManager.setDefaultInstallerEnabled(this@SettingsActivity, isChecked)
                    if (isChecked) {
                        Toast.makeText(
                            this@SettingsActivity,
                            "Universal Package Installer enabled! Tap any APK to install.",
                            Toast.LENGTH_LONG
                        ).show()
                    } else {
                        Toast.makeText(
                            this@SettingsActivity,
                            "Universal Package Installer disabled. Default system installer restored.",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                } else if (sub.prefKey == "dynamic_privacy_enabled") {
                    DynamicPrivacyManager.setMasterEnabled(this@SettingsActivity, isChecked)
                    val msg = if (isChecked) "🛡️ Dynamic Privacy Guard active" else "Dynamic Privacy Guard paused"
                    Toast.makeText(this@SettingsActivity, msg, Toast.LENGTH_SHORT).show()
                } else if (sub.prefKey == "update_shield_enabled") {
                    UpdateShieldManager.setMasterEnabled(this@SettingsActivity, isChecked)
                    val msg = if (isChecked) "🛡️ Play Store Update Shield active" else "Play Store Update Shield paused"
                    Toast.makeText(this@SettingsActivity, msg, Toast.LENGTH_SHORT).show()
                } else if (!isChecked) {
                    revertSpecificFeature(sub.prefKey)
                }
                updateCategoryBadge(holder)
            }

            container.addView(subView)
            items.add(SubFeatureViewItem(sub, subView, swSub))
        }
        holder.subItems = items
    }

    private fun updateCategoryBadge(holder: CategoryViewHolder) {
        val prefs = getSharedPreferences("prefs", MODE_PRIVATE)
        val isMasterOn = prefs.getBoolean(holder.category.masterKey, true)
        val onCount = if (isMasterOn) {
            holder.category.subFeatures.count { prefs.getBoolean(it.prefKey, it.defaultEnabled) }
        } else {
            0
        }
        val total = holder.category.subFeatures.size
        holder.tvBadge.text = "$onCount/$total"
        if (onCount > 0) {
            holder.tvBadge.setBackgroundResource(R.drawable.bg_badge_pill)
            holder.tvBadge.setTextColor(Color.parseColor("#00E676"))
        } else {
            holder.tvBadge.setBackgroundResource(R.drawable.bg_badge_pill_off)
            holder.tvBadge.setTextColor(Color.parseColor("#888888"))
        }
    }

    private fun updateExpandAllButtonText() {
        if (!::btnToggleExpandAll.isInitialized) return
        val allExpanded = categoryHolders.isNotEmpty() && expandedCategoryKeys.size == categoryHolders.size
        btnToggleExpandAll.text = if (allExpanded) "Collapse All" else "Expand All"
    }

    private fun filterFeatures(query: String) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) {
            for (holder in categoryHolders) {
                holder.cardView.visibility = View.VISIBLE
                val isExpanded = expandedCategoryKeys.contains(holder.category.masterKey)
                holder.containerSub.visibility = if (isExpanded) View.VISIBLE else View.GONE
                holder.divider.visibility = if (isExpanded) View.VISIBLE else View.GONE
                holder.ivChevron.rotation = if (isExpanded) 180f else 0f
                for (item in holder.subItems) {
                    item.view.visibility = View.VISIBLE
                }
            }
            updateExpandAllButtonText()
            return
        }

        for (holder in categoryHolders) {
            if (holder.subItems.isEmpty()) {
                renderSubFeatures(holder, holder.swMaster.isChecked)
            }
            val titleMatches = holder.category.title.lowercase().contains(q)
            val descMatches = holder.category.description.lowercase().contains(q)
            var anySubMatches = false

            for (item in holder.subItems) {
                val subMatches = item.sub.title.lowercase().contains(q) || item.sub.summary.lowercase().contains(q)
                if (subMatches || titleMatches) {
                    item.view.visibility = View.VISIBLE
                    anySubMatches = true
                } else {
                    item.view.visibility = View.GONE
                }
            }

            // If category feature description matches (e.g. "shield", "thermals") and no specific sub-items matched, show all items in this hub
            if (descMatches && !anySubMatches) {
                for (item in holder.subItems) {
                    item.view.visibility = View.VISIBLE
                }
                anySubMatches = true
            }

            if (titleMatches || descMatches || anySubMatches) {
                holder.cardView.visibility = View.VISIBLE
                holder.containerSub.visibility = View.VISIBLE
                holder.divider.visibility = View.VISIBLE
                holder.ivChevron.rotation = 180f
            } else {
                holder.cardView.visibility = View.GONE
            }
        }
    }

    private fun revertSpecificFeature(prefKey: String) {
        thread {
            when (prefKey) {
                "force_doze_enabled" -> {
                    BatteryManager.setForceDoze(false)
                }
                "standby_guard_enabled" -> {
                    ShellUtils.runAsRoot("for pkg in \$(pm list packages -3 | cut -d ':' -f2); do am set-standby-bucket \$pkg active 2>/dev/null; done")
                }
                "super_doze_enabled" -> {
                    BatteryManager.setForceDoze(false)
                }
                "battery_lab_enabled" -> {
                    BatteryManager.setBypassEnabled(false)
                    BatteryManager.setChargingEnabled(true)
                    BatteryManager.setUsbFastCharge(false)
                    BatteryManager.setChargingLimit(this, 100)
                }
                "smart_switch_enabled" -> {
                    getSharedPreferences("prefs", MODE_PRIVATE).edit().putBoolean("smart_switch_enabled", false).apply()
                }
                "sensor_firewall_enabled" -> {
                    BatteryManager.setPrivacySensorsShield(this, false)
                    BatteryManager.setKillSensorsScreenOff(this, false)
                }
                "ram_manager_enabled" -> {
                    TweakManager.applyRamSettings("rbZram4G", "rbProfileBalance")
                }
                "storage_boost_enabled" -> {
                    StorageManager.applyStorageBoost(false)
                }
                "adaptive_thermal_enabled" -> {
                    getSharedPreferences("prefs", MODE_PRIVATE).edit().putInt("active_cpu_cap", 100).apply()
                    TweakManager.limitCpuFrequency(100)
                    ThermalManager.setThrottlingEnabled(true)
                }
                "optimization_enabled" -> {
                    getSharedPreferences("prefs", MODE_PRIVATE).edit().putBoolean("silent_system_enabled", false).apply()
                    TweakManager.setSilentSystem(false)
                    TweakManager.setRefreshRate("Default")
                }
                "game_turbo_enabled" -> {
                    getSharedPreferences("game_turbo_prefs", MODE_PRIVATE).edit().putBoolean("game_turbo_enabled", false).apply()
                    GameTurboManager.applyTouchSampling(this, false)
                }
                "per_app_enabled" -> {
                    getSharedPreferences("per_app_prefs", MODE_PRIVATE).edit().clear().apply()
                }
                "network_priority_enabled" -> {
                    ShellUtils.runAsRoot("iptables -t mangle -F OUTPUT 2>/dev/null")
                    ShellUtils.fastCmd("sysctl -w net.ipv4.tcp_congestion_control=cubic 2>/dev/null")
                    ShellUtils.fastCmd("sysctl -w net.ipv4.tcp_fastopen=0 2>/dev/null")
                    ShellUtils.fastCmd("setprop net.dns1 \"\" 2>/dev/null")
                    ShellUtils.fastCmd("setprop net.dns2 \"\" 2>/dev/null")
                }
                "firewall_enabled" -> {
                    val fwPrefs = getSharedPreferences(FirewallManager.PREFS_NAME, MODE_PRIVATE)
                    val uidsToClear = mutableSetOf<Int>()
                    for (key in FirewallManager.getBlockedPackages(this)) {
                        val (pkg, userId) = if (key.contains(":")) {
                            val parts = key.split(":")
                            Pair(parts[0], parts.getOrNull(1)?.toIntOrNull() ?: 0)
                        } else {
                            Pair(key, 0)
                        }
                        val uid = fwPrefs.getInt("uid_$key", if (userId == 0) fwPrefs.getInt("uid_$pkg", -1) else -1)
                        if (uid > 0) uidsToClear.add(uid)
                    }
                    for ((k, v) in fwPrefs.all) {
                        if (k.startsWith("uid_") && v is Int && v > 0) {
                            uidsToClear.add(v)
                        }
                    }
                    for (uid in uidsToClear) {
                        TweakManager.setFirewallRule(uid, blockWifi = false, blockData = false)
                        TweakManager.setAppBandwidthLimit(uid, 0)
                    }
                    fwPrefs.edit().clear().apply()
                }
                DaemonManager.PREF_TOWER_LOCK_ENABLED -> {
                    ShellUtils.runAsRoot("echo -e \"AT+ECELL=0\\r\\n\" > /dev/radio/pttycmd1 2>/dev/null")
                    ShellUtils.runAsRoot("echo -e \"AT+E5GSWITCH=0\\r\\n\" > /dev/radio/pttycmd1 2>/dev/null")
                    getSharedPreferences("tower_prefs", MODE_PRIVATE).edit().clear().apply()
                }
                "freezer_enabled" -> {
                    val freezerPrefs = getSharedPreferences("freezer_prefs", MODE_PRIVATE)
                    freezerPrefs.edit().putBoolean("auto_freeze_enabled", false).apply()
                    val frozen = FreezerManager.getFrozenApps(this)
                    val specialFrozen = FreezerManager.getSpecialFreezeApps(this)
                    for (pkg in (frozen + specialFrozen)) {
                        FreezerManager.unfreezeApp(this, pkg)
                        if (pkg in specialFrozen) {
                            FreezerManager.setSpecialFreeze(this, pkg, false)
                        }
                    }
                }
                "app_extractor_enabled" -> {
                    // Feature state toggled off; card in System Tools hub dynamically hides
                }
                "default_installer_enabled" -> {
                    PackageInstallerManager.setDefaultInstallerEnabled(this@SettingsActivity, false)
                }
                "update_shield_enabled" -> {
                    UpdateShieldManager.setMasterEnabled(this, false)
                }
                "dynamic_privacy_enabled" -> {
                    DynamicPrivacyManager.setMasterEnabled(this, false)
                }
                "wireless_adb_enabled" -> {
                    WirelessAdbManager.disable(this)
                }
                "vault_enabled" -> {
                    getSharedPreferences("vault_prefs", MODE_PRIVATE).edit().clear().apply()
                }
            }
        }
    }

    private fun showKillSwitchDialog() {
        AlertDialog.Builder(this)
            .setTitle("Revert All Modifications")
            .setMessage("This will reset all hardware tweaks, screen settings, network rules, governors, and unfreeze all apps back to stock phone defaults. All feature toggles will also be switched OFF. Proceed?")
            .setPositiveButton("REVERT ALL") { _, _ ->
                val progress = ProgressDialog(this).apply {
                    setMessage("Reverting all tweaks & resetting system to factory stock defaults...")
                    setCancelable(false)
                    show()
                }
                thread { 
                    val failed = MasterManager.revertAll(this)
                    runOnUiThread { 
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        try { if (progress.isShowing) progress.dismiss() } catch (_: Exception) {}
                        val msg = if (failed.isEmpty()) {
                            "All modifications reverted & all toggles switched OFF!"
                        } else {
                            "Revert completed with warnings: ${failed.joinToString(", ")}"
                        }
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                        refreshToggles() 
                    } 
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showSafeUninstallDialog() {
        AlertDialog.Builder(this)
            .setTitle("SAFE UNINSTALL")
            .setMessage("Revert tweaks and unfreeze all apps before uninstalling?")
            .setPositiveButton("REVERT & UNINSTALL") { _, _ ->
                val progress = ProgressDialog(this).apply {
                    setMessage("Reverting all tweaks before uninstalling...")
                    setCancelable(false)
                    show()
                }
                thread {
                    MasterManager.revertAll(this)
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        try { if (progress.isShowing) progress.dismiss() } catch (_: Exception) {}
                        val uri = android.net.Uri.fromParts("package", packageName, null)
                        val uninstallIntent = Intent(Intent.ACTION_DELETE, uri)
                        startActivity(uninstallIntent)
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
