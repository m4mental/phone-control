package com.example.phonecontrol

import android.content.Context
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Wireless ADB Manager (Port 5555).
 * Enables persistent root-level TCP/IP debugging over Mobile Hotspot and Wi-Fi.
 * Persists across phone reboots so developer testing works seamlessly without wires or Developer Options toggling.
 */
object WirelessAdbManager {

    private const val PREF_KEY = "wireless_adb_enabled"
    private const val PREF_AUTO_SLEEP = "wireless_adb_auto_sleep"
    private const val PREF_SUSPENDED = "wireless_adb_suspended"
    private const val PREF_PORT = "wireless_adb_port"
    const val DEFAULT_ADB_PORT = 5555

    fun isEnabled(context: Context): Boolean {
        return context.getSharedPreferences("prefs", Context.MODE_PRIVATE).getBoolean(PREF_KEY, false)
    }

    fun isAutoSleepEnabled(context: Context): Boolean {
        return context.getSharedPreferences("prefs", Context.MODE_PRIVATE).getBoolean(PREF_AUTO_SLEEP, true)
    }

    fun setAutoSleepEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences("prefs", Context.MODE_PRIVATE).edit().putBoolean(PREF_AUTO_SLEEP, enabled).apply()
    }

    fun isSuspended(context: Context): Boolean {
        return context.getSharedPreferences("prefs", Context.MODE_PRIVATE).getBoolean(PREF_SUSPENDED, false)
    }

    fun getPort(context: Context): Int {
        return context.getSharedPreferences("prefs", Context.MODE_PRIVATE).getInt(PREF_PORT, DEFAULT_ADB_PORT)
    }

    @Synchronized
    fun setPort(context: Context, port: Int): Boolean {
        if (port !in 1024..65535) return false
        context.getSharedPreferences("prefs", Context.MODE_PRIVATE).edit()
            .putInt(PREF_PORT, port)
            .apply()

        // If currently running and not suspended, re-apply port to adbd immediately
        if (isEnabled(context) && !isSuspended(context)) {
            ShellUtils.runAsRoot("setprop service.adb.tcp.port $port; stop adbd; start adbd", 5000)
        }
        WirelessAdbTileService.updateTile(context)
        return true
    }

    fun getSystemProperty(key: String, defValue: String = ""): String {
        try {
            val clazz = Class.forName("android.os.SystemProperties")
            val getMethod = clazz.getMethod("get", String::class.java, String::class.java)
            val result = getMethod.invoke(null, key, defValue) as? String
            if (!result.isNullOrBlank()) return result.trim()
        } catch (e: Exception) {}

        var process: Process? = null
        var inReader: java.io.BufferedReader? = null
        var errReader: java.io.BufferedReader? = null
        try {
            val p = Runtime.getRuntime().exec(arrayOf("getprop", key))
            process = p
            val outBuf = StringBuilder()
            val stdoutThread = kotlin.concurrent.thread(isDaemon = true) {
                try {
                    val r = p.inputStream.bufferedReader()
                    inReader = r
                    outBuf.append(r.readText())
                } catch (_: Exception) {}
            }
            val stderrThread = kotlin.concurrent.thread(isDaemon = true) {
                try {
                    val er = p.errorStream.bufferedReader()
                    errReader = er
                    while (er.readLine() != null) {}
                } catch (_: Exception) {}
            }
            val finished = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                p.waitFor(1000, java.util.concurrent.TimeUnit.MILLISECONDS)
            } else {
                val waiter = kotlin.concurrent.thread(isDaemon = true) {
                    try { p.waitFor() } catch (_: Exception) {}
                }
                waiter.join(1000)
                !waiter.isAlive
            }
            if (!finished) {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                    p.destroyForcibly()
                } else {
                    p.destroy()
                }
                stdoutThread.interrupt()
                stderrThread.interrupt()
            } else {
                stdoutThread.join(500)
                stderrThread.join(500)
                val out = outBuf.toString().trim()
                if (out.isNotBlank()) return out
            }
        } catch (_: Exception) {
        } finally {
            try { inReader?.close() } catch (_: Exception) {}
            try { errReader?.close() } catch (_: Exception) {}
            try { process?.inputStream?.close() } catch (_: Exception) {}
            try { process?.errorStream?.close() } catch (_: Exception) {}
            try { process?.outputStream?.close() } catch (_: Exception) {}
            try {
                if (process != null) {
                    try {
                        process.exitValue()
                    } catch (_: IllegalThreadStateException) {
                        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                            process.destroyForcibly()
                        } else {
                            process.destroy()
                        }
                    }
                }
            } catch (_: Exception) {}
        }

        return ShellUtils.fastCmdResult("getprop $key", 1000).trim().takeIf { !it.startsWith("ERROR") } ?: defValue
    }

    fun isPortOpen(context: Context? = null): Boolean {
        val currentPort = getSystemProperty("service.adb.tcp.port").trim()
        val expectedPort = if (context != null) getPort(context).toString() else (currentPort.takeIf { it != "-1" && it.isNotEmpty() } ?: DEFAULT_ADB_PORT.toString())
        return currentPort == expectedPort && currentPort != "-1" && currentPort.isNotEmpty()
    }

    /**
     * Checks if any local networking interface (Wi-Fi, Mobile Hotspot, USB Tethering, Ethernet) is actively up with a valid IPv4 address.
     */
    fun isLocalNetworkActive(context: Context): Boolean {
        // 1. Check active Wi-Fi or Ethernet connection via ConnectivityManager
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
            val active = cm?.activeNetwork
            if (active != null) {
                val caps = cm.getNetworkCapabilities(active)
                if (caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true ||
                    caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) == true) {
                    return true
                }
            }
            cm?.allNetworks?.forEach { network ->
                val caps = cm.getNetworkCapabilities(network)
                if (caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true ||
                    caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) == true) {
                    return true
                }
            }
        } catch (e: Exception) {}

        // 2. Check WifiManager directly
        try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager
            if (wm?.isWifiEnabled == true) {
                val info = wm.connectionInfo
                if (info != null && info.networkId != -1 && info.ipAddress != 0) {
                    return true
                }
            }
        } catch (e: Exception) {}

        // 3. Check for active Mobile Hotspot (ap0, swlan, softap), RNDIS, or Wi-Fi (wlan0) with valid IPv4
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            if (interfaces != null) {
                for (intf in interfaces) {
                    try {
                        val name = intf.name.lowercase()
                        val isTarget = name.startsWith("ap") || name.startsWith("swlan") || name.startsWith("softap") ||
                                       name.startsWith("rndis") || name.startsWith("wlan") || name.startsWith("eth") || name.startsWith("usb")
                        if (!isTarget) continue
                        if (!intf.isUp || intf.isLoopback) continue

                        for (addr in intf.inetAddresses) {
                            if (!addr.isLoopbackAddress && addr is Inet4Address) {
                                val host = addr.hostAddress ?: continue
                                if (!host.startsWith("127.") && !host.startsWith("169.254.") && host != "0.0.0.0") {
                                    return true
                                }
                            }
                        }
                    } catch (e: Exception) {}
                }
            }
        } catch (e: Exception) {}

        // 4. Fallback: Check if device IP resolves to a valid local IPv4
        try {
            val ip = getDeviceIpAddress()
            if (ip.isNotBlank() && ip != "127.0.0.1" && !ip.startsWith("169.254.")) {
                return true
            }
        } catch (e: Exception) {}

        return false
    }

    /**
     * Enables ADB TCP/IP on configured port via root and saves state.
     * Returns the exact connect command to run on computer.
     */
    @Synchronized
    fun enable(context: Context): String {
        val port = getPort(context)
        ShellUtils.runAsRoot("setprop service.adb.tcp.port $port; stop adbd; start adbd", 5000)
        context.getSharedPreferences("prefs", Context.MODE_PRIVATE).edit()
            .putBoolean(PREF_KEY, true)
            .putBoolean(PREF_SUSPENDED, false)
            .apply()
        WirelessAdbTileService.updateTile(context)
        return getConnectCommand(context)
    }

    /**
     * Disables ADB TCP/IP by resetting port to -1 (USB-only).
     */
    @Synchronized
    fun disable(context: Context): Boolean {
        ShellUtils.runAsRoot("setprop service.adb.tcp.port -1; stop adbd; start adbd", 5000)
        context.getSharedPreferences("prefs", Context.MODE_PRIVATE).edit()
            .putBoolean(PREF_KEY, false)
            .putBoolean(PREF_SUSPENDED, false)
            .apply()
        WirelessAdbTileService.updateTile(context)
        return true
    }

    /**
     * Suspends ADB port to stop idle battery drain while retaining user's enabled configuration.
     */
    @Synchronized
    fun suspendPort(context: Context) {
        if (!isEnabled(context)) return
        ShellUtils.runAsRoot("setprop service.adb.tcp.port -1; stop adbd; start adbd", 5000)
        context.getSharedPreferences("prefs", Context.MODE_PRIVATE).edit()
            .putBoolean(PREF_SUSPENDED, true)
            .apply()
        WirelessAdbTileService.updateTile(context)
    }

    /**
     * Reopens configured ADB port when Wi-Fi or Hotspot is connected.
     * Non-destructive: Does NOT restart adbd if it is already listening on the configured port.
     */
    @Synchronized
    fun reopenPort(context: Context) {
        if (!isEnabled(context)) return
        val port = getPort(context)
        val currentProp = getSystemProperty("service.adb.tcp.port")
        if (currentProp != port.toString()) {
            ShellUtils.runAsRoot("setprop service.adb.tcp.port $port; stop adbd; start adbd", 5000)
        }
        context.getSharedPreferences("prefs", Context.MODE_PRIVATE).edit()
            .putBoolean(PREF_SUSPENDED, false)
            .apply()
        WirelessAdbTileService.updateTile(context)
    }

    /**
     * Re-applies configured ADB port on device boot if enabled by user.
     * Respects Smart Auto-Sleep if offline at boot time.
     */
    @Synchronized
    fun applyBootPersistence(context: Context) {
        if (isEnabled(context)) {
            val port = getPort(context)
            if (isAutoSleepEnabled(context) && !isLocalNetworkActive(context)) {
                suspendPort(context)
            } else {
                ShellUtils.runAsRoot("setprop service.adb.tcp.port $port; stop adbd; start adbd", 5000)
                context.getSharedPreferences("prefs", Context.MODE_PRIVATE).edit()
                    .putBoolean(PREF_SUSPENDED, false)
                    .apply()
                WirelessAdbTileService.updateTile(context)
            }
        }
    }

    /**
     * Intelligently detects device IP address, prioritizing Hotspot interfaces (ap0, swlan0, softap0)
     * followed by standard Wi-Fi (wlan0, wlan1).
     */
    fun getDeviceIpAddress(): String {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return getFallbackIp()
            var hotspotIp: String? = null
            var wifiIp: String? = null
            var ethernetIp: String? = null

            for (intf in interfaces) {
                try {
                    if (!intf.isUp || intf.isLoopback) continue
                    val name = intf.name.lowercase()
                    for (addr in intf.inetAddresses) {
                        if (!addr.isLoopbackAddress && addr is Inet4Address) {
                            val host = addr.hostAddress ?: continue
                            if (host.startsWith("127.") || host.startsWith("169.254.") || host == "0.0.0.0") continue
                            if (name.startsWith("ap") || name.startsWith("swlan") || name.startsWith("softap") || name.startsWith("rndis")) {
                                hotspotIp = host
                            } else if (name.startsWith("wlan")) {
                                wifiIp = host
                            } else if (name.startsWith("eth") || name.startsWith("usb")) {
                                ethernetIp = host
                            }
                        }
                    }
                } catch (e: Exception) {}
            }
            if (!hotspotIp.isNullOrBlank()) return hotspotIp
            if (!wifiIp.isNullOrBlank()) return wifiIp
            if (!ethernetIp.isNullOrBlank()) return ethernetIp
        } catch (e: Exception) {}

        return getFallbackIp()
    }

    private fun getFallbackIp(): String {
        try {
            // Strictly check local debug interfaces only (Wi-Fi, Hotspot, USB Tethering, Ethernet)
            // Never query generic 'ip route get' which can leak cellular SIM IP addresses!
            for (iface in listOf("wlan0", "wlan1", "ap0", "softap0", "swlan0", "rndis0", "usb0", "eth0")) {
                val out = ShellUtils.fastCmdResult("ip -4 addr show $iface", 500)
                val match = Regex("inet\\s+(\\d+\\.\\d+\\.\\d+\\.\\d+)").find(out)
                if (match != null) {
                    val ip = match.groupValues[1]
                    if (!ip.startsWith("127.") && !ip.startsWith("169.254.") && ip != "0.0.0.0") {
                        return ip
                    }
                }
            }
        } catch (e: Exception) {}
        return "127.0.0.1"
    }

    fun getConnectCommand(context: Context? = null): String {
        val ip = getDeviceIpAddress()
        val port = if (context != null) getPort(context) else DEFAULT_ADB_PORT
        return "adb connect $ip:$port"
    }
}
