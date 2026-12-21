package com.example.phonecontrol

import java.io.DataOutputStream
import java.io.BufferedReader
import java.io.InputStreamReader
import android.os.Build
import android.util.Log
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

object ShellUtils {
    @Volatile private var persistentProcess: Process? = null
    @Volatile private var os: DataOutputStream? = null
    @Volatile private var reader: BufferedReader? = null

    private const val MAX_OUTPUT_LINES = 400
    private val shellExecutor = Executors.newSingleThreadExecutor()
    private val shellLock = Any()
    private val refLock = Any()

    @Volatile var isRootGrantedCached: Boolean? = null

    private val PACKAGE_NAME_REGEX = Regex("^[A-Za-z0-9._]+$")
    private val HOSTNAME_LABEL_REGEX = Regex("^[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?$")

    /**
     * Safely quotes a value for POSIX shell execution using single-quote wrapping
     * and embedded-apostrophe escaping: 'foo'\''bar'
     */
    fun shellQuote(value: String): String {
        return "'" + value.replace("'", "'\\''") + "'"
    }

    /**
     * Validates an Android package name against `^[A-Za-z0-9._]+$` and segment checks.
     * Rejects invalid input without repairing.
     */
    fun isValidPackageName(packageName: String?): Boolean {
        if (packageName.isNullOrEmpty()) return false
        if (!PACKAGE_NAME_REGEX.matches(packageName)) return false
        val segments = packageName.split('.')
        if (segments.size < 2) return false
        return segments.all { segment ->
            segment.isNotEmpty() && (segment[0].isLetter() || segment[0] == '_')
        }
    }

    /**
     * Validates a DNS hostname against RFC 1035 / RFC 1123 label constraints.
     * Rejects invalid input without repairing.
     */
    fun isValidHostname(hostname: String?): Boolean {
        if (hostname.isNullOrBlank() || hostname.length > 253) return false
        val labels = hostname.split('.')
        if (labels.isEmpty()) return false
        return labels.all { label ->
            label.isNotEmpty() && label.length <= 63 && HOSTNAME_LABEL_REGEX.matches(label)
        }
    }

    /**
     * Validates that target path is strictly contained within baseDir, preventing path traversal.
     */
    fun isPathContained(path: String?, baseDir: String?): Boolean {
        if (path.isNullOrBlank() || baseDir.isNullOrBlank()) return false
        return try {
            val target = java.io.File(path).canonicalFile
            val base = java.io.File(baseDir).canonicalFile
            val basePath = base.path
            val targetPath = target.path
            targetPath == basePath || targetPath.startsWith(basePath + java.io.File.separator)
        } catch (e: Exception) {
            false
        }
    }

    fun validatePathInBaseDir(path: String?, baseDir: String?): Boolean {
        return isPathContained(path, baseDir)
    }

    /**
     * Validates that a string is a numeric positive PID.
     */
    fun isValidPid(pid: String?): Boolean {
        if (pid.isNullOrBlank()) return false
        val numeric = pid.toLongOrNull() ?: return false
        return numeric > 0
    }

    private fun waitForProcess(process: Process, timeoutMs: Long): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        } else {
            val t = kotlin.concurrent.thread {
                try { process.waitFor() } catch (_: InterruptedException) {}
            }
            t.join(timeoutMs)
            if (t.isAlive) {
                t.interrupt()
                false
            } else {
                true
            }
        }
    }

    private fun destroyProcess(process: Process?) {
        if (process == null) return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                process.destroyForcibly()
            } else {
                process.destroy()
            }
        } catch (_: Exception) {}
    }

    /**
     * Executes a fast root command and returns output string.
     * Distinguishes errors and "Shell Busy" from successful output and does not return empty string on failures.
     */
    fun fastCmdResult(command: String, timeoutMs: Long = 3000): String {
        return try {
            val res = runAsRoot(command, timeoutMs)
            if (res.exitCode == 0) {
                res.output
            } else {
                "ERROR: ${res.output.ifBlank { "Exit code ${res.exitCode}" }}"
            }
        } catch (e: Exception) {
            "ERROR: ${e.message ?: "Execution failed"}"
        }
    }

    /**
     * Executes a fast background root command without blocking the main UI thread.
     */
    @Volatile var isBusy = false
        private set

    /**
     * Standalone, isolated root checker.
     * Executes directly on an independent process so it never gets blocked by the single-thread shellExecutor queue.
     * Reads output on a worker thread, enforces timeout, destroys timed-out processes, and closes streams.
     */
    fun checkRootStandalone(timeoutMs: Long = 4000, forceCheck: Boolean = false): Boolean {
        if (!forceCheck && isRootGrantedCached == true) return true

        var proc: Process? = null
        var inReader: BufferedReader? = null
        var errReader: BufferedReader? = null

        return try {
            val p = Runtime.getRuntime().exec(arrayOf("su", "-c", "id"))
            proc = p

            var out = ""
            val readThread = kotlin.concurrent.thread {
                try {
                    val r = BufferedReader(InputStreamReader(p.inputStream))
                    inReader = r
                    out = r.readLine() ?: ""
                } catch (_: Exception) {}
            }

            kotlin.concurrent.thread(isDaemon = true) {
                try {
                    val er = BufferedReader(InputStreamReader(p.errorStream))
                    errReader = er
                    while (er.readLine() != null) {}
                } catch (_: Exception) {}
            }

            val exited = waitForProcess(p, timeoutMs)
            if (!exited) {
                Log.w("ShellUtils", "checkRootStandalone timed out after ${timeoutMs}ms, destroying process")
                destroyProcess(p)
                readThread.interrupt()
                isRootGrantedCached = false
                return false
            }

            readThread.join(minOf(timeoutMs, 1000L))

            val isRoot = out.contains("uid=0")
            isRootGrantedCached = isRoot
            isRoot
        } catch (e: Exception) {
            Log.e("ShellUtils", "checkRootStandalone direct exec error: ${e.message}")
            isRootGrantedCached = false
            false
        } finally {
            try { inReader?.close() } catch (_: Exception) {}
            try { errReader?.close() } catch (_: Exception) {}
            try { proc?.inputStream?.close() } catch (_: Exception) {}
            try { proc?.errorStream?.close() } catch (_: Exception) {}
            try { proc?.outputStream?.close() } catch (_: Exception) {}
            if (proc != null && isProcessAlive(proc)) {
                destroyProcess(proc)
            }
        }
    }

    /**
     * Runs a command as root and returns the output safely with an effective watchdog.
     * Prevents pipe buffer deadlock, ANRs, and OutOfMemoryError.
     */
    fun runAsRoot(command: String, timeoutMs: Long = 4000): ShellResult {
        val isMainThread = (android.os.Looper.myLooper() == android.os.Looper.getMainLooper())
        if (isBusy && isMainThread) {
            return ShellResult(-1, "Shell Busy")
        }

        // Strict fail-safe: Never block UI thread for more than 2000ms to prevent Android ANR
        val effectiveTimeout = if (isMainThread) minOf(timeoutMs, 2000L) else timeoutMs
        val doneToken = "---CMD_DONE_${java.util.UUID.randomUUID()}---"
        val exitPrefix = "_EXIT_${java.util.UUID.randomUUID()}_:"

        var submittedFuture: java.util.concurrent.Future<ShellResult>? = null
        return try {
            val future = shellExecutor.submit<ShellResult> {
                synchronized(shellLock) {
                    try {
                        isBusy = true
                        ensureShell()

                        val wrappedCommand = "($command) 2>&1; echo \"$exitPrefix\$?\"\n"
                        val outStream = os ?: throw java.io.IOException("Root shell output stream closed")
                        val inReader = reader ?: throw java.io.IOException("Root shell reader closed")

                        outStream.write(wrappedCommand.toByteArray(Charsets.UTF_8))
                        outStream.write("echo $doneToken\n".toByteArray(Charsets.UTF_8))
                        outStream.flush()

                        val output = StringBuilder()
                        var exitCode = 0
                        var lineCount = 0
                        var reachedDoneToken = false

                        while (true) {
                            val line = inReader.readLine() ?: break
                            if (line == doneToken) {
                                reachedDoneToken = true
                                break
                            }

                            if (line.startsWith(exitPrefix)) {
                                exitCode = line.substringAfter(exitPrefix).toIntOrNull() ?: 0
                            } else {
                                if (lineCount < MAX_OUTPUT_LINES) {
                                    output.append(line).append("\n")
                                    lineCount++
                                }
                            }
                        }

                        if (!reachedDoneToken) {
                            Log.e("ShellUtils", "Persistent shell stream reached EOF before DONE_TOKEN")
                            closePersistentShell()
                            ShellResult(-2, "Root shell process terminated unexpectedly before command completion (EOF)")
                        } else {
                            ShellResult(exitCode, output.toString().trim())
                        }
                    } finally {
                        isBusy = false
                    }
                }
            }
            submittedFuture = future
            future.get(effectiveTimeout, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            Log.e("ShellUtils", "runAsRoot timed out (${effectiveTimeout}ms) on command: $command")
            submittedFuture?.cancel(true)
            // Destroy outside shellLock so blocked reader.readLine() unblocks immediately (zero deadlock)
            closePersistentShell()
            ShellResult(-1, "Command Timed Out")
        } catch (e: Exception) {
            Log.e("ShellUtils", "Error running command: $command", e)
            submittedFuture?.cancel(true)
            closePersistentShell()
            ShellResult(-1, e.message ?: "Error")
        }
    }

    /**
     * Executes a command in an isolated root process without the 400-line persistent-shell cap
     * and without blocking the shared single-threaded shellExecutor queue.
     */
    fun runAsRootUntruncated(command: String, timeoutMs: Long = 15000, maxBytes: Int = 8 * 1024 * 1024): ShellResult {
        var proc: Process? = null
        var inReader: BufferedReader? = null
        var errReader: BufferedReader? = null
        return try {
            val p = Runtime.getRuntime().exec(arrayOf("su", "-c", command))
            proc = p

            val outResult = StringBuilder()
            val errResult = StringBuilder()
            var outTruncated = false

            val stdoutThread = kotlin.concurrent.thread(isDaemon = true) {
                try {
                    val r = BufferedReader(InputStreamReader(p.inputStream, Charsets.UTF_8))
                    inReader = r
                    val local = StringBuilder()
                    var l: String?
                    while (r.readLine().also { l = it } != null) {
                        if (local.length + l!!.length + 1 <= maxBytes) {
                            local.append(l).append("\n")
                        } else {
                            outTruncated = true
                            break
                        }
                    }
                    synchronized(outResult) { outResult.append(local) }
                } catch (_: Exception) {}
            }

            val stderrThread = kotlin.concurrent.thread(isDaemon = true) {
                try {
                    val er = BufferedReader(InputStreamReader(p.errorStream, Charsets.UTF_8))
                    errReader = er
                    val local = StringBuilder()
                    var l: String?
                    while (er.readLine().also { l = it } != null) {
                        if (local.length < 64 * 1024) {
                            local.append(l).append("\n")
                        }
                    }
                    synchronized(errResult) { errResult.append(local) }
                } catch (_: Exception) {}
            }

            val exited = waitForProcess(p, timeoutMs)
            if (!exited) {
                destroyProcess(p)
                stdoutThread.interrupt()
                stderrThread.interrupt()
                return ShellResult(-1, "Command Timed Out")
            }

            stdoutThread.join(1500)
            stderrThread.join(1500)
            if (outTruncated) {
                return ShellResult(-3, "Output Truncated")
            }
            val code = p.exitValue()
            val out = synchronized(outResult) { outResult.toString() }
            val err = synchronized(errResult) { errResult.toString() }
            val combined = if (out.isNotBlank()) out.trim() else err.trim()
            ShellResult(code, combined)
        } catch (e: Exception) {
            ShellResult(-1, e.message ?: "Error")
        } finally {
            try { inReader?.close() } catch (_: Exception) {}
            try { errReader?.close() } catch (_: Exception) {}
            try { proc?.inputStream?.close() } catch (_: Exception) {}
            try { proc?.errorStream?.close() } catch (_: Exception) {}
            try { proc?.outputStream?.close() } catch (_: Exception) {}
            if (proc != null && isProcessAlive(proc)) {
                destroyProcess(proc)
            }
        }
    }

    /**
     * Fast command execution (no output).
     * Directs stdout/stderr to /dev/null to prevent 64KB Linux pipe buffer overflow.
     * Synchronized on shellLock to ensure zero interleaved pipe writes.
     */
    fun fastCmd(command: String) {
        shellExecutor.execute {
            synchronized(shellLock) {
                try {
                    ensureShell()
                    val outStream = os ?: return@execute
                    outStream.write("($command) >/dev/null 2>&1\n".toByteArray(Charsets.UTF_8))
                    outStream.flush()
                } catch (e: Exception) {
                    Log.e("ShellUtils", "Error in fastCmd", e)
                    closePersistentShell()
                }
            }
        }
    }

    /**
     * Fast atomic batch execution of multiple commands in a single write.
     */
    fun fastBatchCmd(commands: List<String>) {
        if (commands.isEmpty()) return
        val joined = commands.joinToString("; ")
        fastCmd(joined)
    }

    @Volatile private var suSupportsMm: Boolean? = null

    /**
     * Executes command directly with su -mm (Mount Master / Global Namespace).
     * Drains stdout and stderr concurrently, enforces timeout, destroys timed-out processes,
     * and seamlessly falls back to standard su on KernelSU / APatch / forks where -mm is unsupported.
     */
    fun runAsRootMm(command: String, timeoutMs: Long = 5000): ShellResult {
        if (suSupportsMm == false) {
            return runAsRoot(command, timeoutMs)
        }

        var proc: Process? = null
        var inReader: BufferedReader? = null
        var errReader: BufferedReader? = null
        val stdoutBuilder = StringBuffer()
        val stderrBuilder = StringBuffer()

        return try {
            val p = Runtime.getRuntime().exec(arrayOf("su", "-mm", "-c", command))
            proc = p

            val stdoutThread = kotlin.concurrent.thread(isDaemon = true) {
                try {
                    val r = BufferedReader(InputStreamReader(p.inputStream, Charsets.UTF_8))
                    inReader = r
                    var l: String?
                    var count = 0
                    while (r.readLine().also { l = it } != null) {
                        if (count < 4000) {
                            stdoutBuilder.append(l).append("\n")
                            count++
                        }
                    }
                } catch (_: Exception) {}
            }

            val stderrThread = kotlin.concurrent.thread(isDaemon = true) {
                try {
                    val er = BufferedReader(InputStreamReader(p.errorStream, Charsets.UTF_8))
                    errReader = er
                    var l: String?
                    var count = 0
                    while (er.readLine().also { l = it } != null) {
                        if (count < 1000) {
                            stderrBuilder.append(l).append("\n")
                            count++
                        }
                    }
                } catch (_: Exception) {}
            }

            val exited = waitForProcess(p, timeoutMs)
            if (!exited) {
                Log.w("ShellUtils", "runAsRootMm timed out after ${timeoutMs}ms: $command")
                destroyProcess(p)
                stdoutThread.interrupt()
                stderrThread.interrupt()
                return ShellResult(-1, "Command Timed Out (su -mm)")
            }

            stdoutThread.join(1000)
            stderrThread.join(1000)

            val code = p.exitValue()
            val combined = (stdoutBuilder.toString() + stderrBuilder.toString()).trim()

            // If su rejected -mm (KernelSU, KernelSU-Next, APatch), fallback to standard root execution
            val lower = combined.lowercase()
            if (code != 0 && (lower.contains("option") || lower.contains("usage") || lower.contains("not supported") || lower.contains("illegal"))) {
                suSupportsMm = false
                return runAsRoot(command, timeoutMs)
            }

            ShellResult(code, combined)
        } catch (e: Exception) {
            Log.e("ShellUtils", "runAsRootMm execution failed: ${e.message}", e)
            suSupportsMm = false
            runAsRoot(command, timeoutMs)
        } finally {
            try { inReader?.close() } catch (_: Exception) {}
            try { errReader?.close() } catch (_: Exception) {}
            try { proc?.inputStream?.close() } catch (_: Exception) {}
            try { proc?.errorStream?.close() } catch (_: Exception) {}
            try { proc?.outputStream?.close() } catch (_: Exception) {}
            if (proc != null && isProcessAlive(proc)) {
                destroyProcess(proc)
            }
        }
    }

    private fun ensureShell() {
        if (persistentProcess == null || !isProcessAlive(persistentProcess)) {
            closePersistentShell()
            var proc: Process? = null
            if (suSupportsMm != false) {
                try {
                    val p = Runtime.getRuntime().exec(arrayOf("su", "-mm"))
                    // Verify if su -mm immediately died from invalid flag (KernelSU-Next / APatch / forks)
                    Thread.sleep(25)
                    if (isProcessAlive(p)) {
                        proc = p
                        suSupportsMm = true
                    } else {
                        destroyProcess(p)
                        suSupportsMm = false
                    }
                } catch (_: Exception) {
                    suSupportsMm = false
                }
            }
            if (proc == null || !isProcessAlive(proc)) {
                proc = Runtime.getRuntime().exec("su")
            }
            synchronized(refLock) {
                persistentProcess = proc
                os = DataOutputStream(proc.outputStream)
                reader = BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8))
            }

            // Continuous background stderr drainer to eliminate pipe buffer deadlocks
            kotlin.concurrent.thread(isDaemon = true) {
                try {
                    val errReader = BufferedReader(InputStreamReader(proc.errorStream, Charsets.UTF_8))
                    while (errReader.readLine() != null) {}
                } catch (_: Exception) {}
            }
        }
    }

    private fun isProcessAlive(p: Process?): Boolean {
        return try {
            p?.exitValue()
            false
        } catch (e: IllegalThreadStateException) {
            true
        }
    }

    fun closePersistentShell() {
        val oldOs: DataOutputStream?
        val oldReader: BufferedReader?
        val oldProc: Process?
        // Only swap references under refLock; never acquire shellLock here so timeout cleanup never deadlocks.
        synchronized(refLock) {
            oldOs = os
            oldReader = reader
            oldProc = persistentProcess
            os = null
            reader = null
            persistentProcess = null
        }
        try { oldOs?.close() } catch (_: Exception) {}
        try { oldReader?.close() } catch (_: Exception) {}
        try { destroyProcess(oldProc) } catch (_: Exception) {}
    }

    fun runCommandsAsRoot(commands: List<String>): ShellResult {
        return runAsRoot(commands.joinToString(";\n"))
    }

    data class ShellResult(val exitCode: Int, val output: String) {
        val isSuccess: Boolean get() = exitCode == 0
    }
}
