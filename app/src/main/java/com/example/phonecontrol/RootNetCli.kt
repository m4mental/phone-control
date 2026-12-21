package com.example.phonecontrol

import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.system.exitProcess

/**
 * CLI Entrypoint executed strictly via Root Shell (`app_process`).
 * Runs as Linux UID 0 (root) with full network socket permissions,
 * completely independent of Android Manifest application permissions.
 */
object RootNetCli {

    @JvmStatic
    fun main(args: Array<String>) {
        if (args.isEmpty()) {
            System.err.println("ERR: Missing arguments")
            exitProcess(1)
        }

        val mode = args[0]
        val initialUrl = args.getOrNull(1)
        if (initialUrl.isNullOrBlank()) {
            System.err.println("ERR: Missing URL")
            exitProcess(1)
        }

        try {
            when (mode) {
                "get" -> {
                    val body = fetchWithRedirects(initialUrl)
                    print(body)
                }
                "download" -> {
                    val destPath = args.getOrNull(2)
                    if (destPath.isNullOrBlank()) {
                        System.err.println("ERR: Missing destination path")
                        exitProcess(1)
                    }
                    val destFile = File(destPath)
                    destFile.parentFile?.mkdirs()

                    downloadWithRedirects(initialUrl, destFile)
                    println("OK_DOWNLOAD")
                }
                else -> {
                    System.err.println("ERR: Unknown mode '$mode'")
                    exitProcess(1)
                }
            }
        } catch (e: Exception) {
            System.err.println("ERR: ${e.message}")
            exitProcess(1)
        }
    }

    private fun validateAndResolveRedirect(currentUrlStr: String, loc: String): String {
        val nextUrlStr = if (loc.startsWith("http://") || loc.startsWith("https://")) {
            loc
        } else {
            URL(URL(currentUrlStr), loc).toString()
        }
        val nextUrl = URL(nextUrlStr)
        if (!nextUrl.protocol.equals("https", ignoreCase = true)) {
            throw SecurityException("Insecure redirect rejected: Protocol changed to ${nextUrl.protocol}")
        }
        if (!RootNetManager.isAllowedGitHubHost(nextUrl.host)) {
            throw SecurityException("Off-allowlist redirect rejected: Target host is not an authorized GitHub domain: ${nextUrl.host}")
        }
        return nextUrlStr
    }

    private fun openConnection(urlStr: String): HttpURLConnection {
        val url = URL(urlStr)
        if (!url.protocol.equals("https", ignoreCase = true)) {
            throw SecurityException("Insecure request rejected: Must use HTTPS protocol")
        }
        if (!RootNetManager.isAllowedGitHubHost(url.host)) {
            throw SecurityException("Off-allowlist host rejected: ${url.host}")
        }
        val conn = url.openConnection() as HttpURLConnection
        conn.connectTimeout = 12000
        conn.readTimeout = 25000
        conn.instanceFollowRedirects = false // Handle redirects manually across domains & protocols
        conn.setRequestProperty("User-Agent", "PhoneControl-Android-Root")
        conn.setRequestProperty("Accept", "application/vnd.github.v3+json, application/octet-stream, */*")
        return conn
    }

    private fun fetchWithRedirects(urlStr: String, maxRedirects: Int = 6): String {
        var currentUrl = urlStr
        for (i in 0 until maxRedirects) {
            val conn = openConnection(currentUrl)
            val code = conn.responseCode
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location")
                if (!loc.isNullOrBlank()) {
                    try {
                        currentUrl = validateAndResolveRedirect(currentUrl, loc)
                    } finally {
                        conn.disconnect()
                    }
                    continue
                }
            }
            if (code !in 200..299) {
                val errBody = try { conn.errorStream?.bufferedReader()?.use { it.readText() } } catch (e: Exception) { null }
                throw RuntimeException("HTTP $code: ${errBody ?: ""}")
            }
            return conn.inputStream.bufferedReader().use { it.readText() }
        }
        throw RuntimeException("Too many redirects")
    }

    private fun downloadWithRedirects(urlStr: String, destFile: File, maxRedirects: Int = 6) {
        var currentUrl = urlStr
        for (i in 0 until maxRedirects) {
            val conn = openConnection(currentUrl)
            val code = conn.responseCode
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location")
                if (!loc.isNullOrBlank()) {
                    try {
                        currentUrl = validateAndResolveRedirect(currentUrl, loc)
                    } finally {
                        conn.disconnect()
                    }
                    continue
                }
            }
            if (code !in 200..299) {
                throw RuntimeException("HTTP $code during download")
            }
            conn.inputStream.use { input ->
                FileOutputStream(destFile).use { output ->
                    input.copyTo(output)
                }
            }
            return
        }
        throw RuntimeException("Too many redirects")
    }
}
