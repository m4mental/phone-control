package com.example.phonecontrol

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log

object TweakManager {

    @Volatile var currentMode: String = "Balance"
    @Volatile var isPostBootTurboActive: Boolean = false

    private val wakeupBoostHandler = Handler(Looper.getMainLooper())
    private var wakeupBoostRunnable: Runnable? = null
    private var appSwitchBoostRunnable: Runnable? = null

    /**
     * Centralized function to apply all tweaks for a given mode.
     * High-level modes: Power Saver, Balance, Performance
     */
    fun applyGlobalMode(mode: String) {
        currentMode = mode
        when (mode) {
            "Power Saver", "Saver" -> {
                applyBatterySaver()
                applyCpuTuning("power")
                applyIoOptimization("power")
                applyAsymmetricCpuFreqTuning("power")
                applyAutoRamMode("power")
            }
            "Streaming", "Stream" -> {
                applyStreaming()
                applyAutoRamMode("streaming")
            }
            "Balance", "Balanced", "Bal" -> {
                applyBalance()
                applyCpuTuning("balance")
                applyIoOptimization("balance")
                applyAsymmetricCpuFreqTuning("balance")
                applyAutoRamMode("balance")
            }
            "Performance", "Perf" -> {
                applyPerformance()
                applyCpuTuning("perf")
                applyIoOptimization("perf")
                applyInputBoost(true)
                applyAsymmetricCpuFreqTuning("perf")
                applyAutoRamMode("perf")
            }
            // AI Engine Granular Profiles (Tuned for Fluid 120Hz & High Battery Efficiency)
            "AI_Sleeping" -> {
                setClusterParking(true)
                applyScreenOffSleep()
            }
            "AI_EcoActive", "AI_Eco650" -> {
                // Eco 650M: Pure Base Floor (650MHz Little, 400MHz Big Sleep, 650M touch boost)
                currentMode = "AI_Eco650"
                setClusterParking(true)
                applyGpuTuning("power")
                applyCpuTuning("power")
                applyIoOptimization("power")
                applyEntropyTuning(true)
                applyInputBoostForFreq(650000)
                applyAsymmetricCpuFreqTuning("power")
            }
            "AI_Eco850" -> {
                // Eco 850M: Moderate Fluid (650M-850M Little, 400M Big Sleep, 850M touch boost)
                currentMode = "AI_Eco850"
                setClusterParking(true)
                applyGpuTuning("power")
                applyCpuTuning("power")
                applyIoOptimization("power")
                applyEntropyTuning(true)
                applyInputBoostForFreq(850000)
                applyAsymmetricCpuFreqTuning("eco850")
            }
            "AI_Eco950" -> {
                // Eco 950M: Burst Stage (650M-950M Little, 400M Big Sleep, 950M touch boost)
                currentMode = "AI_Eco950"
                setClusterParking(true)
                applyGpuTuning("power")
                applyCpuTuning("power")
                applyIoOptimization("power")
                applyEntropyTuning(true)
                applyInputBoostForFreq(950000)
                applyAsymmetricCpuFreqTuning("eco950")
            }
            "AI_VideoCall" -> {
                // WhatsApp / Social Video Call & VOIP: Stage 1 Locked 950MHz Little Cores, Big Cores Sleep
                setClusterParking(true)
                applyGpuTuning("power")
                applyCpuTuning("power")
                applyIoOptimization("power")
                applyEntropyTuning(true)
                applyInputBoost(true, aggressive = false)
                applyVideoCallEcoLock()
            }
            "AI_Daily" -> {
                // Daily Fluent: 4-Stage Progressive Ladder (650M - 2.0GHz Little, 1.4GHz Touch Burst)
                applyBalance()
                setClusterParking(true, deep = false) 
                applyCpuTuning("balance")
                applyInputBoost(true, aggressive = false)
                applyAsymmetricCpuFreqTuning("balance")
            }
            "AI_Boost" -> {
                // Multi-Boost: Stage 3 Dual-Cluster (2.0GHz Little + 1.5GHz Big Cores)
                setClusterParking(false)
                applyPerformance()
                applyCpuTuning("perf")
                applyIoOptimization("perf")
                applyInputBoost(true, aggressive = false)
                applyAsymmetricCpuFreqTuning("boost")
            }
            "AI_Extreme" -> {
                // Extreme Beast: Stage 4 Full Turbo Unleashed (2.0GHz Little + 2.8GHz Big Cores)
                setClusterParking(false)
                applyPerformance()
                ShellUtils.fastCmd("echo 1 > /sys/kernel/gpu/gpu_max_clock 2>/dev/null")
                applyCpuTuning("perf")
                applyInputBoost(true, aggressive = true)
                applyProcessPriority("com.android.systemui", true)
                applyAsymmetricCpuFreqTuning("perf")
            }
        }
    }

    /**
     * 5. Smart Adaptive Kernel Input Boost
     * Speeds up cores progressively on touch without thermal build-up.
     */
    fun applyInputBoost(enabled: Boolean, aggressive: Boolean = false) {
        if (enabled) {
            val rateLimit = if (aggressive) "500" else "1000"
            ShellUtils.fastCmd("echo $rateLimit > /sys/devices/system/cpu/cpufreq/policy0/schedutil/rate_limit_us 2>/dev/null")
            if (aggressive) {
                // High Gaming / Turbo Boost
                ShellUtils.fastCmd("echo 1 > /sys/module/cpu_boost/parameters/input_boost_enabled 2>/dev/null")
                ShellUtils.fastCmd("echo 0:1600000 6:2200000 > /sys/module/cpu_boost/parameters/input_boost_freq 2>/dev/null")
                ShellUtils.fastCmd("echo 300 > /sys/module/cpu_boost/parameters/input_boost_ms 2>/dev/null")
                ShellUtils.fastCmd("echo 1 > /proc/touchpanel/game_switch_enable 2>/dev/null")
                ShellUtils.fastCmd("echo 1 > /sys/devices/virtual/touchpanel/smart_wake/touch_responsiveness 2>/dev/null")
            } else {
                // Progressive Touch-Adaptive Daily Boost:
                // Sits at 650MHz Base Idle -> Climbs to 950MHz on touch/video call for 100ms; Big Cores stay sleeping (Zero Idle Heating!)
                ShellUtils.fastCmd("echo 1 > /sys/module/cpu_boost/parameters/input_boost_enabled 2>/dev/null")
                ShellUtils.fastCmd("echo 0:950000 6:0 > /sys/module/cpu_boost/parameters/input_boost_freq 2>/dev/null")
                ShellUtils.fastCmd("echo 100 > /sys/module/cpu_boost/parameters/input_boost_ms 2>/dev/null")
                ShellUtils.fastCmd("echo 0 > /proc/touchpanel/game_switch_enable 2>/dev/null")
                ShellUtils.fastCmd("echo 0 > /sys/devices/virtual/touchpanel/smart_wake/touch_responsiveness 2>/dev/null")
            }
        } else {
            ShellUtils.fastCmd("echo 2000 > /sys/devices/system/cpu/cpufreq/policy0/schedutil/rate_limit_us 2>/dev/null")
            ShellUtils.fastCmd("echo 0 > /sys/module/cpu_boost/parameters/input_boost_enabled 2>/dev/null")
            ShellUtils.fastCmd("echo 40 > /sys/module/cpu_boost/parameters/input_boost_ms 2>/dev/null")
            ShellUtils.fastCmd("echo 0 > /proc/touchpanel/game_switch_enable 2>/dev/null")
            ShellUtils.fastCmd("echo 0 > /sys/devices/virtual/touchpanel/smart_wake/touch_responsiveness 2>/dev/null")
        }
    }

    /**
     * Touch-Adaptive Frequency Boost specifically bounded to a given ceiling:
     * e.g. 650000 stays capped at 650MHz, 850000 climbs to 850MHz, 950000 climbs to 950MHz.
     */
    fun applyInputBoostForFreq(freqKhz: Int) {
        ShellUtils.fastCmd("echo 1000 > /sys/devices/system/cpu/cpufreq/policy0/schedutil/rate_limit_us 2>/dev/null")
        ShellUtils.fastCmd("echo 1 > /sys/module/cpu_boost/parameters/input_boost_enabled 2>/dev/null")
        ShellUtils.fastCmd("echo 0:$freqKhz 6:0 > /sys/module/cpu_boost/parameters/input_boost_freq 2>/dev/null")
        ShellUtils.fastCmd("echo 80 > /sys/module/cpu_boost/parameters/input_boost_ms 2>/dev/null")
        ShellUtils.fastCmd("echo 0 > /proc/touchpanel/game_switch_enable 2>/dev/null")
        ShellUtils.fastCmd("echo 0 > /sys/devices/virtual/touchpanel/smart_wake/touch_responsiveness 2>/dev/null")
    }

    /**
     * 6. Process & I/O Prioritization
     * Gives a specific package higher CPU and Storage priority.
     */
    fun applyProcessPriority(packageName: String, high: Boolean) {
        if (!ShellUtils.isValidPackageName(packageName)) return
        val qPkg = ShellUtils.shellQuote(packageName)
        val result = ShellUtils.runAsRoot("pidof $qPkg")
        val pids = result.output.split(Regex("\\s+")).mapNotNull { it.trim().toLongOrNull() }.filter { it > 0 }
        
        for (pid in pids) {
            if (high) {
                // CPU Priority: -20 is highest (Real-time feel)
                ShellUtils.fastCmd("renice -n -20 -p $pid 2>/dev/null")
                // I/O Priority: Class 1 (Real-time)
                ShellUtils.fastCmd("ionice -c 1 -n 0 -p $pid 2>/dev/null")
            } else {
                // Restore normal priority
                ShellUtils.fastCmd("renice -n 0 -p $pid 2>/dev/null")
                ShellUtils.fastCmd("ionice -c 2 -n 4 -p $pid 2>/dev/null")
            }
        }
    }

    fun setRefreshRate(rate: String) {
        when (rate) {
            "30Hz" -> {
                ShellUtils.fastCmd("settings put system min_refresh_rate 30.0")
                ShellUtils.fastCmd("settings put system peak_refresh_rate 30.0")
            }
            "60Hz" -> {
                ShellUtils.fastCmd("settings put system min_refresh_rate 60.0")
                ShellUtils.fastCmd("settings put system peak_refresh_rate 60.0")
            }
            "90Hz" -> {
                ShellUtils.fastCmd("settings put system min_refresh_rate 90.0")
                ShellUtils.fastCmd("settings put system peak_refresh_rate 90.0")
            }
            "120Hz" -> {
                ShellUtils.fastCmd("settings put system min_refresh_rate 120.0")
                ShellUtils.fastCmd("settings put system peak_refresh_rate 120.0")
            }
            "Default" -> {
                ShellUtils.fastCmd("settings delete system min_refresh_rate")
                ShellUtils.fastCmd("settings delete system peak_refresh_rate")
            }
            else -> {
                ShellUtils.fastCmd("settings put system min_refresh_rate 30.0")
                ShellUtils.fastCmd("settings put system peak_refresh_rate 120.0")
            }
        }
    }

    fun applyNetworkTweaks(tcpEnabled: Boolean, dnsVal: String) {
        val commands = mutableListOf<String>()
        if (tcpEnabled) {
            commands.add("sysctl -w net.ipv4.tcp_congestion_control=bbr 2>/dev/null")
            commands.add("sysctl -w net.ipv4.tcp_fastopen=3 2>/dev/null")
            commands.add("sysctl -w net.core.default_qdisc=fq 2>/dev/null")
        }
        if (dnsVal.isNotEmpty()) {
            val trimmedDns = dnsVal.trim()
            val isIpv4 = trimmedDns.split('.').let { parts ->
                parts.size == 4 && parts.all { p -> p.toIntOrNull()?.let { it in 0..255 } == true }
            }
            val isIpv6 = trimmedDns.contains(':') && Regex("^[0-9A-Fa-f:]+$").matches(trimmedDns)
            if (isIpv4 || isIpv6 || ShellUtils.isValidHostname(trimmedDns)) {
                commands.add("setprop net.dns1 ${ShellUtils.shellQuote(trimmedDns)}")
                commands.add("setprop net.dns2 8.8.4.4")
            } else {
                Log.w("TweakManager", "Ignoring invalid DNS value in applyNetworkTweaks")
            }
        }
        ShellUtils.runCommandsAsRoot(commands)
    }

    fun setTouchBoost(enabled: Boolean) {
        if (enabled) {
            ShellUtils.fastCmd("settings put system touch_responsiveness 1")
            ShellUtils.fastCmd("echo 1 > /proc/touchpanel/game_switch_enable 2>/dev/null")
            ShellUtils.fastCmd("service call input 5 i32 1")
        } else {
            ShellUtils.fastCmd("settings put system touch_responsiveness 0")
        }
    }

    fun applyBatterySaver() {
        // Use schedutil with parked big cores for fluid 120Hz scrolling without battery drain
        for (i in 0..7) {
            ShellUtils.fastCmd("echo schedutil > /sys/devices/system/cpu/cpufreq/policy$i/scaling_governor 2>/dev/null")
        }
        setClusterParking(true, deep = false) // Park cores 6-7 (Big Cortex-A715)
        applyGpuTuning("power")
        applyEntropyTuning(false)
        applyInputBoost(true, aggressive = false)
    }

    fun applyBalance() {
        setClusterParking(true, deep = false) // Park cores 6-7 from top-app since they run at 400MHz
        for (i in 0..7) {
            ShellUtils.fastCmd("echo schedutil > /sys/devices/system/cpu/cpufreq/policy$i/scaling_governor 2>/dev/null")
        }
        applyGpuTuning("balance")
        applyEntropyTuning(true)
        applyInputBoost(true, aggressive = false)
    }

    fun applyPerformance() {
        setClusterParking(false, deep = true) // Wake up all 8 cores
        for (i in 0..7) {
            ShellUtils.fastCmd("echo performance > /sys/devices/system/cpu/cpufreq/policy$i/scaling_governor 2>/dev/null")
        }
        ShellUtils.fastCmd("echo 1 > /sys/kernel/gpu/gpu_max_clock 2>/dev/null")
        applyGpuTuning("perf")
        applyEntropyTuning(true)
        applyInputBoost(true, aggressive = true)
    }

    /**
     * Dedicated Streaming Mode (Media Eco Dynamic Profile):
     * - 6 Little Cores: Dynamic 650MHz (Idle floor) to 1200MHz (Turbo ceiling) via schedutil.
     *   When idle or sitting in Recents: drops to 650MHz.
     *   When active / streaming: dynamically jumps across 950MHz, 1100MHz, 1200MHz according to load!
     * - 2 Big Cores deeply sleeping at 400MHz (powersave) eliminating thermal build-up and saving massive battery.
     */
    @Volatile
    private var lastStreamingTargetFreq: Int = 0

    fun applyStreaming() {
        setClusterParking(true)
        applyGpuTuning("power")
        applyEntropyTuning(true)
        applyInputBoost(true, aggressive = false)
        applyAsymmetricCpuFreqTuning("streaming")
        applyCpuTuning("power")
        applyIoOptimization("power")
        lastStreamingTargetFreq = 0
        applyStreamingDynamic(0)
        Log.d("TweakManager", "🎬 Streaming Mode Applied -> 6 Little Cores Dynamic (650M-1200M), 2 Big Cores at 400M Sleep")
    }

    /**
     * Dynamic Load-Aware Scaling for Streaming Mode:
     * - Low Load (<=30%): 950MHz Little Cores cap (idle in recents / light reading)
     * - Medium Load (31-65%): 1100MHz Little Cores cap (normal 1080p video / scrolling)
     * - High Load (>65%): 1200MHz Little Cores cap (buffer burst / heavy web page)
     * - Big Cores stay locked at 400MHz powersave sleep throughout.
     */
    fun applyStreamingDynamic(load: Int) {
        val targetMaxFreq = when {
            load > 65 -> 1200000 // Heavy streaming / buffer burst (1.2GHz)
            load > 30 -> 1100000 // Normal video playback / scrolling (1.1GHz)
            else -> 950000       // Idle in Recents / low usage (950MHz)
        }
        if (targetMaxFreq == lastStreamingTargetFreq) return
        lastStreamingTargetFreq = targetMaxFreq
        val script = """
            chmod 666 /sys/devices/system/cpu/cpufreq/policy*/scaling_* /sys/devices/system/cpu/cpu*/cpufreq/scaling_* 2>/dev/null
            for c in 0 1 2 3 4 5; do
                echo 650000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
                echo $targetMaxFreq > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
            done
            echo 650000 > /sys/devices/system/cpu/cpufreq/policy0/scaling_min_freq 2>/dev/null
            echo $targetMaxFreq > /sys/devices/system/cpu/cpufreq/policy0/scaling_max_freq 2>/dev/null
        """.trimIndent()
        ShellUtils.fastCmd(script)
        Log.d("TweakManager", "🎬 Streaming Dynamic Freq: Load=$load% -> Little Core Cap=${targetMaxFreq/1000}MHz")
    }

    /**
     * Dedicated Custom Per-App Profile:
     * Applies custom Little cluster min/max frequencies, Big cluster min/max frequencies, and governor.
     */
    fun applyCustomAppProfile(littleMin: Int, littleMax: Int, bigMin: Int, bigMax: Int, governor: String) {
        currentMode = "Custom"
        val lMin = if (littleMin > 0) littleMin else 650000
        val lMax = if (littleMax > 0 && littleMax >= lMin) littleMax else 2000000
        val bMin = if (bigMin > 0) bigMin else 400000
        val bMax = if (bigMax > 0 && bigMax >= bMin) bigMax else 2800000
        val gov = if (governor.isNotBlank()) governor else "schedutil"

        if (bMax <= 400000) {
            ShellUtils.fastCmd("chmod 666 /dev/cpuset/top-app/cpus /dev/cpuset/foreground/cpus 2>/dev/null; echo 0-5 > /dev/cpuset/top-app/cpus 2>/dev/null; echo 0-5 > /dev/cpuset/foreground/cpus 2>/dev/null")
        } else {
            ShellUtils.fastCmd("chmod 666 /dev/cpuset/top-app/cpus /dev/cpuset/foreground/cpus 2>/dev/null; echo 0-7 > /dev/cpuset/top-app/cpus 2>/dev/null; echo 0-7 > /dev/cpuset/foreground/cpus 2>/dev/null")
        }

        val script = """
            chmod 666 /sys/devices/system/cpu/cpufreq/policy*/scaling_max_freq 2>/dev/null
            chmod 666 /sys/devices/system/cpu/cpufreq/policy*/scaling_min_freq 2>/dev/null
            chmod 666 /sys/devices/system/cpu/cpufreq/policy*/scaling_governor 2>/dev/null
            
            # Policy 0 (Little cores 0-5)
            echo $gov > /sys/devices/system/cpu/cpufreq/policy0/scaling_governor 2>/dev/null
            echo $lMax > /sys/devices/system/cpu/cpufreq/policy0/scaling_max_freq 2>/dev/null
            echo $lMin > /sys/devices/system/cpu/cpufreq/policy0/scaling_min_freq 2>/dev/null
            for c in 0 1 2 3 4 5; do
                chmod 666 /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                chmod 666 /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
                chmod 666 /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_governor 2>/dev/null
                echo $gov > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_governor 2>/dev/null
                echo $lMax > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                echo $lMin > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
            done

            # Policy 6 (Big cores 6-7)
            echo $gov > /sys/devices/system/cpu/cpufreq/policy6/scaling_governor 2>/dev/null
            echo $bMax > /sys/devices/system/cpu/cpufreq/policy6/scaling_max_freq 2>/dev/null
            echo $bMin > /sys/devices/system/cpu/cpufreq/policy6/scaling_min_freq 2>/dev/null
            for c in 6 7; do
                chmod 666 /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                chmod 666 /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
                chmod 666 /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_governor 2>/dev/null
                echo $gov > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_governor 2>/dev/null
                echo $bMax > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                echo $bMin > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
            done
            chmod 666 /sys/devices/system/cpu/cpufreq/policy*/scaling_* 2>/dev/null
        """.trimIndent()
        ShellUtils.fastCmd(script)
        Log.d("TweakManager", "🎛️ Custom Per-App Profile Applied -> L: ${lMin/1000}-${lMax/1000}MHz, B: ${bMin/1000}-${bMax/1000}MHz, Gov: $gov")
    }

    /**
     * Intelligent Asymmetric CPU Frequency & Cluster Tuning
     * - Daily/Power/Balance: 6 Little Cores boosted to max (2.0GHz) for 120Hz fluid smoothness,
     *   2 Big Cores capped at cool 1.2GHz - 1.5GHz (eliminates 80% phone heating).
     * - Gaming/Performance: Unlocks Big Cores to full 2.8GHz power on-demand.
     */
    @Volatile
    var manualStageOverride: Int = 0

    /**
     * Helper to enforce raw stage script for any stage
     */
    fun applyRawStageScript(stage: Int) {
        val unlockPerms = "chmod 666 /sys/devices/system/cpu/cpufreq/policy*/scaling_* /sys/devices/system/cpu/cpu*/cpufreq/scaling_* 2>/dev/null\n"
        when (stage) {
            1 -> {
                // S1 Option A: 650MHz Base Idle -> Spikes to 950MHz on Touch/App-Switch
                val script = """
                    $unlockPerms
                    for c in 0 1 2 3 4 5; do
                        echo 650000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
                        echo 650000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                        echo schedutil > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_governor 2>/dev/null
                    done
                    for c in 6 7; do
                        echo 400000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
                        echo 400000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                        echo powersave > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_governor 2>/dev/null
                    done
                    echo 650000 > /sys/devices/system/cpu/cpufreq/policy0/scaling_min_freq 2>/dev/null
                    echo 650000 > /sys/devices/system/cpu/cpufreq/policy0/scaling_max_freq 2>/dev/null
                    echo schedutil > /sys/devices/system/cpu/cpufreq/policy0/scaling_governor 2>/dev/null
                    echo 400000 > /sys/devices/system/cpu/cpufreq/policy6/scaling_min_freq 2>/dev/null
                    echo 400000 > /sys/devices/system/cpu/cpufreq/policy6/scaling_max_freq 2>/dev/null
                    echo powersave > /sys/devices/system/cpu/cpufreq/policy6/scaling_governor 2>/dev/null
                    echo 1000 > /sys/devices/system/cpu/cpufreq/policy0/schedutil/rate_limit_us 2>/dev/null
                    chmod 666 /sys/devices/system/cpu/cpufreq/policy*/scaling_* 2>/dev/null
                """.trimIndent()
                ShellUtils.fastCmd(script)
            }
            10 -> {
                // S1 Option B: 650MHz Base Idle -> Scales to 850MHz Max (Extreme Eco)
                val script = """
                    $unlockPerms
                    for c in 0 1 2 3 4 5; do
                        echo 650000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
                        echo 850000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                        echo schedutil > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_governor 2>/dev/null
                    done
                    for c in 6 7; do
                        echo 400000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
                        echo 400000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                        echo powersave > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_governor 2>/dev/null
                    done
                    echo 650000 > /sys/devices/system/cpu/cpufreq/policy0/scaling_min_freq 2>/dev/null
                    echo 850000 > /sys/devices/system/cpu/cpufreq/policy0/scaling_max_freq 2>/dev/null
                    echo schedutil > /sys/devices/system/cpu/cpufreq/policy0/scaling_governor 2>/dev/null
                    echo 400000 > /sys/devices/system/cpu/cpufreq/policy6/scaling_min_freq 2>/dev/null
                    echo 400000 > /sys/devices/system/cpu/cpufreq/policy6/scaling_max_freq 2>/dev/null
                    echo powersave > /sys/devices/system/cpu/cpufreq/policy6/scaling_governor 2>/dev/null
                    echo 1000 > /sys/devices/system/cpu/cpufreq/policy0/schedutil/rate_limit_us 2>/dev/null
                    chmod 666 /sys/devices/system/cpu/cpufreq/policy*/scaling_* 2>/dev/null
                """.trimIndent()
                ShellUtils.fastCmd(script)
            }
            11 -> {
                // S1 Option C: 650 MHz Strict Lock (Ultra Super Eco)
                val script = """
                    $unlockPerms
                    for c in 0 1 2 3 4 5; do
                        echo 650000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
                        echo 650000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                        echo schedutil > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_governor 2>/dev/null
                    done
                    for c in 6 7; do
                        echo 400000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
                        echo 400000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                        echo powersave > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_governor 2>/dev/null
                    done
                    echo 650000 > /sys/devices/system/cpu/cpufreq/policy0/scaling_min_freq 2>/dev/null
                    echo 650000 > /sys/devices/system/cpu/cpufreq/policy0/scaling_max_freq 2>/dev/null
                    echo schedutil > /sys/devices/system/cpu/cpufreq/policy0/scaling_governor 2>/dev/null
                    echo 400000 > /sys/devices/system/cpu/cpufreq/policy6/scaling_min_freq 2>/dev/null
                    echo 400000 > /sys/devices/system/cpu/cpufreq/policy6/scaling_max_freq 2>/dev/null
                    echo powersave > /sys/devices/system/cpu/cpufreq/policy6/scaling_governor 2>/dev/null
                    chmod 666 /sys/devices/system/cpu/cpufreq/policy*/scaling_* 2>/dev/null
                """.trimIndent()
                ShellUtils.fastCmd(script)
            }
            12 -> {
                // S1 Option D: 550 MHz (Deep Eco)
                val script = """
                    $unlockPerms
                    for c in 0 1 2 3 4 5; do
                        echo 480000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
                        echo 550000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                        echo schedutil > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_governor 2>/dev/null
                    done
                    for c in 6 7; do
                        echo 400000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
                        echo 400000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                        echo powersave > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_governor 2>/dev/null
                    done
                    echo 480000 > /sys/devices/system/cpu/cpufreq/policy0/scaling_min_freq 2>/dev/null
                    echo 550000 > /sys/devices/system/cpu/cpufreq/policy0/scaling_max_freq 2>/dev/null
                    echo schedutil > /sys/devices/system/cpu/cpufreq/policy0/scaling_governor 2>/dev/null
                    echo 400000 > /sys/devices/system/cpu/cpufreq/policy6/scaling_min_freq 2>/dev/null
                    echo 400000 > /sys/devices/system/cpu/cpufreq/policy6/scaling_max_freq 2>/dev/null
                    echo powersave > /sys/devices/system/cpu/cpufreq/policy6/scaling_governor 2>/dev/null
                    chmod 666 /sys/devices/system/cpu/cpufreq/policy*/scaling_* 2>/dev/null
                """.trimIndent()
                ShellUtils.fastCmd(script)
            }
            13 -> {
                // S1 Option E: 480 MHz (Hardware Absolute Minimum Floor)
                val script = """
                    $unlockPerms
                    for c in 0 1 2 3 4 5; do
                        echo 480000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
                        echo 480000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                        echo schedutil > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_governor 2>/dev/null
                    done
                    for c in 6 7; do
                        echo 400000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
                        echo 400000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                        echo powersave > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_governor 2>/dev/null
                    done
                    echo 480000 > /sys/devices/system/cpu/cpufreq/policy0/scaling_min_freq 2>/dev/null
                    echo 480000 > /sys/devices/system/cpu/cpufreq/policy0/scaling_max_freq 2>/dev/null
                    echo schedutil > /sys/devices/system/cpu/cpufreq/policy0/scaling_governor 2>/dev/null
                    echo 400000 > /sys/devices/system/cpu/cpufreq/policy6/scaling_min_freq 2>/dev/null
                    echo 400000 > /sys/devices/system/cpu/cpufreq/policy6/scaling_max_freq 2>/dev/null
                    echo powersave > /sys/devices/system/cpu/cpufreq/policy6/scaling_governor 2>/dev/null
                    chmod 666 /sys/devices/system/cpu/cpufreq/policy*/scaling_* 2>/dev/null
                """.trimIndent()
                ShellUtils.fastCmd(script)
            }
            2 -> {
                // Force Stage 2: 6 Little Cores 650M - 2.0GHz, 2 Big Cores 400MHz Sleeping
                val script = """
                    $unlockPerms
                    for c in 0 1 2 3 4 5; do
                        echo 650000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
                        echo 2000000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                        echo schedutil > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_governor 2>/dev/null
                    done
                    for c in 6 7; do
                        echo 400000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
                        echo 400000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                        echo powersave > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_governor 2>/dev/null
                    done
                    echo 650000 > /sys/devices/system/cpu/cpufreq/policy0/scaling_min_freq 2>/dev/null
                    echo 2000000 > /sys/devices/system/cpu/cpufreq/policy0/scaling_max_freq 2>/dev/null
                    echo schedutil > /sys/devices/system/cpu/cpufreq/policy0/scaling_governor 2>/dev/null
                    echo 400000 > /sys/devices/system/cpu/cpufreq/policy6/scaling_min_freq 2>/dev/null
                    echo 400000 > /sys/devices/system/cpu/cpufreq/policy6/scaling_max_freq 2>/dev/null
                    echo powersave > /sys/devices/system/cpu/cpufreq/policy6/scaling_governor 2>/dev/null
                    chmod 666 /sys/devices/system/cpu/cpufreq/policy*/scaling_* 2>/dev/null
                """.trimIndent()
                ShellUtils.fastCmd(script)
            }
            3 -> {
                // Force Stage 3: 6 Little Cores 2.0GHz, 2 Big Cores 1.5GHz
                setClusterParking(false)
                val script = """
                    $unlockPerms
                    for c in 0 1 2 3 4 5; do
                        echo 650000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
                        echo 2000000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                        echo schedutil > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_governor 2>/dev/null
                    done
                    for c in 6 7; do
                        echo 400000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
                        echo 1500000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                        echo schedutil > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_governor 2>/dev/null
                    done
                    echo 650000 > /sys/devices/system/cpu/cpufreq/policy0/scaling_min_freq 2>/dev/null
                    echo 2000000 > /sys/devices/system/cpu/cpufreq/policy0/scaling_max_freq 2>/dev/null
                    echo schedutil > /sys/devices/system/cpu/cpufreq/policy0/scaling_governor 2>/dev/null
                    echo 400000 > /sys/devices/system/cpu/cpufreq/policy6/scaling_min_freq 2>/dev/null
                    echo 1500000 > /sys/devices/system/cpu/cpufreq/policy6/scaling_max_freq 2>/dev/null
                    echo schedutil > /sys/devices/system/cpu/cpufreq/policy6/scaling_governor 2>/dev/null
                    chmod 666 /sys/devices/system/cpu/cpufreq/policy*/scaling_* 2>/dev/null
                """.trimIndent()
                ShellUtils.fastCmd(script)
            }
            4 -> {
                // Force Stage 4: All 8 Cores Full Turbo Unleashed (2.0GHz Little + 2.8GHz Big Cores)
                setClusterParking(false)
                val script = """
                    $unlockPerms
                    echo performance > /sys/devices/system/cpu/cpufreq/policy0/scaling_governor 2>/dev/null
                    echo performance > /sys/devices/system/cpu/cpufreq/policy6/scaling_governor 2>/dev/null
                    echo 2000000 > /sys/devices/system/cpu/cpufreq/policy0/scaling_max_freq 2>/dev/null
                    echo 2000000 > /sys/devices/system/cpu/cpufreq/policy0/scaling_min_freq 2>/dev/null
                    echo 2800000 > /sys/devices/system/cpu/cpufreq/policy6/scaling_max_freq 2>/dev/null
                    echo 2800000 > /sys/devices/system/cpu/cpufreq/policy6/scaling_min_freq 2>/dev/null
                    for c in 0 1 2 3 4 5; do
                        echo 2000000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
                        echo 2000000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                        echo performance > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_governor 2>/dev/null
                    done
                    for c in 6 7; do
                        echo 2800000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
                        echo 2800000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                        echo performance > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_governor 2>/dev/null
                    done
                    echo 1 > /sys/kernel/gpu/gpu_max_clock 2>/dev/null
                    echo 55 > /proc/sys/kernel/sched_upmigrate 2>/dev/null
                    echo 45 > /proc/sys/kernel/sched_downmigrate 2>/dev/null
                    chmod 666 /sys/devices/system/cpu/cpufreq/policy*/scaling_* 2>/dev/null
                """.trimIndent()
                ShellUtils.fastCmd(script)
            }
        }
    }

    /**
     * Rapid 250ms App-Switch & Launch Transition Boost:
     * Momentarily unlocks Little Cores to 1.4GHz for silky smooth 120fps gesture animations,
     * then gracefully settles back to the active mode's maximum (950MHz for Eco, 2.0GHz for Balanced/Daily)
     * keeping permissions open (chmod 666) so dynamic 650 <-> 950 EAS scaling continues seamlessly.
     */
    fun triggerAppSwitchBoost() {
        if (isVideoCallBoostActive || currentMode == "Streaming" || currentMode == "AI_Sleeping" ||
            ThermalManager.isCooldownActive || isPostBootTurboActive || AutoTweakService.isPerAppActive) return
        val isBatteryEco = currentMode == "AI_Eco650" || currentMode == "AI_Eco850" || currentMode == "AI_Eco950" || currentMode == "AI_EcoActive"
        if (isBatteryEco) {
            // In Battery Eco focus: do not inject arbitrary spikes on app-switch; stay strictly at active mode cap
            return
        }
        val expectedMode = currentMode
        val expectedStage = manualStageOverride
        val isEcoOrS1 = expectedStage == 1 || expectedStage == 10 || expectedStage == 11 ||
                        expectedStage == 12 || expectedStage == 13 ||
                        expectedMode == "Power Saver"
        val spikeFreq = if (isEcoOrS1) "950000" else "1400000"
        val baseFreq = when {
            expectedStage == 13 -> "480000"
            expectedStage == 12 -> "550000"
            expectedStage == 10 -> "850000"
            isEcoOrS1 -> "650000"
            else -> "2000000"
        }

        appSwitchBoostRunnable?.let { wakeupBoostHandler.removeCallbacks(it) }
        ShellUtils.fastCmd("chmod 666 /sys/devices/system/cpu/cpufreq/policy0/scaling_max_freq 2>/dev/null; echo $spikeFreq > /sys/devices/system/cpu/cpufreq/policy0/scaling_max_freq 2>/dev/null")

        val resetRunnable = Runnable {
            appSwitchBoostRunnable = null
            if (currentMode == "AI_Sleeping" || ThermalManager.isCooldownActive || isPostBootTurboActive ||
                isVideoCallBoostActive || AutoTweakService.isPerAppActive ||
                currentMode != expectedMode || manualStageOverride != expectedStage) {
                return@Runnable
            }
            ShellUtils.fastCmd("echo $baseFreq > /sys/devices/system/cpu/cpufreq/policy0/scaling_max_freq 2>/dev/null; chmod 666 /sys/devices/system/cpu/cpufreq/policy*/scaling_* 2>/dev/null")
        }
        appSwitchBoostRunnable = resetRunnable
        wakeupBoostHandler.postDelayed(resetRunnable, 250L)
    }

    @Volatile var isVideoCallBoostActive = false

    /**
     * Dedicated WhatsApp/VOIP Video Call & Camera Lock:
     * Locks 6 Little Cores strictly to 950MHz (0 frame drops, 0 stutter, fluid 30-60fps)
     * Keeps 2 Big Cores deeply sleeping at 400MHz (Zero heating / zero battery drain).
     * Overrides manual stage temporarily for the duration of the call.
     */
    fun applyVideoCallEcoLock() {
        isVideoCallBoostActive = true
        setClusterParking(true)
        val script = """
            chmod 666 /sys/devices/system/cpu/cpufreq/policy*/scaling_max_freq 2>/dev/null
            chmod 666 /sys/devices/system/cpu/cpufreq/policy*/scaling_min_freq 2>/dev/null
            echo 950000 > /sys/devices/system/cpu/cpufreq/policy0/scaling_max_freq 2>/dev/null
            echo 950000 > /sys/devices/system/cpu/cpufreq/policy0/scaling_min_freq 2>/dev/null
            for c in 0 1 2 3 4 5; do
                chmod 666 /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                chmod 666 /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
                echo 950000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                echo 950000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
                echo schedutil > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_governor 2>/dev/null
            done
            for c in 6 7; do
                chmod 666 /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                chmod 666 /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
                echo 400000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
                echo 400000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                echo powersave > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_governor 2>/dev/null
            done
            echo 400000 > /sys/devices/system/cpu/cpufreq/policy6/scaling_min_freq 2>/dev/null
            echo 400000 > /sys/devices/system/cpu/cpufreq/policy6/scaling_max_freq 2>/dev/null
            echo powersave > /sys/devices/system/cpu/cpufreq/policy6/scaling_governor 2>/dev/null
            echo 1000 > /sys/devices/system/cpu/cpufreq/policy0/schedutil/rate_limit_us 2>/dev/null
            echo 20000 > /sys/devices/system/cpu/cpufreq/policy6/schedutil/rate_limit_us 2>/dev/null
            chmod 666 /sys/devices/system/cpu/cpufreq/policy*/scaling_* 2>/dev/null
        """.trimIndent()
        ShellUtils.fastCmd(script)
        android.util.Log.d("TweakManager", "📹 Video Call Boost Applied -> 6 Little Cores LOCKED at 950MHz")
    }

    /**
     * Restores previous profile after Video Call finishes.
     */
    fun restorePreVideoCallState(context: Context) {
        isVideoCallBoostActive = false
        if (ThermalManager.isCooldownActive || isPostBootTurboActive) return
        if (AutoTweakService.isPerAppActive) {
            try {
                context.startService(Intent(context, AutoTweakService::class.java).apply {
                    action = "com.example.phonecontrol.ACTION_REAPPLY_AI"
                })
            } catch (_: Exception) {}
            return
        }
        val prefs = context.getSharedPreferences("prefs", Context.MODE_PRIVATE)
        val manualStage = prefs.getInt("manual_stage_override", 0)
        if (manualStage != 0) {
            manualStageOverride = manualStage
            applyRawStageScript(manualStage)
            return
        }
        val mode = prefs.getString("selected_mode", "rbBalance")
        when (mode) {
            "rbPowerSaver" -> applyGlobalMode("Power Saver")
            "rbPerformance" -> applyGlobalMode("Performance")
            "rbStreaming" -> applyGlobalMode("Streaming")
            "rbAutomatic" -> {
                val intentAi = Intent(context, AutoTweakService::class.java).apply {
                    action = "com.example.phonecontrol.ACTION_AI_TICK"
                    putExtra("load", 10)
                }
                try {
                    context.startService(intentAi)
                } catch (e: Exception) {
                    applyGlobalMode("AI_Daily")
                }
            }
            else -> applyGlobalMode("Balance")
        }
        android.util.Log.d("TweakManager", "📹 Video Call Boost Restored -> Profile re-applied")
    }

    /**
     * 4-Stage Progressive Dynamic Governor (Ladder EAS Scaling):
     * - Stage 1 (0-35%): 6 Little Cores 650MHz - 950MHz, 2 Big Cores 400MHz Sleep (Super Cool Eco)
     * - Stage 2 (35-70%): 6 Little Cores 1.25GHz - 2.0GHz, 2 Big Cores 400MHz Sleep (120Hz Pure 6-Core Fluid)
     * - Stage 3 (70-90%): 6 Little Cores 2.0GHz, 2 Big Cores 1.5GHz (Balanced Dual-Cluster)
     * - Stage 4 (>90% / Gaming): All 8 Cores Turbo (2.0GHz + 2.8GHz Full Power)
     */
    fun applyAsymmetricCpuFreqTuning(mode: String) {
        if (manualStageOverride != 0) {
            // Respect Test Lab Lock 100%!
            applyRawStageScript(manualStageOverride)
            return
        }

        when (mode) {
            "power" -> {
                // Power Saver / Eco: Pure 650MHz Base Floor (Ice Cold Idle & UI Navigation, Big Cores Sleeping at 400MHz)
                setClusterParking(true)
                val script = """
                    chmod 666 /sys/devices/system/cpu/cpufreq/policy*/scaling_* /sys/devices/system/cpu/cpu*/cpufreq/scaling_* 2>/dev/null
                    for c in 0 1 2 3 4 5; do
                        chmod 666 /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                        chmod 666 /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
                        echo 650000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
                        echo 650000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                        echo schedutil > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_governor 2>/dev/null
                    done
                    for c in 6 7; do
                        chmod 666 /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                        chmod 666 /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
                        echo 400000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
                        echo 400000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                        echo powersave > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_governor 2>/dev/null
                    done
                    echo 650000 > /sys/devices/system/cpu/cpufreq/policy0/scaling_min_freq 2>/dev/null
                    echo 650000 > /sys/devices/system/cpu/cpufreq/policy0/scaling_max_freq 2>/dev/null
                    echo schedutil > /sys/devices/system/cpu/cpufreq/policy0/scaling_governor 2>/dev/null
                    echo 400000 > /sys/devices/system/cpu/cpufreq/policy6/scaling_min_freq 2>/dev/null
                    echo 400000 > /sys/devices/system/cpu/cpufreq/policy6/scaling_max_freq 2>/dev/null
                    echo powersave > /sys/devices/system/cpu/cpufreq/policy6/scaling_governor 2>/dev/null
                    echo 1000 > /sys/devices/system/cpu/cpufreq/policy0/schedutil/rate_limit_us 2>/dev/null
                    echo 20000 > /sys/devices/system/cpu/cpufreq/policy6/schedutil/rate_limit_us 2>/dev/null
                    chmod 666 /sys/devices/system/cpu/cpufreq/policy*/scaling_* 2>/dev/null
                """.trimIndent()
                ShellUtils.fastCmd(script)
            }
            "eco850" -> {
                // Eco 850: 6 Little Cores 650MHz - 850MHz Dynamic, 2 Big Cores Sleeping at 400MHz
                setClusterParking(true)
                val script = """
                    chmod 666 /sys/devices/system/cpu/cpufreq/policy*/scaling_* /sys/devices/system/cpu/cpu*/cpufreq/scaling_* 2>/dev/null
                    for c in 0 1 2 3 4 5; do
                        chmod 666 /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                        chmod 666 /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
                        echo 650000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
                        echo 850000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                        echo schedutil > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_governor 2>/dev/null
                    done
                    for c in 6 7; do
                        chmod 666 /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                        chmod 666 /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
                        echo 400000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
                        echo 400000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                        echo powersave > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_governor 2>/dev/null
                    done
                    echo 650000 > /sys/devices/system/cpu/cpufreq/policy0/scaling_min_freq 2>/dev/null
                    echo 850000 > /sys/devices/system/cpu/cpufreq/policy0/scaling_max_freq 2>/dev/null
                    echo schedutil > /sys/devices/system/cpu/cpufreq/policy0/scaling_governor 2>/dev/null
                    echo 400000 > /sys/devices/system/cpu/cpufreq/policy6/scaling_min_freq 2>/dev/null
                    echo 400000 > /sys/devices/system/cpu/cpufreq/policy6/scaling_max_freq 2>/dev/null
                    echo powersave > /sys/devices/system/cpu/cpufreq/policy6/scaling_governor 2>/dev/null
                    chmod 666 /sys/devices/system/cpu/cpufreq/policy*/scaling_* 2>/dev/null
                """.trimIndent()
                ShellUtils.fastCmd(script)
            }
            "eco950" -> {
                // Eco 950: 6 Little Cores 650MHz - 950MHz Dynamic, 2 Big Cores Sleeping at 400MHz
                setClusterParking(true)
                val script = """
                    chmod 666 /sys/devices/system/cpu/cpufreq/policy*/scaling_* /sys/devices/system/cpu/cpu*/cpufreq/scaling_* 2>/dev/null
                    for c in 0 1 2 3 4 5; do
                        chmod 666 /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                        chmod 666 /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
                        echo 650000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
                        echo 950000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                        echo schedutil > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_governor 2>/dev/null
                    done
                    for c in 6 7; do
                        chmod 666 /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                        chmod 666 /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
                        echo 400000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
                        echo 400000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                        echo powersave > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_governor 2>/dev/null
                    done
                    echo 650000 > /sys/devices/system/cpu/cpufreq/policy0/scaling_min_freq 2>/dev/null
                    echo 950000 > /sys/devices/system/cpu/cpufreq/policy0/scaling_max_freq 2>/dev/null
                    echo schedutil > /sys/devices/system/cpu/cpufreq/policy0/scaling_governor 2>/dev/null
                    echo 400000 > /sys/devices/system/cpu/cpufreq/policy6/scaling_min_freq 2>/dev/null
                    echo 400000 > /sys/devices/system/cpu/cpufreq/policy6/scaling_max_freq 2>/dev/null
                    echo powersave > /sys/devices/system/cpu/cpufreq/policy6/scaling_governor 2>/dev/null
                    chmod 666 /sys/devices/system/cpu/cpufreq/policy*/scaling_* 2>/dev/null
                """.trimIndent()
                ShellUtils.fastCmd(script)
            }
            "streaming", "stream" -> {
                // Streaming Mode (Media Eco Dynamic Profile):
                // - 6 Little Cores: Dynamic 650MHz to 1200MHz via schedutil.
                // - 2 Big Cores: Deeply sleeping at 400MHz powersave.
                setClusterParking(true)
                val script = """
                    chmod 666 /sys/devices/system/cpu/cpufreq/policy*/scaling_* /sys/devices/system/cpu/cpu*/cpufreq/scaling_* 2>/dev/null
                    for c in 0 1 2 3 4 5; do
                        chmod 666 /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                        chmod 666 /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
                        echo 650000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
                        echo 1200000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                        echo schedutil > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_governor 2>/dev/null
                    done
                    for c in 6 7; do
                        chmod 666 /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                        chmod 666 /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
                        echo 400000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
                        echo 400000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                        echo powersave > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_governor 2>/dev/null
                    done
                    echo 650000 > /sys/devices/system/cpu/cpufreq/policy0/scaling_min_freq 2>/dev/null
                    echo 1200000 > /sys/devices/system/cpu/cpufreq/policy0/scaling_max_freq 2>/dev/null
                    echo schedutil > /sys/devices/system/cpu/cpufreq/policy0/scaling_governor 2>/dev/null
                    echo 400000 > /sys/devices/system/cpu/cpufreq/policy6/scaling_min_freq 2>/dev/null
                    echo 400000 > /sys/devices/system/cpu/cpufreq/policy6/scaling_max_freq 2>/dev/null
                    echo powersave > /sys/devices/system/cpu/cpufreq/policy6/scaling_governor 2>/dev/null
                    echo 1000 > /sys/devices/system/cpu/cpufreq/policy0/schedutil/rate_limit_us 2>/dev/null
                    echo 20000 > /sys/devices/system/cpu/cpufreq/policy6/schedutil/rate_limit_us 2>/dev/null
                    chmod 666 /sys/devices/system/cpu/cpufreq/policy*/scaling_* 2>/dev/null
                """.trimIndent()
                ShellUtils.fastCmd(script)
            }
            "balance" -> {
                // Stage 2 Pure 6-Core Fluid: 6 Little Cores 650MHz - 2.0GHz, 2 Big Cores LOCKED at 400MHz Sleep!
                setClusterParking(true)
                val script = """
                    chmod 666 /sys/devices/system/cpu/cpufreq/policy*/scaling_* /sys/devices/system/cpu/cpu*/cpufreq/scaling_* 2>/dev/null
                    for c in 0 1 2 3 4 5; do
                        chmod 666 /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                        chmod 666 /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
                        echo 650000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
                        echo 2000000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                        echo schedutil > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_governor 2>/dev/null
                    done
                    for c in 6 7; do
                        chmod 666 /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                        chmod 666 /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
                        echo 400000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
                        echo 400000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                        echo powersave > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_governor 2>/dev/null
                    done
                    echo 650000 > /sys/devices/system/cpu/cpufreq/policy0/scaling_min_freq 2>/dev/null
                    echo 2000000 > /sys/devices/system/cpu/cpufreq/policy0/scaling_max_freq 2>/dev/null
                    echo schedutil > /sys/devices/system/cpu/cpufreq/policy0/scaling_governor 2>/dev/null
                    echo 400000 > /sys/devices/system/cpu/cpufreq/policy6/scaling_min_freq 2>/dev/null
                    echo 400000 > /sys/devices/system/cpu/cpufreq/policy6/scaling_max_freq 2>/dev/null
                    echo powersave > /sys/devices/system/cpu/cpufreq/policy6/scaling_governor 2>/dev/null
                    echo 1000 > /sys/devices/system/cpu/cpufreq/policy0/schedutil/rate_limit_us 2>/dev/null
                    echo 20000 > /sys/devices/system/cpu/cpufreq/policy6/schedutil/rate_limit_us 2>/dev/null
                    chmod 666 /sys/devices/system/cpu/cpufreq/policy*/scaling_* 2>/dev/null
                """.trimIndent()
                ShellUtils.fastCmd(script)
            }
            "boost" -> {
                // Stage 3 Dual-Cluster Balanced Compute: 6 Little Cores 2.0GHz, 2 Big Cores 1.5GHz
                setClusterParking(false)
                val script = """
                    chmod 666 /sys/devices/system/cpu/cpufreq/policy*/scaling_* /sys/devices/system/cpu/cpu*/cpufreq/scaling_* 2>/dev/null
                    for c in 0 1 2 3 4 5; do
                        chmod 666 /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                        chmod 666 /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
                        echo 650000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
                        echo 2000000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                        echo schedutil > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_governor 2>/dev/null
                    done
                    for c in 6 7; do
                        chmod 666 /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                        chmod 666 /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
                        echo 400000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
                        echo 1500000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                        echo schedutil > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_governor 2>/dev/null
                    done
                    echo 650000 > /sys/devices/system/cpu/cpufreq/policy0/scaling_min_freq 2>/dev/null
                    echo 2000000 > /sys/devices/system/cpu/cpufreq/policy0/scaling_max_freq 2>/dev/null
                    echo 400000 > /sys/devices/system/cpu/cpufreq/policy6/scaling_min_freq 2>/dev/null
                    echo 1500000 > /sys/devices/system/cpu/cpufreq/policy6/scaling_max_freq 2>/dev/null
                    echo 400000 > /sys/devices/system/cpu/cpufreq/policy7/scaling_min_freq 2>/dev/null
                    echo 1500000 > /sys/devices/system/cpu/cpufreq/policy7/scaling_max_freq 2>/dev/null
                    echo 1000 > /sys/devices/system/cpu/cpufreq/policy0/schedutil/rate_limit_us 2>/dev/null
                    echo 15000 > /sys/devices/system/cpu/cpufreq/policy6/schedutil/rate_limit_us 2>/dev/null
                    chmod 666 /sys/devices/system/cpu/cpufreq/policy*/scaling_* 2>/dev/null
                """.trimIndent()
                ShellUtils.fastCmd(script)
            }
            "perf" -> {
                // Stage 4 Extreme Full Turbo (Gaming & Benchmarks):
                setClusterParking(false)
                val script = """
                    chmod 666 /sys/devices/system/cpu/cpufreq/policy*/scaling_* /sys/devices/system/cpu/cpu*/cpufreq/scaling_* 2>/dev/null
                    for p in /sys/devices/system/cpu/cpufreq/policy*; do
                        max_f=$(cat "${'$'}p/cpuinfo_max_freq" 2>/dev/null)
                        [ -n "${'$'}max_f" ] && echo "${'$'}max_f" > "${'$'}p/scaling_max_freq" 2>/dev/null
                        echo performance > "${'$'}p/scaling_governor" 2>/dev/null
                    done
                    for c in 0 1 2 3 4 5 6 7; do
                        max_f=$(cat /sys/devices/system/cpu/cpu${'$'}c/cpufreq/cpuinfo_max_freq 2>/dev/null)
                        [ -n "${'$'}max_f" ] && echo "${'$'}max_f" > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                    done
                    echo 60 > /proc/sys/kernel/sched_upmigrate 2>/dev/null
                """.trimIndent()
                ShellUtils.fastCmd(script)
            }
        }
    }

    /**
     * Dedicated Screen-Off Zero-Drain Sleep Mode (Strict 480MHz Hardware Minimum, GPU Sleep)
     */
    fun applyScreenOffSleep() {
        wakeupBoostRunnable?.let {
            wakeupBoostHandler.removeCallbacks(it)
            wakeupBoostRunnable = null
        }
        appSwitchBoostRunnable?.let {
            wakeupBoostHandler.removeCallbacks(it)
            appSwitchBoostRunnable = null
        }

        val script = """
            for c in 0 1 2 3 4 5; do
                echo 480000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
                echo 480000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                echo schedutil > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_governor 2>/dev/null
            done
            for c in 6 7; do
                echo 400000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_min_freq 2>/dev/null
                echo 400000 > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_max_freq 2>/dev/null
                echo powersave > /sys/devices/system/cpu/cpu${'$'}c/cpufreq/scaling_governor 2>/dev/null
            done
            echo 480000 > /sys/devices/system/cpu/cpufreq/policy0/scaling_min_freq 2>/dev/null
            echo 480000 > /sys/devices/system/cpu/cpufreq/policy0/scaling_max_freq 2>/dev/null
            echo 400000 > /sys/devices/system/cpu/cpufreq/policy6/scaling_min_freq 2>/dev/null
            echo 400000 > /sys/devices/system/cpu/cpufreq/policy6/scaling_max_freq 2>/dev/null
            echo powersave > /sys/devices/system/cpu/cpufreq/policy6/scaling_governor 2>/dev/null
            echo 0 > /sys/module/ged/parameters/boost_gpu_enable 2>/dev/null
        """.trimIndent()
        ShellUtils.fastCmd(script)
    }

    /**
     * Temporary Manual Stage Override Lab:
     * 1 = S1 Option A: 6 Cores Capped 950MHz, 2 Big Cores 400MHz (Balanced Eco)
     * 10 = S1 Option B: 6 Cores Capped 850MHz, 2 Big Cores 400MHz (Extreme Eco)
     * 11 = S1 Option C: 6 Cores Capped 650MHz, 2 Big Cores 400MHz (Ultra Super Eco)
     * 12 = S1 Option D: 6 Cores Capped 550MHz, 2 Big Cores 400MHz (Deep Eco)
     * 13 = S1 Option E: 6 Cores Capped 480MHz, 2 Big Cores 400MHz (Hardware Min Floor)
     * 2 = Force Stage 2: 6 Cores Max 2.0GHz, 2 Big Cores 400MHz (120Hz Fluid 6-Cores Only)
     * 3 = Force Stage 3: 6 Cores 2.0GHz, 2 Big Cores 1.5GHz (Balanced Dual-Cluster)
     * 4 = Force Stage 4: 8 Cores Full Turbo 2.0GHz + 2.8GHz (Extreme Max Gaming)
     * 0 = Reset to Auto (AI Dynamic Ladder)
     */
    fun forceStageOverride(context: Context, stage: Int) {
        val prefs = context.getSharedPreferences("prefs", Context.MODE_PRIVATE)
        prefs.edit().putInt("manual_stage_override", stage).apply()
        manualStageOverride = stage

        if (stage != 0) {
            applyRawStageScript(stage)
        } else {
            val savedMode = prefs.getString("selected_mode", "rbAutomatic")
            if (savedMode == "rbPowerSaver") {
                applyAsymmetricCpuFreqTuning("power")
            } else if (savedMode == "rbPerformance") {
                applyAsymmetricCpuFreqTuning("perf")
            } else if (savedMode == "rbStreaming") {
                applyStreaming()
            } else if (savedMode == "rbAutomatic") {
                context.startService(Intent(context, AutoTweakService::class.java))
            } else {
                applyAsymmetricCpuFreqTuning("balance")
            }
        }

        // Keep QS Tile in 100% sync
        ModeControlTileService.updateTile(context)

        // Broadcast UI update to all open activities
        val updateIntent = Intent("com.example.phonecontrol.UPDATE_UI").apply {
            setPackage(context.packageName)
        }
        context.sendBroadcast(updateIntent)
    }

    /**
     * 1. GPU Power & Frequency Profiles
     */
    fun applyGpuTuning(mode: String) {
        when (mode) {
            "perf" -> {
                ShellUtils.fastCmd(
                    "if [ -d /sys/module/ged/parameters ]; then " +
                    "echo 1 > /sys/module/ged/parameters/boost_gpu_enable 2>/dev/null; " +
                    "echo 1 > /sys/module/ged/parameters/ged_boost_enable 2>/dev/null; " +
                    "echo 1 > /sys/module/ged/parameters/ged_smart_boost 2>/dev/null; " +
                    "else " +
                    "[ -e /sys/kernel/gpu/gpu_max_clock ] && echo 1 > /sys/kernel/gpu/gpu_max_clock 2>/dev/null; " +
                    "[ -e /sys/class/kgsl/kgsl-3d0/devfreq/governor ] && echo performance > /sys/class/kgsl/kgsl-3d0/devfreq/governor 2>/dev/null; " +
                    "[ -e /sys/class/kgsl/kgsl-3d0/bus_split ] && echo 0 > /sys/class/kgsl/kgsl-3d0/bus_split 2>/dev/null; " +
                    "fi"
                )
            }
            "power" -> {
                ShellUtils.fastCmd(
                    "if [ -d /sys/module/ged/parameters ]; then " +
                    "echo 0 > /sys/module/ged/parameters/boost_gpu_enable 2>/dev/null; " +
                    "echo 0 > /sys/module/ged/parameters/ged_boost_enable 2>/dev/null; " +
                    "echo 0 > /sys/module/ged/parameters/ged_smart_boost 2>/dev/null; " +
                    "echo 1 > /sys/module/ged/parameters/gpu_dvfs_enable 2>/dev/null; " +
                    "else " +
                    "[ -e /sys/kernel/gpu/gpu_max_clock ] && echo 0 > /sys/kernel/gpu/gpu_max_clock 2>/dev/null; " +
                    "[ -e /sys/class/kgsl/kgsl-3d0/devfreq/governor ] && echo simple_ondemand > /sys/class/kgsl/kgsl-3d0/devfreq/governor 2>/dev/null; " +
                    "fi"
                )
            }
            else -> {
                ShellUtils.fastCmd(
                    "if [ -d /sys/module/ged/parameters ]; then " +
                    "echo 0 > /sys/module/ged/parameters/boost_gpu_enable 2>/dev/null; " +
                    "echo 0 > /sys/module/ged/parameters/ged_boost_enable 2>/dev/null; " +
                    "echo 1 > /sys/module/ged/parameters/ged_smart_boost 2>/dev/null; " +
                    "echo 1 > /sys/module/ged/parameters/gpu_dvfs_enable 2>/dev/null; " +
                    "else " +
                    "[ -e /sys/class/kgsl/kgsl-3d0/devfreq/governor ] && echo simple_ondemand > /sys/class/kgsl/kgsl-3d0/devfreq/governor 2>/dev/null; " +
                    "fi"
                )
            }
        }
    }

    /**
     * 2. Entropy Engine (UI Responsiveness)
     */
    fun applyEntropyTuning(boost: Boolean) {
        if (boost) {
            ShellUtils.fastCmd("echo 256 > /proc/sys/kernel/random/read_wakeup_threshold 2>/dev/null")
            ShellUtils.fastCmd("echo 512 > /proc/sys/kernel/random/write_wakeup_threshold 2>/dev/null")
        } else {
            ShellUtils.fastCmd("echo 64 > /proc/sys/kernel/random/read_wakeup_threshold 2>/dev/null")
            ShellUtils.fastCmd("echo 128 > /proc/sys/kernel/random/write_wakeup_threshold 2>/dev/null")
        }
    }

    /**
     * 3. Kernel Wakelock Blocker
     * Prevents non-essential hardware drivers from waking the device.
     * Preserves Wi-Fi/Radio wakelocks (wlan_rx_wake, etc.) to guarantee 0ms instant push notifications (WhatsApp, Telegram, FCM).
     */
    fun applyWakelockBlocker(enabled: Boolean) {
        val list = listOf(
            "sensor_ind", "msm_fastrpc_wakelock", "IPA_WS"
        )
        for (wl in list) {
            if (enabled) {
                ShellUtils.fastCmd("echo $wl > /sys/power/wake_unlock 2>/dev/null")
            }
        }
        
        // MTK specific deep idle
        if (enabled) {
            ShellUtils.fastCmd("echo 1 > /sys/kernel/debug/cpuidle/mtk_cpuidle_en 2>/dev/null")
        }
    }

    /**
     * Dedicated Temporary Wakeup Boost on Screen-On / Unlock (3.5 Seconds MediaTek GED & Schedutil Ramp)
     * Auto-resets back to normal schedutil GPU behavior after 3.5 seconds.
     */
    fun triggerTemporaryWakeupBoost() {
        wakeupBoostRunnable?.let { wakeupBoostHandler.removeCallbacks(it) }

        val batch = listOf(
            "for i in 0 1 2 3 4 5 6 7; do echo 1 > /sys/devices/system/cpu/cpu\$i/online 2>/dev/null; done",
            "echo 1 > /sys/module/ged/parameters/boost_gpu_enable 2>/dev/null",
            "echo 1 > /sys/module/ged/parameters/ged_boost_enable 2>/dev/null",
            "echo 1 > /sys/module/ged/parameters/ged_smart_boost 2>/dev/null",
            "echo 0 > /sys/devices/system/cpu/cpufreq/policy0/schedutil/rate_limit_us 2>/dev/null",
            "settings put global window_animation_scale 0.5 2>/dev/null",
            "settings put global transition_animation_scale 0.5 2>/dev/null",
            "settings put global animator_duration_scale 0.5 2>/dev/null"
        )
        ShellUtils.fastBatchCmd(batch)

        // Schedule auto-reset after 3.5 seconds
        val resetRunnable = Runnable {
            val resetBatch = listOf(
                "echo 0 > /sys/module/ged/parameters/boost_gpu_enable 2>/dev/null",
                "echo 1000 > /sys/devices/system/cpu/cpufreq/policy0/schedutil/rate_limit_us 2>/dev/null"
            )
            ShellUtils.fastBatchCmd(resetBatch)
            Log.d("TweakManager", "⚡ Wakeup GPU Boost finished (3.5s) -> Reset to normal schedutil GPU")
        }
        wakeupBoostRunnable = resetRunnable
        wakeupBoostHandler.postDelayed(resetRunnable, 3500L)
    }

    /**
     * 1. CPU & EAS Tuning
     * Adjusts scheduling latencies and strict migration thresholds.
     */
    fun applyCpuTuning(mode: String) {
        val latency = when(mode) {
            "perf" -> "3000000" // 3ms
            "power" -> "5000000" // 5ms (fluid & responsive 120Hz/60Hz without ANR)
            else -> "4000000" // 4ms (balanced fluid response)
        }
        
        ShellUtils.fastCmd("echo $latency > /proc/sys/kernel/sched_latency_ns 2>/dev/null")
        ShellUtils.fastCmd("echo 1 > /proc/sys/kernel/sched_autogroup_enabled 2>/dev/null")
        
        when (mode) {
            "perf" -> {
                ShellUtils.fastCmd("echo 55 > /proc/sys/kernel/sched_upmigrate 2>/dev/null")
                ShellUtils.fastCmd("echo 45 > /proc/sys/kernel/sched_downmigrate 2>/dev/null")
            }
            "power" -> {
                // Strict 90% load barrier on Little Cores before Big cores wake up
                ShellUtils.fastCmd("echo 90 > /proc/sys/kernel/sched_upmigrate 2>/dev/null")
                ShellUtils.fastCmd("echo 75 > /proc/sys/kernel/sched_downmigrate 2>/dev/null")
            }
            else -> {
                // Strict 85% load barrier on Little Cores before Big cores wake up
                ShellUtils.fastCmd("echo 85 > /proc/sys/kernel/sched_upmigrate 2>/dev/null")
                ShellUtils.fastCmd("echo 70 > /proc/sys/kernel/sched_downmigrate 2>/dev/null")
            }
        }
    }

    /**
     * 2. I/O Storage & Latency Optimizer
     * Adjusts read-ahead and I/O scheduler properties.
     */
    fun applyIoOptimization(mode: String) {
        val readAhead = when(mode) {
            "perf" -> "2048"
            "power" -> "512"
            else -> "512"
        }
        
        // Apply to internal storage blocks
        val storageBlocks = listOf("sda", "sdb", "sdc", "mmcblk0", "dm-0")
        for (block in storageBlocks) {
            ShellUtils.fastCmd("echo $readAhead > /sys/block/$block/queue/read_ahead_kb 2>/dev/null")
            ShellUtils.fastCmd("echo 0 > /sys/block/$block/queue/add_random 2>/dev/null")
            ShellUtils.fastCmd("echo 1 > /sys/block/$block/queue/nomerges 2>/dev/null")
        }
    }

    /**
     * 3. Advanced LMK Tuning
     * Profile based tuning for Android's Low Memory Killer.
     */
    fun applyLmkTuning(profile: String) {
        val minFree = when (profile) {
            "rbProfileMultitasking" -> "18432,23040,27648,32256,55296,80640"
            "rbProfilePerformance" -> "15360,19200,23040,26880,34560,46080"
            else -> "18432,23040,27648,32256,36864,46080" // Balanced
        }
        ShellUtils.fastCmd("echo $minFree > /sys/module/lowmemorykiller/parameters/minfree 2>/dev/null")
    }

    /**
     * 4. Preventive Thermal & VM Guard
     * Reduces background disk writes to save battery and keep phone cool.
     */
    fun applyVmGuard(enabled: Boolean) {
        if (enabled) {
            ShellUtils.fastCmd("sysctl -w vm.dirty_ratio=20")
            ShellUtils.fastCmd("sysctl -w vm.dirty_background_ratio=10")
            ShellUtils.fastCmd("sysctl -w vm.vfs_cache_pressure=100")
        } else {
            ShellUtils.fastCmd("sysctl -w vm.dirty_ratio=40")
            ShellUtils.fastCmd("sysctl -w vm.dirty_background_ratio=20")
            ShellUtils.fastCmd("sysctl -w vm.vfs_cache_pressure=50")
        }
    }

    fun setSilentSystem(enabled: Boolean) {
        if (enabled) {
            ShellUtils.fastCmd("stop logd")
            ShellUtils.fastCmd("stop logd-reinit")
            ShellUtils.fastCmd("setprop ctl.stop logd")
            // Suppress Kernel Logging
            ShellUtils.fastCmd("echo 0 > /proc/sys/kernel/printk 2>/dev/null")
        } else {
            ShellUtils.fastCmd("start logd")
            ShellUtils.fastCmd("setprop ctl.start logd")
            ShellUtils.fastCmd("echo 7 > /proc/sys/kernel/printk 2>/dev/null")
        }
    }

    /**
     * 5. Location (GPS) Control with State Preservation
     */
    fun getLocationMode(context: Context): Int {
        return try {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as? android.location.LocationManager
            if (lm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                if (lm.isLocationEnabled) 3 else 0
            } else {
                @Suppress("DEPRECATION")
                android.provider.Settings.Secure.getInt(context.contentResolver, android.provider.Settings.Secure.LOCATION_MODE, 0)
            }
        } catch (e: Exception) {
            0
        }
    }

    fun setLocationMode(mode: Int) {
        val enabled = mode != 0
        ShellUtils.fastCmd("cmd location set-location-enabled $enabled 2>/dev/null || settings put secure location_mode $mode")
    }

    fun setLocationEnabled(enabled: Boolean) {
        val mode = if (enabled) 3 else 0
        setLocationMode(mode)
    }

    fun applyAutoRamMode(mode: String) {
        when (mode) {
            "power", "Power Saver", "Saver" -> {
                ShellUtils.fastCmd("sysctl -w vm.swappiness=60 2>/dev/null")
                ShellUtils.fastCmd("sysctl -w vm.vfs_cache_pressure=100 2>/dev/null")
                ShellUtils.fastCmd("sysctl -w vm.dirty_ratio=20 2>/dev/null")
                applyLmkTuning("rbProfileBalance")
            }
            "streaming", "Streaming", "Stream" -> {
                ShellUtils.fastCmd("sysctl -w vm.swappiness=80 2>/dev/null")
                ShellUtils.fastCmd("sysctl -w vm.vfs_cache_pressure=80 2>/dev/null")
                ShellUtils.fastCmd("sysctl -w vm.dirty_ratio=20 2>/dev/null")
                applyLmkTuning("rbProfileBalance")
            }
            "perf", "Performance", "Perf", "Game Turbo" -> {
                compactZram()
                ShellUtils.fastCmd("sysctl -w vm.swappiness=30 2>/dev/null")
                ShellUtils.fastCmd("sysctl -w vm.vfs_cache_pressure=150 2>/dev/null")
                ShellUtils.fastCmd("sysctl -w vm.dirty_ratio=10 2>/dev/null")
                applyLmkTuning("rbProfilePerformance")
            }
            "multitasking" -> {
                compactZram()
                ShellUtils.fastCmd("sysctl -w vm.swappiness=160 2>/dev/null")
                ShellUtils.fastCmd("sysctl -w vm.vfs_cache_pressure=50 2>/dev/null")
                ShellUtils.fastCmd("sysctl -w vm.dirty_ratio=40 2>/dev/null")
                applyLmkTuning("rbProfileMultitasking")
            }
            else -> { // Balance / Daily
                ShellUtils.fastCmd("sysctl -w vm.swappiness=100 2>/dev/null")
                ShellUtils.fastCmd("sysctl -w vm.vfs_cache_pressure=100 2>/dev/null")
                ShellUtils.fastCmd("sysctl -w vm.dirty_ratio=20 2>/dev/null")
                applyLmkTuning("rbProfileBalance")
            }
        }
        Log.d("TweakManager", "🧠 Auto Dynamic RAM Profile Applied for: $mode")
    }

    fun compactZram(): Long {
        val parseMemUsed: () -> Long = {
            val stat = ShellUtils.runAsRoot("cat /sys/block/zram0/mm_stat 2>/dev/null").output.trim()
            val tokens = stat.split("\\s+".toRegex())
            tokens.getOrNull(2)?.toLongOrNull() ?: 0L
        }
        val beforeBytes = parseMemUsed()
        ShellUtils.runAsRoot("echo 1 > /sys/block/zram0/compact 2>/dev/null")
        val afterBytes = parseMemUsed()
        val freed = if (beforeBytes > afterBytes) beforeBytes - afterBytes else 0L
        Log.d("TweakManager", "🧹 ZRAM Compaction: Before=${beforeBytes / 1024}KB, After=${afterBytes / 1024}KB, Reclaimed=${freed / 1024}KB")
        return freed
    }

    private fun resolveZramAlg(algorithm: String): String = when (algorithm.lowercase()) {
        "zstd" -> "zstd"
        "lzo-rle" -> "lzo-rle"
        "lzo" -> "lzo"
        else -> "lz4"
    }

    private fun reconfigureZram(targetSize: String?, targetAlgorithm: String?): Boolean {
        val currentSize = ShellUtils.runAsRoot("cat /sys/block/zram0/disksize 2>/dev/null").output.trim()
        val currentAlg = ShellUtils.runAsRoot("cat /sys/block/zram0/comp_algorithm 2>/dev/null").output.trim()
        val desiredSize = targetSize ?: currentSize
        val needResize = desiredSize.isNotBlank() && currentSize != desiredSize
        val needAlg = targetAlgorithm != null && !currentAlg.contains("[$targetAlgorithm]")

        if (!needResize && !needAlg) {
            return targetAlgorithm == null || currentAlg.contains("[$targetAlgorithm]")
        }

        val usedBytes = ShellUtils.runAsRoot("cat /sys/block/zram0/mem_used_total 2>/dev/null").output.trim().toLongOrNull() ?: 0L
        if (usedBytes >= 300 * 1024 * 1024) {
            Log.w("TweakManager", "⚠️ ZRAM has ${usedBytes / 1024 / 1024}MB active swap in use. Skipping live swapoff to avoid system freeze.")
            return false
        }

        val swapOffRes = ShellUtils.runAsRoot("if grep -q '/dev/block/zram0' /proc/swaps 2>/dev/null; then swapoff /dev/block/zram0; fi")
        if (!swapOffRes.isSuccess) {
            Log.e("TweakManager", "ZRAM swapoff failed (${swapOffRes.exitCode}): ${swapOffRes.output}")
            return false
        }

        val resetRes = ShellUtils.runAsRoot("echo 1 > /sys/block/zram0/reset")
        if (!resetRes.isSuccess) {
            Log.e("TweakManager", "ZRAM reset failed (${resetRes.exitCode}): ${resetRes.output}")
        }

        var algOk = true
        if (needAlg && targetAlgorithm != null) {
            val algRes = ShellUtils.runAsRoot("echo $targetAlgorithm > /sys/block/zram0/comp_algorithm")
            if (!algRes.isSuccess) {
                Log.w("TweakManager", "ZRAM comp_algorithm '$targetAlgorithm' failed (${algRes.exitCode}): ${algRes.output}")
                algOk = false
            }
        }

        if (desiredSize.isNotBlank() && desiredSize != "0") {
            val sizeRes = ShellUtils.runAsRoot("echo $desiredSize > /sys/block/zram0/disksize")
            if (!sizeRes.isSuccess) {
                Log.e("TweakManager", "ZRAM disksize $desiredSize failed (${sizeRes.exitCode}): ${sizeRes.output}")
                return false
            }
            val mkswapRes = ShellUtils.runAsRoot("mkswap /dev/block/zram0")
            if (!mkswapRes.isSuccess) {
                Log.e("TweakManager", "ZRAM mkswap failed (${mkswapRes.exitCode}): ${mkswapRes.output}")
                return false
            }
            val swaponRes = ShellUtils.runAsRoot("swapon /dev/block/zram0")
            if (!swaponRes.isSuccess) {
                Log.e("TweakManager", "ZRAM swapon failed (${swaponRes.exitCode}): ${swaponRes.output}")
                return false
            }
        }

        if (targetAlgorithm != null) {
            val active = ShellUtils.runAsRoot("cat /sys/block/zram0/comp_algorithm 2>/dev/null").output.trim()
            Log.d("TweakManager", "⚡ ZRAM Comp Algorithm requested: $targetAlgorithm, Kernel active: $active")
            return algOk && active.contains("[$targetAlgorithm]")
        }
        return true
    }

    fun applyZramAlgorithm(algorithm: String): Boolean {
        return reconfigureZram(targetSize = null, targetAlgorithm = resolveZramAlg(algorithm))
    }

    fun applyRamSettings(zramKey: String, profileKey: String, algorithm: String = "lz4") {
        val size = when (zramKey) {
            "rbZramOff" -> "0"
            "rbZram2G" -> "2147483648"
            "rbZram4G" -> "4294967296"
            "rbZram8G" -> "8589934592"
            else -> "4294967296"
        }

        // 1. Apply Kernel VM Profiles via centralized method
        applyLmkTuning(profileKey)
        
        when (profileKey) {
            "rbProfileBalance" -> {
                ShellUtils.fastCmd("sysctl -w vm.swappiness=100")
                ShellUtils.fastCmd("sysctl -w vm.vfs_cache_pressure=100")
                ShellUtils.fastCmd("sysctl -w vm.dirty_ratio=20")
            }
            "rbProfileMultitasking" -> {
                ShellUtils.fastCmd("sysctl -w vm.swappiness=160")
                ShellUtils.fastCmd("sysctl -w vm.vfs_cache_pressure=50")
                ShellUtils.fastCmd("sysctl -w vm.dirty_ratio=40")
            }
            "rbProfilePerformance" -> {
                ShellUtils.fastCmd("sysctl -w vm.swappiness=30")
                ShellUtils.fastCmd("sysctl -w vm.vfs_cache_pressure=150")
                ShellUtils.fastCmd("sysctl -w vm.dirty_ratio=10")
            }
        }

        // 2. Compact ZRAM memory blocks synchronously to defragment before swapoff/reconfigure
        compactZram()

        // 3. Reconfigure algorithm and size atomically (swapoff -> reset -> comp_algorithm -> disksize -> mkswap -> swapon)
        reconfigureZram(targetSize = size, targetAlgorithm = resolveZramAlg(algorithm))
    }

    fun applyNetworkSettings(dnsKey: String, tcpEnabled: Boolean, lowLatencyEnabled: Boolean) {
        val dnsHost = when (dnsKey) {
            "rbDnsGoogle" -> "dns.google"
            "rbDnsCloudflare" -> "1dot1dot1dot1.cloudflare-dns.com"
            else -> ""
        }
        if (dnsHost.isNotEmpty()) {
            ShellUtils.fastCmd("settings put global private_dns_mode hostname")
            ShellUtils.fastCmd("settings put global private_dns_specifier $dnsHost")
        } else {
            ShellUtils.fastCmd("settings put global private_dns_mode off")
        }

        if (tcpEnabled) {
            val cmds = listOf(
                "sysctl -w net.ipv4.tcp_timestamps=1",
                "sysctl -w net.ipv4.tcp_sack=1",
                "sysctl -w net.ipv4.tcp_window_scaling=1",
                "sysctl -w net.core.rmem_max=16777216",
                "sysctl -w net.core.wmem_max=16777216",
                "sysctl -w net.ipv4.tcp_rmem='4096 87380 16777216'",
                "sysctl -w net.ipv4.tcp_wmem='4096 65536 16777216'",
                "sysctl -w net.ipv4.tcp_fastopen=3",
                "sysctl -w net.core.default_qdisc=fq_codel",
                "sysctl -w net.ipv4.tcp_congestion_control=bbr",
                "sysctl -w net.ipv6.conf.all.disable_ipv6=0",
                "sysctl -w net.ipv6.conf.default.disable_ipv6=0"
            )
            for (cmd in cmds) ShellUtils.fastCmd(cmd)
        }

        if (lowLatencyEnabled) {
            ShellUtils.fastCmd("settings put global wifi_scan_throttle_enabled 1")
            ShellUtils.fastCmd("cmd wifi set-scan-throttle enabled")
            // Crucial: Keep IPv6 fully active on 4G/5G (Jio/Airtel) so push sockets (FCM & WhatsApp) are never broken
            ShellUtils.fastCmd("sysctl -w net.ipv6.conf.all.disable_ipv6=0; sysctl -w net.ipv6.conf.default.disable_ipv6=0")
        } else {
            ShellUtils.fastCmd("sysctl -w net.ipv6.conf.all.disable_ipv6=0; sysctl -w net.ipv6.conf.default.disable_ipv6=0")
        }
    }

    /**
     * 6. Network Prioritization (Packet Guard)
     */
    fun setNetworkPriority(context: android.content.Context, packageName: String, enabled: Boolean) {
        if (!ShellUtils.isValidPackageName(packageName)) return
        val prefs = context.getSharedPreferences("prefs", android.content.Context.MODE_PRIVATE)
        if (enabled && !prefs.getBoolean("network_priority_enabled", false)) return

        try {
            val uid = context.packageManager.getApplicationInfo(packageName, 0).uid
            if (uid <= 0) return
            if (enabled) {
                // Check before append so duplicate mangle rules do not accumulate
                ShellUtils.fastCmd("iptables -w 2 -t mangle -C OUTPUT -m owner --uid-owner $uid -j MARK --set-mark 1 2>/dev/null || iptables -w 2 -t mangle -A OUTPUT -m owner --uid-owner $uid -j MARK --set-mark 1")
                ShellUtils.fastCmd("iptables -w 2 -t mangle -C OUTPUT -m owner --uid-owner $uid -j TOS --set-tos Minimize-Delay 2>/dev/null || iptables -w 2 -t mangle -A OUTPUT -m owner --uid-owner $uid -j TOS --set-tos Minimize-Delay")
            } else {
                ShellUtils.fastCmd("while iptables -w 2 -t mangle -D OUTPUT -m owner --uid-owner $uid -j MARK --set-mark 1 2>/dev/null; do :; done; while iptables -w 2 -t mangle -D OUTPUT -m owner --uid-owner $uid -j TOS --set-tos Minimize-Delay 2>/dev/null; do :; done")
            }
        } catch (e: Exception) {}
    }

    /**
     * 7. CPU Frequency Capping (Percentage based)
     */
    fun limitCpuFrequency(percentage: Int) {
        if (manualStageOverride != 0 || currentMode == "Streaming" || AutoTweakService.isPerAppActive) return
        val unlock = "chmod 666 /sys/devices/system/cpu/cpufreq/policy*/scaling_* /sys/devices/system/cpu/cpu*/cpufreq/scaling_* 2>/dev/null"
        val script = if (percentage >= 100) {
            """
                $unlock
                for i in 0 1 2 3 4 5 6 7; do
                    max=$(cat /sys/devices/system/cpu/cpu${'$'}i/cpufreq/cpuinfo_max_freq 2>/dev/null)
                    [ -n "${'$'}max" ] && echo "${'$'}max" > /sys/devices/system/cpu/cpu${'$'}i/cpufreq/scaling_max_freq 2>/dev/null
                done
                echo 650000 > /sys/devices/system/cpu/cpufreq/policy0/scaling_min_freq 2>/dev/null
                echo 400000 > /sys/devices/system/cpu/cpufreq/policy6/scaling_min_freq 2>/dev/null
            """.trimIndent()
        } else {
            """
                $unlock
                for i in 0 1 2 3 4 5 6 7; do
                    max=$(cat /sys/devices/system/cpu/cpu${'$'}i/cpufreq/cpuinfo_max_freq 2>/dev/null)
                    if [ -n "${'$'}max" ]; then
                        target=${'$'}((max * $percentage / 100))
                        echo "${'$'}target" > /sys/devices/system/cpu/cpu${'$'}i/cpufreq/scaling_max_freq 2>/dev/null
                    fi
                done
            """.trimIndent()
        }
        ShellUtils.fastCmd(script)
    }


    /**
     * 9. Cluster Control (Core Parking)
     */
    fun setClusterParking(parkBigCores: Boolean, deep: Boolean = false) {
        // Dimensity 7200 Pro EAS architecture:
        // Always ensure all 8 cores are online to prevent CPU starvation and system freezes.
        for (i in 0..7) {
            ShellUtils.fastCmd("echo 1 > /sys/devices/system/cpu/cpu$i/online 2>/dev/null")
        }
        if (parkBigCores) {
            // Android 17 / EEVDF compatibility:
            // Isolate Big cores (6-7) from UI threads so 400MHz powersave never starves top-app rendering!
            ShellUtils.fastCmd("chmod 666 /dev/cpuset/top-app/cpus /dev/cpuset/foreground/cpus 2>/dev/null; echo 0-5 > /dev/cpuset/top-app/cpus 2>/dev/null; echo 0-5 > /dev/cpuset/foreground/cpus 2>/dev/null")
        } else {
            ShellUtils.fastCmd("chmod 666 /dev/cpuset/top-app/cpus /dev/cpuset/foreground/cpus 2>/dev/null; echo 0-7 > /dev/cpuset/top-app/cpus 2>/dev/null; echo 0-7 > /dev/cpuset/foreground/cpus 2>/dev/null")
        }
    }

    /**
     * 10. Smart Network Firewall (Data Guard)
     * Supports granular interface-specific blocking:
     * - Wi-Fi: wlan+
     * - Mobile Data: rmnet+, ccmni+, pdp+, wwan+
     */
    fun setFirewallRule(uid: Int, blockWifi: Boolean, blockData: Boolean) {
        val cmds = mutableListOf<String>()

        // 1. Purge any legacy global REJECT rule for this UID
        cmds.add("iptables -w 2 -D OUTPUT -m owner --uid-owner $uid -j REJECT 2>/dev/null; ip6tables -w 2 -D OUTPUT -m owner --uid-owner $uid -j REJECT 2>/dev/null")

        // 2. Wi-Fi (wlan+)
        if (blockWifi) {
            cmds.add("iptables -w 2 -C OUTPUT -o wlan+ -m owner --uid-owner $uid -j REJECT 2>/dev/null || iptables -w 2 -A OUTPUT -o wlan+ -m owner --uid-owner $uid -j REJECT 2>/dev/null")
            cmds.add("ip6tables -w 2 -C OUTPUT -o wlan+ -m owner --uid-owner $uid -j REJECT 2>/dev/null || ip6tables -w 2 -A OUTPUT -o wlan+ -m owner --uid-owner $uid -j REJECT 2>/dev/null")
        } else {
            cmds.add("iptables -w 2 -D OUTPUT -o wlan+ -m owner --uid-owner $uid -j REJECT 2>/dev/null; ip6tables -w 2 -D OUTPUT -o wlan+ -m owner --uid-owner $uid -j REJECT 2>/dev/null")
        }

        // 3. Mobile Data (rmnet+, ccmni+, pdp+, wwan+)
        val cellIfaces = listOf("rmnet+", "ccmni+", "pdp+", "wwan+")
        for (iface in cellIfaces) {
            if (blockData) {
                cmds.add("iptables -w 2 -C OUTPUT -o $iface -m owner --uid-owner $uid -j REJECT 2>/dev/null || iptables -w 2 -A OUTPUT -o $iface -m owner --uid-owner $uid -j REJECT 2>/dev/null")
                cmds.add("ip6tables -w 2 -C OUTPUT -o $iface -m owner --uid-owner $uid -j REJECT 2>/dev/null || ip6tables -w 2 -A OUTPUT -o $iface -m owner --uid-owner $uid -j REJECT 2>/dev/null")
            } else {
                cmds.add("iptables -w 2 -D OUTPUT -o $iface -m owner --uid-owner $uid -j REJECT 2>/dev/null; ip6tables -w 2 -D OUTPUT -o $iface -m owner --uid-owner $uid -j REJECT 2>/dev/null")
            }
        }

        ShellUtils.fastBatchCmd(cmds)
    }

    fun setFirewallRule(uid: Int, blocked: Boolean) {
        setFirewallRule(uid, blockWifi = blocked, blockData = blocked)
    }

    /**
     * 10b. Per-App Bandwidth Rate Limiter (Network QoS via iptables limit)
     * Throttles network bandwidth per UID (e.g. 512 Kbps, 1024 Kbps, 2048 Kbps).
     * limitKbps = 0 removes the limit (unlimited).
     */
    fun setAppBandwidthLimit(uid: Int, limitKbps: Int) {
        val chain = "PC_QOS_$uid"
        val cmds = mutableListOf<String>()

        cmds.add("iptables -w 2 -D OUTPUT -m owner --uid-owner $uid -j $chain 2>/dev/null; ip6tables -w 2 -D OUTPUT -m owner --uid-owner $uid -j $chain 2>/dev/null")
        cmds.add("iptables -w 2 -F $chain 2>/dev/null; ip6tables -w 2 -F $chain 2>/dev/null")
        cmds.add("iptables -w 2 -X $chain 2>/dev/null; ip6tables -w 2 -X $chain 2>/dev/null")

        if (limitKbps > 0) {
            val pps = ((limitKbps * 128) / 1460).coerceAtLeast(10)
            val burst = (pps * 1.5).toInt().coerceAtLeast(20)

            cmds.add("iptables -w 2 -N $chain 2>/dev/null; ip6tables -w 2 -N $chain 2>/dev/null")
            cmds.add("iptables -w 2 -A $chain -m limit --limit $pps/sec --limit-burst $burst -j RETURN")
            cmds.add("ip6tables -w 2 -A $chain -m limit --limit $pps/sec --limit-burst $burst -j RETURN")
            cmds.add("iptables -w 2 -A $chain -j DROP; ip6tables -w 2 -A $chain -j DROP")
            cmds.add("iptables -w 2 -I OUTPUT 1 -m owner --uid-owner $uid -j $chain")
            cmds.add("ip6tables -w 2 -I OUTPUT 1 -m owner --uid-owner $uid -j $chain")
        }

        ShellUtils.fastBatchCmd(cmds)
    }

    /**
     * 11. Turbo Launch Boost
     * Spikes CPU to 100% for a few seconds.
     */
    fun triggerTurboBoost() {
        kotlin.concurrent.thread {
            // Set all online cores to MAX
            limitCpuFrequency(100)
            // Hold for 3 seconds
            Thread.sleep(3000)
            // Note: The Adaptive Thermal Engine or Service will automatically 
            // re-apply any necessary caps on the next tick/check if needed.
        }
    }
}
