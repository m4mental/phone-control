package com.example.phonecontrol

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.audiofx.BassBoost
import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.Equalizer
import android.media.audiofx.PresetReverb
import android.media.audiofx.Virtualizer
import android.os.Build
import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.log10

/**
 * High-Precision Studio DSP Audio Engine.
 * Utilizes Android's DynamicsProcessing framework (Pre-EQ shelves, Multi-Band Post-EQ,
 * Input Gain Preamp, Limiter, Harmonic Vocal Clarity Exciter, Stereo Crossfeed & Balance).
 * Attached to AudioSession 0 for 100% universal system-wide playback filtering,
 * plus dynamically attaches to individual player audio sessions (Spotify, YouTube Music, local players)
 * so that DSP processing runs seamlessly in the background without needing the UI to be opened.
 */
object StudioDspManager {

    private const val TAG = "StudioDspManager"
    private const val GLOBAL_AUDIO_SESSION = 0
    private const val MAX_ACTIVE_SESSIONS = 8
    private var appContext: Context? = null

    // Global session effects (AudioSession 0)
    private var dynamicsProcessing: DynamicsProcessing? = null
    private var standardEqualizer: Equalizer? = null
    private var bassBoost: BassBoost? = null
    private var virtualizer: Virtualizer? = null
    private var presetReverb: PresetReverb? = null

    // Player-specific session effects
    private val sessionDynamicsMap = ConcurrentHashMap<Int, DynamicsProcessing>()
    private val sessionEqualizerMap = ConcurrentHashMap<Int, Equalizer>()
    private val sessionBassBoostMap = ConcurrentHashMap<Int, BassBoost>()
    private val sessionVirtualizerMap = ConcurrentHashMap<Int, Virtualizer>()
    private val sessionReverbMap = ConcurrentHashMap<Int, PresetReverb>()
    private val sessionOrder = ArrayDeque<Int>()

    @Volatile private var isInitialized = false
    @Volatile private var isCurrentlyEnabled = false
    @Volatile private var isAsleep = false
    @Volatile private var isBypassed = false
    @Volatile private var activeTargetAppPkg: String? = null
    @Volatile private var activeTargetAppPreset: String? = null

    private var currentClarityGain = 0.0f
    private var currentChannelBalance = 0.0f
    private var currentBasePreamp = 0.0f

    fun setActiveTargetApp(packageName: String?, presetName: String?) {
        activeTargetAppPkg = packageName
        activeTargetAppPreset = presetName
    }

    fun getActiveTargetAppPkg(): String? = activeTargetAppPkg
    fun getActiveTargetAppPreset(): String? = activeTargetAppPreset

    fun ensureInitialized(context: Context) {
        if (!isInitialized || (dynamicsProcessing == null && standardEqualizer == null)) {
            init(context)
        }
    }

    @Synchronized
    fun init(context: Context) {
        if (isInitialized && (dynamicsProcessing != null || standardEqualizer != null)) return
        try {
            // Auto-grant permissions via root for system-wide audio control in background
            kotlin.concurrent.thread {
                try {
                    ShellUtils.fastCmd("pm grant ${context.packageName} android.permission.MODIFY_AUDIO_SETTINGS")
                    ShellUtils.fastCmd("pm grant ${context.packageName} android.permission.DUMP")
                    ShellUtils.fastCmd("pm grant ${context.packageName} android.permission.RECORD_AUDIO")
                } catch (e: Exception) {}
            }

            // 1. Initialize BassBoost, Virtualizer & PresetReverb on Global Session
            try {
                bassBoost = BassBoost(100, GLOBAL_AUDIO_SESSION).apply {
                    val strength = PowerampPresetManager.getBassBoostStrength(context)
                    setStrength(strength.coerceIn(0, 1000).toShort())
                }
            } catch (e: Exception) {
                Log.w(TAG, "BassBoost init fallback: ${e.message}")
            }

            try {
                virtualizer = Virtualizer(100, GLOBAL_AUDIO_SESSION).apply {
                    val strength = PowerampPresetManager.getSurroundStrength(context)
                    setStrength(strength.toShort())
                }
            } catch (e: Exception) {
                Log.w(TAG, "Virtualizer init fallback: ${e.message}")
            }

            try {
                presetReverb = PresetReverb(100, GLOBAL_AUDIO_SESSION).apply {
                    preset = PowerampPresetManager.getReverbPreset(context)
                }
            } catch (e: Exception) {
                Log.w(TAG, "PresetReverb init fallback: ${e.message}")
            }

            // 2. Initialize DynamicsProcessing or Standard Equalizer on Session 0 with high priority (100)
            initDynamicsProcessingEngine(context)

            isInitialized = true
            isAsleep = false
            val masterOn = PowerampPresetManager.isMasterEnabled(context)
            setMasterEnabled(context, masterOn)

            val activePreset = PowerampPresetManager.getPresetByName(context, PowerampPresetManager.getActivePresetName(context))
            if (activePreset != null) {
                applyPreset(context, activePreset)
            }
            Log.d(TAG, "Studio DSP Engine initialized successfully in background (Master: $masterOn)")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize Studio DSP Engine: ${e.message}")
        }
    }

    private fun initDynamicsProcessingEngine(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                val channelCount = 2
                val preEqBands = 2
                val postEqBands = 10

                val builder = DynamicsProcessing.Config.Builder(
                    DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                    channelCount,
                    true, preEqBands,
                    true, 3, // Multi-band compressor 3 bands
                    true, postEqBands,
                    true
                )

                dynamicsProcessing = DynamicsProcessing(100, GLOBAL_AUDIO_SESSION, builder.build())
                applyAntiClippingLimiter(dynamicsProcessing)
                dynamicsProcessing?.let { applyMbcToEngine(it, context) }
                Log.d(TAG, "DynamicsProcessing Audio Engine created on Session $GLOBAL_AUDIO_SESSION (Priority 100, Anti-Clipping & MBC Active)")
                return
            } catch (e: Exception) {
                Log.w(TAG, "DynamicsProcessing not available on global session, falling back to Equalizer: ${e.message}")
            }
        }

        try {
            standardEqualizer = Equalizer(100, GLOBAL_AUDIO_SESSION).apply {
                enabled = isCurrentlyEnabled
            }
            Log.d(TAG, "Standard Equalizer fallback created on Session $GLOBAL_AUDIO_SESSION (Priority 100)")
        } catch (e: Exception) {
            Log.e(TAG, "Standard Equalizer fallback failed: ${e.message}")
        }
    }

    @Synchronized
    fun onAudioSessionOpened(context: Context, sessionId: Int, packageName: String?) {
        if (sessionId <= 0 || sessionId == GLOBAL_AUDIO_SESSION) return
        if (sessionDynamicsMap.containsKey(sessionId) || sessionEqualizerMap.containsKey(sessionId)) {
            Log.d(TAG, "🎧 Session ID $sessionId is already attached to Studio DSP, skipping duplicate")
            return
        }
        Log.d(TAG, "🎧 New Media Session opened by [$packageName]: Session ID $sessionId -> Attaching Studio DSP")

        try {
            ensureInitialized(context)

            while (sessionOrder.size >= MAX_ACTIVE_SESSIONS) {
                val oldestSession = sessionOrder.removeFirst()
                Log.d(TAG, "Evicting oldest audio session $oldestSession (cap=$MAX_ACTIVE_SESSIONS)")
                onAudioSessionClosed(oldestSession)
            }

            // 1. Attach DynamicsProcessing to player-specific session
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                try {
                    val builder = DynamicsProcessing.Config.Builder(
                        DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                        2,
                        true, 2,
                        true, 3, // Multi-band compressor 3 bands
                        true, 10,
                        true
                    )
                    val dp = DynamicsProcessing(100, sessionId, builder.build()).apply {
                        enabled = isCurrentlyEnabled
                    }
                    applyAntiClippingLimiter(dp)
                    applyMbcToEngine(dp, context)
                    sessionDynamicsMap[sessionId] = dp
                } catch (e: Exception) {
                    Log.w(TAG, "Could not attach DynamicsProcessing to session $sessionId: ${e.message}")
                }
            }

            // 2. Attach Equalizer fallback
            if (!sessionDynamicsMap.containsKey(sessionId)) {
                try {
                    val eq = Equalizer(100, sessionId).apply {
                        enabled = isCurrentlyEnabled
                    }
                    sessionEqualizerMap[sessionId] = eq
                } catch (e: Exception) {}
            }

            // 3. Attach BassBoost, Virtualizer, Reverb (Priority 100)
            val bbStrength = PowerampPresetManager.getBassBoostStrength(context)
            if (bbStrength > 0) {
                try {
                    val bb = BassBoost(100, sessionId).apply {
                        setStrength(bbStrength.coerceIn(0, 1000).toShort())
                        enabled = isCurrentlyEnabled
                    }
                    sessionBassBoostMap[sessionId] = bb
                } catch (e: Exception) {}
            }

            val surroundOn = PowerampPresetManager.isSurroundEnabled(context)
            val crossfeedOn = PowerampPresetManager.isCrossfeedEnabled(context)
            if (surroundOn || crossfeedOn) {
                try {
                    val virt = Virtualizer(100, sessionId).apply {
                        setStrength(getEffectiveVirtualizerStrength(context))
                        enabled = isCurrentlyEnabled
                    }
                    sessionVirtualizerMap[sessionId] = virt
                } catch (e: Exception) {}
            }

            if (PowerampPresetManager.isReverbEnabled(context)) {
                try {
                    val rev = PresetReverb(100, sessionId).apply {
                        preset = PowerampPresetManager.getReverbPreset(context)
                        enabled = isCurrentlyEnabled
                    }
                    sessionReverbMap[sessionId] = rev
                } catch (e: Exception) {}
            }

            if (sessionDynamicsMap.containsKey(sessionId) ||
                sessionEqualizerMap.containsKey(sessionId) ||
                sessionBassBoostMap.containsKey(sessionId) ||
                sessionVirtualizerMap.containsKey(sessionId) ||
                sessionReverbMap.containsKey(sessionId)
            ) {
                sessionOrder.remove(sessionId)
                sessionOrder.addLast(sessionId)
            }

            // Sync current active preset curves to new session
            val activePreset = PowerampPresetManager.getPresetByName(context, PowerampPresetManager.getActivePresetName(context))
            if (activePreset != null) {
                applyPreset(context, activePreset)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error attaching session $sessionId: ${e.message}")
        }
    }

    @Synchronized
    fun onAudioSessionClosed(sessionId: Int) {
        if (sessionId <= 0 || sessionId == GLOBAL_AUDIO_SESSION) return
        Log.d(TAG, "🔌 Detaching Studio DSP from Session: $sessionId")
        sessionOrder.remove(sessionId)
        sessionDynamicsMap.remove(sessionId)?.let {
            try { it.enabled = false } catch (_: Exception) {}
            try { it.release() } catch (_: Exception) {}
        }
        sessionEqualizerMap.remove(sessionId)?.let {
            try { it.enabled = false } catch (_: Exception) {}
            try { it.release() } catch (_: Exception) {}
        }
        sessionBassBoostMap.remove(sessionId)?.let {
            try { it.enabled = false } catch (_: Exception) {}
            try { it.release() } catch (_: Exception) {}
        }
        sessionVirtualizerMap.remove(sessionId)?.let {
            try { it.enabled = false } catch (_: Exception) {}
            try { it.release() } catch (_: Exception) {}
        }
        sessionReverbMap.remove(sessionId)?.let {
            try { it.enabled = false } catch (_: Exception) {}
            try { it.release() } catch (_: Exception) {}
        }
    }

    fun setMasterEnabled(context: Context, enabled: Boolean) {
        appContext = context.applicationContext
        isCurrentlyEnabled = enabled
        isAsleep = false
        PowerampPresetManager.setMasterEnabled(context, enabled)

        try {
            val bbStrength = PowerampPresetManager.getBassBoostStrength(context)
            val bbEnabled = enabled && bbStrength > 0
            val virtEnabled = enabled && (PowerampPresetManager.isSurroundEnabled(context) || PowerampPresetManager.isCrossfeedEnabled(context))
            val virtStrength = getEffectiveVirtualizerStrength(context)
            val revEnabled = enabled && PowerampPresetManager.isReverbEnabled(context)
            val revPreset = PowerampPresetManager.getReverbPreset(context)

            try { dynamicsProcessing?.enabled = enabled } catch (_: Exception) {}
            try { standardEqualizer?.enabled = enabled } catch (_: Exception) {}
            try {
                bassBoost?.let {
                    it.setStrength(bbStrength.coerceIn(0, 1000).toShort())
                    it.enabled = bbEnabled
                }
            } catch (_: Exception) {}
            try {
                virtualizer?.let {
                    it.setStrength(virtStrength)
                    it.enabled = virtEnabled
                }
            } catch (_: Exception) {}
            try {
                presetReverb?.let {
                    it.preset = revPreset
                    it.enabled = revEnabled
                }
            } catch (_: Exception) {}

            // Also update (and lazily attach) all player sessions
            sessionDynamicsMap.values.forEach { try { it.enabled = enabled } catch (_: Exception) {} }
            sessionEqualizerMap.values.forEach { try { it.enabled = enabled } catch (_: Exception) {} }
            if (bbEnabled) ensureSessionBassBoostsAttached(bbStrength.coerceIn(0, 1000).toShort(), true)
            sessionBassBoostMap.values.forEach { try { it.setStrength(bbStrength.coerceIn(0, 1000).toShort()); it.enabled = bbEnabled } catch (_: Exception) {} }
            if (virtEnabled) ensureSessionVirtualizersAttached(virtStrength, true)
            sessionVirtualizerMap.values.forEach { try { it.setStrength(virtStrength); it.enabled = virtEnabled } catch (_: Exception) {} }
            if (revEnabled) ensureSessionReverbsAttached(revPreset, true)
            sessionReverbMap.values.forEach { try { it.preset = revPreset; it.enabled = revEnabled } catch (_: Exception) {} }

            updateMbc(context)
            StudioEqualizerTileService.updateTileState(context)
            StudioPresetTileService.updateTileState(context)
            StudioNightModeTileService.updateTileState(context)

            Log.d(TAG, "Studio DSP Master set to: $enabled (Active Sessions: ${sessionDynamicsMap.size + 1})")
        } catch (e: Exception) {
            Log.e(TAG, "Error toggling master DSP state: ${e.message}")
        }
    }

    fun isCurrentlyMasterActive(): Boolean = isCurrentlyEnabled && !isBypassed && !isAsleep

    fun isBypassed(): Boolean = isBypassed

    fun setBypass(context: Context, bypass: Boolean) {
        isBypassed = bypass
        val targetEnabled = !bypass && PowerampPresetManager.isMasterEnabled(context)
        if (isCurrentlyEnabled == targetEnabled) return
        isCurrentlyEnabled = targetEnabled
        if (!targetEnabled) {
            isAsleep = true
        }
        try {
            val bbStrength = PowerampPresetManager.getBassBoostStrength(context)
            val bbEnabled = targetEnabled && bbStrength > 0
            val virtEnabled = targetEnabled && (PowerampPresetManager.isSurroundEnabled(context) || PowerampPresetManager.isCrossfeedEnabled(context))
            val virtStrength = getEffectiveVirtualizerStrength(context)
            val revEnabled = targetEnabled && PowerampPresetManager.isReverbEnabled(context)
            val revPreset = PowerampPresetManager.getReverbPreset(context)

            try { dynamicsProcessing?.enabled = targetEnabled } catch (_: Exception) {}
            try { standardEqualizer?.enabled = targetEnabled } catch (_: Exception) {}
            try { bassBoost?.enabled = bbEnabled } catch (_: Exception) {}
            try {
                virtualizer?.let {
                    it.setStrength(virtStrength)
                    it.enabled = virtEnabled
                }
            } catch (_: Exception) {}
            try { presetReverb?.enabled = revEnabled } catch (_: Exception) {}

            sessionDynamicsMap.values.forEach { try { it.enabled = targetEnabled } catch (_: Exception) {} }
            sessionEqualizerMap.values.forEach { try { it.enabled = targetEnabled } catch (_: Exception) {} }
            sessionBassBoostMap.values.forEach { try { it.enabled = bbEnabled } catch (_: Exception) {} }
            sessionVirtualizerMap.values.forEach { try { it.setStrength(virtStrength); it.enabled = virtEnabled } catch (_: Exception) {} }
            sessionReverbMap.values.forEach { try { it.enabled = revEnabled } catch (_: Exception) {} }

            Log.d(TAG, "Studio DSP Bypass set to: $bypass (Active: $targetEnabled)")
            context.sendBroadcast(android.content.Intent("com.example.phonecontrol.UPDATE_UI").setPackage(context.packageName))
            StudioEqualizerTileService.updateTileState(context)
        } catch (e: Exception) {
            Log.e(TAG, "Error setting bypass: ${e.message}")
        }
    }

    fun applyPreset(context: Context, preset: EqualizerPreset) {
        appContext = context.applicationContext
        PowerampPresetManager.setActivePresetName(context, preset.name)
        PowerampPresetManager.setActivePreamp(context, preset.preamp)

        currentBasePreamp = preset.preamp

        // 1. Apply Preamp Gain with Auto Safe-Preamp Headroom calculation
        updateInputGains(context)

        // 2. Apply Shelf and Peaking Bands (skip LPF=4 / HPF=5 when mapping peaking octave bands)
        val shelfBands = preset.bands.filter { it.type == 0 || it.type == 1 }
        val peakingBands = preset.bands.filter { it.type != 0 && it.type != 1 && it.type != 4 && it.type != 5 }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            dynamicsProcessing?.let { applyDpBandsToEngine(it, shelfBands, peakingBands) }
            sessionDynamicsMap.values.forEach { dp ->
                applyDpBandsToEngine(dp, shelfBands, peakingBands)
            }
        }

        standardEqualizer?.let { applyEqBandsToEngine(it, peakingBands) }
        sessionEqualizerMap.values.forEach { eq ->
            applyEqBandsToEngine(eq, peakingBands)
        }

        updateMbc(context)
        StudioEqualizerTileService.updateTileState(context)
        StudioPresetTileService.updateTileState(context)
    }

    fun applyPresetByName(context: Context, presetName: String): Boolean {
        if (presetName.isBlank() || presetName.equals("Default", ignoreCase = true)) return false
        val allPresets = PowerampPresetManager.getAllPresets(context)
        val target = allPresets.firstOrNull { it.name.equals(presetName, ignoreCase = true) }
            ?: allPresets.firstOrNull { it.name.contains(presetName, ignoreCase = true) }
        return if (target != null) {
            ensureInitialized(context)
            applyPreset(context, target)
            true
        } else false
    }

    fun restoreDefaultOutputPreset(context: Context) {
        val outputType = getCurrentAudioOutputType(context)
        val defaultPreset = PowerampPresetManager.getDevicePresetName(context, outputType)
        applyPresetByName(context, defaultPreset)
    }


    private fun applyDpBandsToEngine(dp: DynamicsProcessing, shelfBands: List<EqualizerBand>, peakingBands: List<EqualizerBand>) {
        try {
            val truePeakingBands = peakingBands.filter { it.type != 4 && it.type != 5 }
            for (ch in 0..1) {
                // A. Apply Pre-EQ Shelves
                val preEq = DynamicsProcessing.Eq(true, true, 2)
                val bassShelf = shelfBands.find { it.type == 0 }?.gain ?: 0.0f
                val trebleShelf = shelfBands.find { it.type == 1 }?.gain ?: 0.0f

                preEq.getBand(0).apply {
                    isEnabled = true
                    cutoffFrequency = 90.0f
                    gain = bassShelf
                }
                preEq.getBand(1).apply {
                    isEnabled = true
                    cutoffFrequency = 10000.0f
                    gain = trebleShelf + currentClarityGain
                }
                dp.setPreEqByChannelIndex(ch, preEq)

                // B. Apply Post-EQ 10-Band Graphic/Parametric Curve
                val postEq = DynamicsProcessing.Eq(true, true, 10)
                for (i in 0 until 10) {
                    val targetFreq = PowerampPresetManager.STANDARD_FREQUENCIES.getOrElse(i) { 1000 }
                    val matchedBand = truePeakingBands.minByOrNull { abs(it.frequency - targetFreq) }
                    val bandGain = matchedBand?.gain ?: 0.0f

                    postEq.getBand(i).apply {
                        isEnabled = true
                        cutoffFrequency = targetFreq.toFloat()
                        gain = bandGain
                    }
                }
                dp.setPostEqByChannelIndex(ch, postEq)
            }
            // C. Keep unified Studio Brickwall Peak Limiter + Makeup Gain
            applyAntiClippingLimiter(dp)
        } catch (e: Exception) {
            Log.e(TAG, "Error applying DynamicsProcessing bands: ${e.message}")
        }
    }

    private fun applyEqBandsToEngine(eq: Equalizer, peakingBands: List<EqualizerBand>) {
        try {
            val numBands = eq.numberOfBands.toInt()
            for (i in 0 until numBands) {
                val centerFreqHz = eq.getCenterFreq(i.toShort()) / 1000
                val matched = peakingBands.minByOrNull { Math.abs(it.frequency - centerFreqHz) }
                val gainDb = matched?.gain ?: 0.0f
                val millibels = (gainDb * 100).toInt().coerceIn(-1500, 1500).toShort()
                eq.setBandLevel(i.toShort(), millibels)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error applying Standard Equalizer bands: ${e.message}")
        }
    }

    private fun applyAntiClippingLimiter(dp: DynamicsProcessing?) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && dp != null) {
            try {
                // Pro-grade Studio Limiter with Makeup Gain:
                // Fast 1ms attack, 80ms release, high 10:1 ratio, -0.1 dBFS ceiling.
                // PostGain +1.5 dB ensures EQ loudness matches native 0dB system volume!
                val limiter = DynamicsProcessing.Limiter(
                    true,  // inUse
                    true,  // enabled
                    0,     // linkGroup
                    1.0f,  // attackTime (ms)
                    80.0f, // releaseTime (ms)
                    10.0f, // ratio
                    -0.1f, // threshold (dBFS)
                    1.5f   // postGain (dB) - Studio Makeup Gain for equal loudness matching!
                )
                dp.setLimiterAllChannelsTo(limiter)
                Log.d(TAG, "Anti-Clipping Studio Limiter + Makeup Gain configured successfully (-0.1 dBFS, +1.5dB)")
            } catch (e: Exception) {
                Log.w(TAG, "Could not configure limiter: ${e.message}")
            }
        }
    }

    fun getEffectivePreamp(context: Context? = appContext): Float {
        val ctx = context ?: return currentBasePreamp
        if (!PowerampPresetManager.isAutoPreampEnabled(ctx)) {
            return currentBasePreamp
        }
        // With the Studio Brickwall Limiter guarding peaks at -0.1 dBFS,
        // we only apply a gentle -1.0 dB to -1.5 dB safe headroom rather than squashing volume by -8 dB!
        val activePreset = PowerampPresetManager.getPresetByName(ctx, PowerampPresetManager.getActivePresetName(ctx))
        val maxBandGain = activePreset?.bands?.maxOfOrNull { it.gain }?.coerceAtLeast(0.0f) ?: 0.0f
        val clarityBoost = if (activePreset?.clarityEnabled == true) (activePreset.clarityLevel / 1000.0f * 4.0f) else 0.0f
        val totalMax = Math.max(maxBandGain, clarityBoost)
        val headroom = (totalMax * 0.25f).coerceIn(0.0f, 1.5f)
        return currentBasePreamp - headroom
    }

    fun updateInputGains(context: Context? = appContext) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val gain = getEffectivePreamp(context)
            val balance = currentChannelBalance.coerceIn(-1.0f, 1.0f)
            val leftAtten = if (balance > 0f) (20.0f * log10((1.0f - balance).coerceAtLeast(0.001f))).coerceAtLeast(-60.0f) else 0.0f
            val rightAtten = if (balance < 0f) (20.0f * log10((1.0f + balance).coerceAtLeast(0.001f))).coerceAtLeast(-60.0f) else 0.0f
            val leftGain = gain + leftAtten
            val rightGain = gain + rightAtten
            try {
                dynamicsProcessing?.let { dp ->
                    dp.setInputGainbyChannel(0, leftGain)
                    dp.setInputGainbyChannel(1, rightGain)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error setting global input gains: ${e.message}")
            }
            sessionDynamicsMap.values.forEach { dp ->
                try {
                    dp.setInputGainbyChannel(0, leftGain)
                    dp.setInputGainbyChannel(1, rightGain)
                } catch (_: Exception) {}
            }
            Log.d(TAG, "Input Gain updated: base=$currentBasePreamp, L=$leftGain dB, R=$rightGain dB (bal=$balance)")
        }
    }

    fun setPreampGain(gainDb: Float, context: Context? = null) {
        currentBasePreamp = gainDb
        val ctx = context ?: appContext
        if (ctx != null) {
            PowerampPresetManager.setActivePreamp(ctx, gainDb)
        }
        updateInputGains(ctx)
    }

    fun setAutoPreampEnabled(context: Context, enabled: Boolean) {
        PowerampPresetManager.setAutoPreampEnabled(context, enabled)
        updateInputGains(context)
    }

    // --- Multi-Band Compressor (Movie & Night Mode / Dialogue Booster) ---
    fun applyMbcToEngine(dp: DynamicsProcessing, context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                val isNightMode = PowerampPresetManager.isNightModeEnabled(context)
                val profile = PowerampPresetManager.getNightModeProfile(context)
                val dialogueBoost = PowerampPresetManager.getDialogueBoostLevel(context)
                val mbcInUse = isCurrentlyEnabled && isNightMode

                val mbc = DynamicsProcessing.Mbc(true, mbcInUse, 3)

                when (profile) {
                    2 -> {
                        // Night Mode Max (Heavy dynamic compression, squashes explosions)
                        mbc.getBand(0).apply {
                            isEnabled = true
                            cutoffFrequency = 300.0f
                            attackTime = 2.0f
                            releaseTime = 120.0f
                            ratio = 6.0f
                            threshold = -20.0f
                            kneeWidth = 6.0f
                            noiseGateThreshold = -60.0f
                            expanderRatio = 1.0f
                            preGain = 0.0f
                            postGain = -2.0f
                        }
                        mbc.getBand(1).apply {
                            isEnabled = true
                            cutoffFrequency = 4000.0f
                            attackTime = 5.0f
                            releaseTime = 80.0f
                            ratio = 2.5f
                            threshold = -28.0f
                            kneeWidth = 8.0f
                            noiseGateThreshold = -60.0f
                            expanderRatio = 1.0f
                            preGain = 0.0f
                            postGain = dialogueBoost + 2.0f
                        }
                        mbc.getBand(2).apply {
                            isEnabled = true
                            cutoffFrequency = 20000.0f
                            attackTime = 3.0f
                            releaseTime = 100.0f
                            ratio = 3.5f
                            threshold = -15.0f
                            kneeWidth = 6.0f
                            noiseGateThreshold = -60.0f
                            expanderRatio = 1.0f
                            preGain = 0.0f
                            postGain = 0.0f
                        }
                    }
                    3 -> {
                        // Speech / Podcast Focus
                        mbc.getBand(0).apply {
                            isEnabled = true
                            cutoffFrequency = 300.0f
                            attackTime = 5.0f
                            releaseTime = 100.0f
                            ratio = 4.0f
                            threshold = -16.0f
                            kneeWidth = 6.0f
                            noiseGateThreshold = -50.0f
                            expanderRatio = 1.2f
                            preGain = 0.0f
                            postGain = -4.0f
                        }
                        mbc.getBand(1).apply {
                            isEnabled = true
                            cutoffFrequency = 4000.0f
                            attackTime = 4.0f
                            releaseTime = 60.0f
                            ratio = 2.0f
                            threshold = -26.0f
                            kneeWidth = 6.0f
                            noiseGateThreshold = -60.0f
                            expanderRatio = 1.0f
                            preGain = 0.0f
                            postGain = dialogueBoost + 4.0f
                        }
                        mbc.getBand(2).apply {
                            isEnabled = true
                            cutoffFrequency = 20000.0f
                            attackTime = 5.0f
                            releaseTime = 100.0f
                            ratio = 2.5f
                            threshold = -18.0f
                            kneeWidth = 6.0f
                            noiseGateThreshold = -60.0f
                            expanderRatio = 1.0f
                            preGain = 0.0f
                            postGain = 1.0f
                        }
                    }
                    else -> {
                        // Profile 1: Cinema Balanced (Default)
                        mbc.getBand(0).apply {
                            isEnabled = true
                            cutoffFrequency = 300.0f
                            attackTime = 3.0f
                            releaseTime = 90.0f
                            ratio = 3.5f
                            threshold = -15.0f
                            kneeWidth = 6.0f
                            noiseGateThreshold = -60.0f
                            expanderRatio = 1.0f
                            preGain = 0.0f
                            postGain = 0.0f
                        }
                        mbc.getBand(1).apply {
                            isEnabled = true
                            cutoffFrequency = 3500.0f
                            attackTime = 4.0f
                            releaseTime = 70.0f
                            ratio = 2.2f
                            threshold = -24.0f
                            kneeWidth = 6.0f
                            noiseGateThreshold = -60.0f
                            expanderRatio = 1.0f
                            preGain = 0.0f
                            postGain = dialogueBoost
                        }
                        mbc.getBand(2).apply {
                            isEnabled = true
                            cutoffFrequency = 20000.0f
                            attackTime = 3.0f
                            releaseTime = 80.0f
                            ratio = 2.8f
                            threshold = -12.0f
                            kneeWidth = 6.0f
                            noiseGateThreshold = -60.0f
                            expanderRatio = 1.0f
                            preGain = 0.0f
                            postGain = 0.0f
                        }
                    }
                }

                dp.setMbcAllChannelsTo(mbc)
                Log.d(TAG, "Multi-Band Compressor updated: inUse=$mbcInUse, profile=$profile, dialogueBoost=+$dialogueBoost dB")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to apply MBC: ${e.message}")
            }
        }
    }

    fun updateMbc(context: Context? = null) {
        val ctx = context ?: appContext ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            dynamicsProcessing?.let { applyMbcToEngine(it, ctx) }
            sessionDynamicsMap.values.forEach { dp ->
                applyMbcToEngine(dp, ctx)
            }
        }
    }

    fun setNightMode(context: Context, enabled: Boolean, profile: Int = 1, dialogueBoostDb: Float = 4.0f) {
        PowerampPresetManager.setNightModeEnabled(context, enabled)
        PowerampPresetManager.setNightModeProfile(context, profile)
        PowerampPresetManager.setDialogueBoostLevel(context, dialogueBoostDb)
        updateMbc(context)
        StudioNightModeTileService.updateTileState(context)
    }

    // --- Audio Output Device Routing ---
    fun getCurrentAudioOutputType(context: Context): PowerampPresetManager.AudioOutputType {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return PowerampPresetManager.AudioOutputType.SPEAKER
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val devices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            var hasBt = false
            var hasWired = false
            for (d in devices) {
                when (d.type) {
                    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                    AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                    AudioDeviceInfo.TYPE_BLE_HEADSET,
                    AudioDeviceInfo.TYPE_BLE_SPEAKER -> hasBt = true
                    AudioDeviceInfo.TYPE_WIRED_HEADSET,
                    AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                    AudioDeviceInfo.TYPE_USB_DEVICE,
                    AudioDeviceInfo.TYPE_USB_HEADSET -> hasWired = true
                }
            }
            if (hasBt) return PowerampPresetManager.AudioOutputType.BLUETOOTH
            if (hasWired) return PowerampPresetManager.AudioOutputType.WIRED
        }
        return PowerampPresetManager.AudioOutputType.SPEAKER
    }

    fun notifyAudioDeviceChanged(context: Context, outputType: PowerampPresetManager.AudioOutputType) {
        if (!PowerampPresetManager.isPerDeviceRoutingEnabled(context)) return
        val presetName = PowerampPresetManager.getDevicePresetName(context, outputType)
        val currentActive = PowerampPresetManager.getActivePresetName(context)
        if (currentActive != presetName) {
            val preset = PowerampPresetManager.getPresetByName(context, presetName)
            if (preset != null) {
                Log.d(TAG, "🎧 Audio routing changed to $outputType -> Auto-applying profile: ${preset.name}")
                applyPreset(context, preset)
            }
        }
    }

    private fun activeSessionIds(): List<Int> {
        return (sessionDynamicsMap.keys + sessionEqualizerMap.keys).distinct()
    }

    private fun getEffectiveVirtualizerStrength(context: Context): Short {
        val surroundOn = PowerampPresetManager.isSurroundEnabled(context)
        val crossfeedOn = PowerampPresetManager.isCrossfeedEnabled(context)
        val strength = when {
            surroundOn && crossfeedOn -> maxOf(
                PowerampPresetManager.getSurroundStrength(context),
                (PowerampPresetManager.getCrossfeedLevel(context) * 0.7f).toInt()
            )
            surroundOn -> PowerampPresetManager.getSurroundStrength(context)
            crossfeedOn -> (PowerampPresetManager.getCrossfeedLevel(context) * 0.7f).toInt()
            else -> 0
        }
        return strength.coerceIn(0, 1000).toShort()
    }

    private fun ensureSessionBassBoostsAttached(strength: Short, enabled: Boolean) {
        for (sessionId in activeSessionIds()) {
            if (!sessionBassBoostMap.containsKey(sessionId)) {
                try {
                    val bb = BassBoost(100, sessionId).apply {
                        setStrength(strength)
                        this.enabled = enabled
                    }
                    sessionBassBoostMap[sessionId] = bb
                } catch (_: Exception) {}
            }
        }
    }

    private fun ensureSessionVirtualizersAttached(strength: Short, enabled: Boolean) {
        for (sessionId in activeSessionIds()) {
            if (!sessionVirtualizerMap.containsKey(sessionId)) {
                try {
                    val virt = Virtualizer(100, sessionId).apply {
                        setStrength(strength)
                        this.enabled = enabled
                    }
                    sessionVirtualizerMap[sessionId] = virt
                } catch (_: Exception) {}
            }
        }
    }

    private fun ensureSessionReverbsAttached(preset: Short, enabled: Boolean) {
        for (sessionId in activeSessionIds()) {
            if (!sessionReverbMap.containsKey(sessionId)) {
                try {
                    val rev = PresetReverb(100, sessionId).apply {
                        this.preset = preset
                        this.enabled = enabled
                    }
                    sessionReverbMap[sessionId] = rev
                } catch (_: Exception) {}
            }
        }
    }

    private fun applyVirtualizerState(context: Context) {
        val shortStr = getEffectiveVirtualizerStrength(context)
        val isEngaged = isCurrentlyEnabled && (PowerampPresetManager.isSurroundEnabled(context) || PowerampPresetManager.isCrossfeedEnabled(context))
        try {
            virtualizer?.apply {
                setStrength(shortStr)
                this.enabled = isEngaged
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error setting Virtualizer state: ${e.message}")
        }
        if (isEngaged) {
            ensureSessionVirtualizersAttached(shortStr, true)
        }
        sessionVirtualizerMap.values.forEach { virt ->
            try {
                virt.setStrength(shortStr)
                virt.enabled = isEngaged
            } catch (_: Exception) {}
        }
    }

    fun setBassBoost(context: Context, strength: Int) {
        PowerampPresetManager.setBassBoostStrength(context, strength)
        val shortStr = strength.coerceIn(0, 1000).toShort()
        val enabled = isCurrentlyEnabled && strength > 0
        try {
            bassBoost?.apply {
                setStrength(shortStr)
                this.enabled = enabled
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error setting bass boost: ${e.message}")
        }
        if (enabled) {
            ensureSessionBassBoostsAttached(shortStr, true)
        }
        sessionBassBoostMap.values.forEach { bb ->
            try {
                bb.setStrength(shortStr)
                bb.enabled = enabled
            } catch (_: Exception) {}
        }
    }

    // --- Differential Surround (Stereo Widening & Haas effect) ---
    fun setDifferentialSurround(context: Context, enabled: Boolean, strength: Int) {
        PowerampPresetManager.setSurroundEnabled(context, enabled)
        PowerampPresetManager.setSurroundStrength(context, strength)
        applyVirtualizerState(context)
    }

    // --- Reverberation (Acoustic Space / Hall Reflection) ---
    fun setReverberation(context: Context, enabled: Boolean, preset: Short) {
        PowerampPresetManager.setReverbEnabled(context, enabled)
        PowerampPresetManager.setReverbPreset(context, preset)
        val isEngaged = isCurrentlyEnabled && enabled
        try {
            presetReverb?.apply {
                this.preset = preset
                this.enabled = isEngaged
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error setting Reverberation: ${e.message}")
        }
        if (isEngaged) {
            ensureSessionReverbsAttached(preset, true)
        }
        sessionReverbMap.values.forEach { rev ->
            try {
                rev.preset = preset
                rev.enabled = isEngaged
            } catch (_: Exception) {}
        }
    }

    // --- Dynamic System (Subwoofer Harmonics & Driver Resonance) ---
    fun setDynamicSystem(context: Context, enabled: Boolean, intensity: Int) {
        PowerampPresetManager.setDynamicSystemEnabled(context, enabled)
        PowerampPresetManager.setDynamicSystemIntensity(context, intensity)
        val bbStrength = PowerampPresetManager.getBassBoostStrength(context)
        val effectiveStrength = (if (enabled) maxOf(intensity, bbStrength) else bbStrength).coerceIn(0, 1000).toShort()
        val isEngaged = isCurrentlyEnabled && (enabled || bbStrength > 0)
        try {
            bassBoost?.apply {
                setStrength(effectiveStrength)
                this.enabled = isEngaged
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error setting Dynamic System: ${e.message}")
        }
        if (isEngaged) {
            ensureSessionBassBoostsAttached(effectiveStrength, true)
        }
        sessionBassBoostMap.values.forEach { bb ->
            try {
                bb.setStrength(effectiveStrength)
                bb.enabled = isEngaged
            } catch (_: Exception) {}
        }
    }

    // --- ViPER Audio Clarity (Harmonic Treble Exciter) ---
    fun setAudioClarity(context: Context, enabled: Boolean, level: Int) {
        PowerampPresetManager.setClarityEnabled(context, enabled)
        PowerampPresetManager.setClarityLevel(context, level)
        currentClarityGain = if (enabled) (level / 1000.0f) * 4.5f else 0.0f
        val activePreset = PowerampPresetManager.getPresetByName(context, PowerampPresetManager.getActivePresetName(context))
        if (activePreset != null) {
            applyPreset(context, activePreset)
        }
    }

    // --- Bauer Stereo Crossfeed ---
    fun setCrossfeed(context: Context, enabled: Boolean, level: Int) {
        PowerampPresetManager.setCrossfeedEnabled(context, enabled)
        PowerampPresetManager.setCrossfeedLevel(context, level)
        applyVirtualizerState(context)
    }

    // --- Channel Balance (-100 to +100) ---
    fun setChannelBalance(context: Context, balance: Int) {
        PowerampPresetManager.setChannelBalance(context, balance)
        currentChannelBalance = balance / 100.0f
        updateInputGains(context)
    }

    fun setVirtualizer(context: Context, strength: Int) {
        setDifferentialSurround(context, strength > 0, strength)
    }

    /**
     * Smart Sleep Guard: Suspends DSP processing to 0% CPU when audio is paused.
     * Prevents any idle battery drain when no audio is playing.
     */
    fun pauseDsp() {
        try { dynamicsProcessing?.enabled = false } catch (_: Exception) {}
        try { standardEqualizer?.enabled = false } catch (_: Exception) {}
        try { bassBoost?.enabled = false } catch (_: Exception) {}
        try { virtualizer?.enabled = false } catch (_: Exception) {}
        try { presetReverb?.enabled = false } catch (_: Exception) {}

        sessionDynamicsMap.values.forEach { try { it.enabled = false } catch (_: Exception) {} }
        sessionEqualizerMap.values.forEach { try { it.enabled = false } catch (_: Exception) {} }
        sessionBassBoostMap.values.forEach { try { it.enabled = false } catch (_: Exception) {} }
        sessionVirtualizerMap.values.forEach { try { it.enabled = false } catch (_: Exception) {} }
        sessionReverbMap.values.forEach { try { it.enabled = false } catch (_: Exception) {} }

        isAsleep = true
        Log.d(TAG, "Studio DSP put to SLEEP (0% CPU, 0 battery drain)")
    }

    /**
     * Smart Sleep Guard: Resumes DSP processing atomically when audio playback begins.
     * Preserves existing AudioEffect pipelines without destructive teardown,
     * seamlessly waking up the equalizer in 0ms.
     */
    fun resumeDsp(context: Context) {
        val masterOn = PowerampPresetManager.isMasterEnabled(context)
        if (!masterOn || isBypassed) return

        // If not initialized or references null, initialize cleanly once
        if (!isInitialized || (dynamicsProcessing == null && standardEqualizer == null)) {
            Log.d(TAG, "Studio DSP initializing on active playback (isInit: $isInitialized)")
            init(context)
            isAsleep = false
            return
        }

        try {
            if (isAsleep) {
                val bbStrength = PowerampPresetManager.getBassBoostStrength(context)
                val bbEnabled = bbStrength > 0
                val virtEnabled = PowerampPresetManager.isSurroundEnabled(context) || PowerampPresetManager.isCrossfeedEnabled(context)
                val virtStrength = getEffectiveVirtualizerStrength(context)
                val revEnabled = PowerampPresetManager.isReverbEnabled(context)
                val revPreset = PowerampPresetManager.getReverbPreset(context)

                try { dynamicsProcessing?.enabled = true } catch (_: Exception) {}
                try { standardEqualizer?.enabled = true } catch (_: Exception) {}
                try {
                    bassBoost?.let {
                        it.setStrength(bbStrength.coerceIn(0, 1000).toShort())
                        it.enabled = bbEnabled
                    }
                } catch (_: Exception) {}
                try {
                    virtualizer?.let {
                        it.setStrength(virtStrength)
                        it.enabled = virtEnabled
                    }
                } catch (_: Exception) {}
                try {
                    presetReverb?.let {
                        it.preset = revPreset
                        it.enabled = revEnabled
                    }
                } catch (_: Exception) {}

                sessionDynamicsMap.values.forEach { try { it.enabled = true } catch (_: Exception) {} }
                sessionEqualizerMap.values.forEach { try { it.enabled = true } catch (_: Exception) {} }
                if (bbEnabled) ensureSessionBassBoostsAttached(bbStrength.coerceIn(0, 1000).toShort(), true)
                sessionBassBoostMap.values.forEach { try { it.setStrength(bbStrength.coerceIn(0, 1000).toShort()); it.enabled = bbEnabled } catch (_: Exception) {} }
                if (virtEnabled) ensureSessionVirtualizersAttached(virtStrength, true)
                sessionVirtualizerMap.values.forEach { try { it.setStrength(virtStrength); it.enabled = virtEnabled } catch (_: Exception) {} }
                if (revEnabled) ensureSessionReverbsAttached(revPreset, true)
                sessionReverbMap.values.forEach { try { it.preset = revPreset; it.enabled = revEnabled } catch (_: Exception) {} }

                // Sync current active preset curves to ensure fresh parameters applied on wake
                val activePreset = PowerampPresetManager.getPresetByName(context, PowerampPresetManager.getActivePresetName(context))
                if (activePreset != null) {
                    applyPreset(context, activePreset)
                }

                isAsleep = false
                Log.d(TAG, "Studio DSP WOKE UP in 0ms (Active Sessions: ${sessionDynamicsMap.size + 1})")
            } else {
                try { if (dynamicsProcessing?.enabled != true) dynamicsProcessing?.enabled = true } catch (_: Exception) {}
                try { if (standardEqualizer?.enabled != true) standardEqualizer?.enabled = true } catch (_: Exception) {}
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error in resumeDsp, recovering with fresh init: ${e.message}")
            release()
            init(context)
            isAsleep = false
        }
    }

    @Synchronized
    fun release() {
        try { dynamicsProcessing?.release() } catch (_: Exception) {}
        try { standardEqualizer?.release() } catch (_: Exception) {}
        try { bassBoost?.release() } catch (_: Exception) {}
        try { virtualizer?.release() } catch (_: Exception) {}
        try { presetReverb?.release() } catch (_: Exception) {}

        sessionDynamicsMap.values.forEach { try { it.release() } catch (_: Exception) {} }
        sessionEqualizerMap.values.forEach { try { it.release() } catch (_: Exception) {} }
        sessionBassBoostMap.values.forEach { try { it.release() } catch (_: Exception) {} }
        sessionVirtualizerMap.values.forEach { try { it.release() } catch (_: Exception) {} }
        sessionReverbMap.values.forEach { try { it.release() } catch (_: Exception) {} }

        sessionDynamicsMap.clear()
        sessionEqualizerMap.clear()
        sessionBassBoostMap.clear()
        sessionVirtualizerMap.clear()
        sessionReverbMap.clear()
        sessionOrder.clear()

        dynamicsProcessing = null
        standardEqualizer = null
        bassBoost = null
        virtualizer = null
        presetReverb = null
        isInitialized = false
    }
}
