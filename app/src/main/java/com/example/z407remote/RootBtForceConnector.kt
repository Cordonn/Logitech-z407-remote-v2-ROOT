package com.example.z407remote

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import android.os.Looper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.system.exitProcess

data class RootForceResult(
    val success: Boolean,
    val rootAvailable: Boolean,
    val summary: String,
)

/**
 * Runs root (`su`) commands strictly scoped to the single Bluetooth MAC configured in the app.
 * Never disconnects unrelated Bluetooth devices and validates MAC format before invoking shell.
 */
object RootBtForceConnector {

    private val MAC_REGEX = Regex("^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$")
    private val PACKAGE_REGEX = Regex("^[a-zA-Z0-9_.]+$")

    private const val SU_CHECK_TIMEOUT_MS = 20_000L
    private const val SU_CMD_TIMEOUT_MS = 10_000L
    internal const val LOG_TAG_PREFIX = "Z407ROOT|"

    private val KNOWN_SU_PATHS = listOf(
        "/debug_ramdisk/su",
        "/sbin/su",
        "/system/bin/su",
        "/system/xbin/su",
        "/su/bin/su",
        "/magisk/.core/bin/su",
        "/data/adb/magisk/su",
        "/data/adb/ksu/bin/su",
        "/data/adb/ap/bin/su",
    )

    fun isValidMacAddress(mac: String): Boolean =
        MAC_REGEX.matches(mac.trim().uppercase())

    suspend fun forceConnectTargetMac(
        context: Context,
        macAddress: String,
        grantPermissions: Boolean,
        onLog: (String) -> Unit,
    ): RootForceResult = withContext(Dispatchers.IO) {
        val normalizedMac = macAddress.trim().uppercase()
        if (!isValidMacAddress(normalizedMac)) {
            val msg = "Invalid MAC format ($normalizedMac). Expected XX:XX:XX:XX:XX:XX."
            onLog("Error: Root: $msg")
            return@withContext RootForceResult(
                success = false,
                rootAvailable = false,
                summary = msg,
            )
        }

        // 1. Discover su binary candidates (PATH first, then known Magisk/KernelSU/APatch paths)
        val candidates = buildSuCandidates()
        onLog("Root: Requesting Magisk/su access (${candidates.joinToString(", ")})...")

        var resolvedSu: String? = null
        var lastResult = ShellResult(completed = false, exitCode = -1, output = "su binary not found")

        for (candidate in candidates) {
            // Try interactive stdin first ("id\nexit\n") which triggers Magisk prompt reliably,
            // falling back to "-c id" if interactive returns empty non-zero without denial/timeout.
            val check = runSuInteractive(candidate, "id", SU_CHECK_TIMEOUT_MS)
            lastResult = check
            if (check.completed && check.exitCode == 0 && check.output.contains("uid=0")) {
                resolvedSu = candidate
                break
            }
            if (!check.completed || check.output.contains("denied", ignoreCase = true) ||
                check.output.contains("permission", ignoreCase = true)
            ) {
                break
            }

            val checkFlag = runSuCommand(candidate, "id", SU_CHECK_TIMEOUT_MS)
            lastResult = checkFlag
            if (checkFlag.completed && checkFlag.exitCode == 0 && checkFlag.output.contains("uid=0")) {
                resolvedSu = candidate
                break
            }
            if (!checkFlag.completed || checkFlag.output.contains("denied", ignoreCase = true)) {
                break
            }
        }

        if (resolvedSu == null) {
            val reason = when {
                !lastResult.completed && lastResult.output == "timeout" ->
                    "Magisk prompt timed out (20s)"
                lastResult.output.contains("No such file", ignoreCase = true) ->
                    "No su binary found (Magisk not exposing su to app)"
                lastResult.output.contains("denied", ignoreCase = true) ->
                    "Magisk denied root access (check Superuser tab)"
                lastResult.output.isNotBlank() ->
                    lastResult.output.lines().first().take(120)
                else ->
                    "Root denied or unavailable (exit=${lastResult.exitCode})"
            }
            onLog("Error: Root unavailable — $reason")
            return@withContext RootForceResult(
                success = false,
                rootAvailable = false,
                summary = reason,
            )
        }

        onLog("Root: Superuser granted via $resolvedSu (uid=0).")

        // 2. Grant missing Bluetooth permissions if requested (Android 12+)
        val pkgName = context.packageName
        if (grantPermissions && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && PACKAGE_REGEX.matches(pkgName)) {
            onLog("Root: Granting BLUETOOTH_CONNECT & BLUETOOTH_SCAN...")
            runSuInteractive(
                resolvedSu,
                "pm grant $pkgName android.permission.BLUETOOTH_CONNECT 2>/dev/null; pm grant $pkgName android.permission.BLUETOOTH_SCAN 2>/dev/null",
                SU_CMD_TIMEOUT_MS,
            )
        }

        // 3. Ensure Bluetooth is turned on via root (no global resets)
        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = btManager?.adapter
        if (adapter == null || !adapter.isEnabled) {
            onLog("Root: Enabling Bluetooth adapter...")
            runSuInteractive(
                resolvedSu,
                "cmd bluetooth_manager enable || svc bluetooth enable",
                SU_CMD_TIMEOUT_MS,
            )
            var waited = 0L
            while (waited < 3500L && btManager?.adapter?.isEnabled != true) {
                delay(250L)
                waited += 250L
            }
        }

        // 4. Execute target-MAC-only binder connect via app_process running under UID 0
        val apkPath = context.packageCodePath
        val safeApkPath = apkPath.replace("'", "'\\''")
        val entryClass = RootBtForceEntry::class.java.name
        val appProcessCmd = "CLASSPATH='$safeApkPath' app_process /system/bin $entryClass $normalizedMac"
        onLog("Root: Forcing Bluetooth connection strictly to $normalizedMac...")

        val helperResult = runSuInteractive(resolvedSu, appProcessCmd, SU_CMD_TIMEOUT_MS)
        var helperReportedSuccess = false
        val taggedLines = helperResult.output.lines()
            .map { it.trim() }
            .filter { it.startsWith(LOG_TAG_PREFIX) }
            .map { it.removePrefix(LOG_TAG_PREFIX) }

        if (taggedLines.isNotEmpty()) {
            taggedLines.take(12).forEach { line ->
                onLog("Root: $line")
                if (line.contains("OK:", ignoreCase = true)) {
                    helperReportedSuccess = true
                }
            }
        } else if (helperResult.output.isNotBlank()) {
            // Show concise filtered output only if no structured lines were printed
            helperResult.output.lines()
                .map { it.trim() }
                .filter { line ->
                    line.isNotEmpty() &&
                        !line.startsWith("at ") &&
                        !line.contains("theme_compatibility", ignoreCase = true) &&
                        !line.contains("MiuiResources", ignoreCase = true) &&
                        !line.contains("ThemeCompatibility", ignoreCase = true)
                }
                .take(6)
                .forEach { line ->
                    onLog("Root: $line")
                    if (line.contains("OK:", ignoreCase = true)) {
                        helperReportedSuccess = true
                    }
                }
        }

        if (helperResult.completed && helperResult.exitCode == 0 && helperReportedSuccess) {
            return@withContext RootForceResult(
                success = true,
                rootAvailable = true,
                summary = "Root force-connect sent for $normalizedMac",
            )
        }

        // 5. Fallback for ROMs supporting `cmd bluetooth_manager connect <MAC>`
        val fallbackCmd = "cmd bluetooth_manager connect $normalizedMac"
        val fallbackResult = runSuInteractive(resolvedSu, fallbackCmd, SU_CMD_TIMEOUT_MS)
        val fallbackOut = fallbackResult.output.trim()
        if (fallbackOut.isNotEmpty() && !fallbackOut.contains("Unknown command", ignoreCase = true)) {
            fallbackOut.lines()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .take(5)
                .forEach { line -> onLog("Root: $line") }
        }

        val ok = (helperResult.completed && helperResult.exitCode == 0) ||
            (fallbackResult.completed && fallbackResult.exitCode == 0)
        return@withContext RootForceResult(
            success = ok,
            rootAvailable = true,
            summary = if (ok) {
                "Root connect triggered for $normalizedMac"
            } else {
                "Root granted; BLE active"
            },
        )
    }

    private fun buildSuCandidates(): List<String> {
        val result = LinkedHashSet<String>()
        result.add("su")
        var foundKnown = false
        for (path in KNOWN_SU_PATHS) {
            if (runCatching { File(path).exists() }.getOrDefault(false)) {
                result.add(path)
                foundKnown = true
            }
        }
        if (!foundKnown) {
            try {
                val whichProcess = ProcessBuilder("sh", "-c", "command -v su")
                    .redirectErrorStream(true)
                    .start()
                whichProcess.outputStream.close()
                val path = BufferedReader(InputStreamReader(whichProcess.inputStream)).use { it.readLine() }?.trim()
                whichProcess.destroy()
                if (!path.isNullOrBlank()) {
                    result.add(path)
                }
            } catch (_: Exception) {
            }
        }
        return result.toList()
    }

    private data class ShellResult(
        val completed: Boolean,
        val exitCode: Int,
        val output: String,
    )

    private fun runSuInteractive(
        suBinary: String,
        command: String,
        timeoutMs: Long,
    ): ShellResult = executeProcess(
        args = listOf(suBinary),
        stdinCommands = "$command\nexit\n",
        timeoutMs = timeoutMs,
    )

    private fun runSuCommand(
        suBinary: String,
        command: String,
        timeoutMs: Long,
    ): ShellResult = executeProcess(
        args = listOf(suBinary, "-c", command),
        stdinCommands = null,
        timeoutMs = timeoutMs,
    )

    /**
     * Non-blocking-safe process runner compatible with minSdk 24 (avoids coroutine IO deadlock).
     */
    private fun executeProcess(
        args: List<String>,
        stdinCommands: String?,
        timeoutMs: Long,
    ): ShellResult {
        var process: Process? = null
        return try {
            process = ProcessBuilder(args)
                .redirectErrorStream(true)
                .start()

            if (stdinCommands != null) {
                try {
                    OutputStreamWriter(process.outputStream).use { writer ->
                        writer.write(stdinCommands)
                        writer.flush()
                    }
                } catch (_: Exception) {
                    // Process may have exited immediately (e.g. denied)
                }
            } else {
                try {
                    process.outputStream.close()
                } catch (_: Exception) {
                }
            }

            val outputBuilder = StringBuilder()
            val readerThread = Thread {
                try {
                    BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                        var line: String?
                        while (reader.readLine().also { line = it } != null) {
                            synchronized(outputBuilder) {
                                if (outputBuilder.length < 16384) {
                                    outputBuilder.appendLine(line)
                                }
                            }
                        }
                    }
                } catch (_: Exception) {
                }
            }
            readerThread.isDaemon = true
            readerThread.start()

            val startMs = System.currentTimeMillis()
            var finished = false
            var exitCode = -1
            while (System.currentTimeMillis() - startMs < timeoutMs) {
                try {
                    exitCode = process.exitValue()
                    finished = true
                    break
                } catch (_: IllegalThreadStateException) {
                    Thread.sleep(100L)
                }
            }

            if (!finished) {
                try {
                    process.destroy()
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        process.destroyForcibly()
                    }
                } catch (_: Exception) {
                }
                ShellResult(completed = false, exitCode = -1, output = "timeout")
            } else {
                readerThread.join(400L)
                val out = synchronized(outputBuilder) { outputBuilder.toString().trim() }
                ShellResult(completed = true, exitCode = exitCode, output = out)
            }
        } catch (e: Exception) {
            try {
                process?.destroy()
            } catch (_: Exception) {
            }
            ShellResult(completed = false, exitCode = -1, output = e.message ?: "su error")
        }
    }
}

/**
 * Executed via `su` + `app_process /system/bin ... <MAC>` under UID 0 (root).
 * Only touches the single target Bluetooth MAC passed in args[0].
 */
object RootBtForceEntry {

    private val MAC_REGEX = Regex("^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$")

    @Suppress("MissingPermission")
    @JvmStatic
    fun main(args: Array<String>) {
        if (args.isEmpty()) {
            println("${RootBtForceConnector.LOG_TAG_PREFIX}ERR: missing MAC argument")
            exitProcess(2)
        }
        val mac = args[0].trim().uppercase()
        if (!MAC_REGEX.matches(mac)) {
            println("${RootBtForceConnector.LOG_TAG_PREFIX}ERR: invalid MAC argument")
            exitProcess(2)
        }

        try {
            if (Looper.myLooper() == null) {
                @Suppress("DEPRECATION")
                Looper.prepareMainLooper()
            }
        } catch (_: Throwable) {
            // Continue even if looper is already prepared
        }

        val worker = Thread {
            var anyInvoked = false
            try {
                val systemContext = resolveSystemContext()
                val adapter = resolveBluetoothAdapter(systemContext)
                if (adapter == null) {
                    println("${RootBtForceConnector.LOG_TAG_PREFIX}ERR: BluetoothAdapter unavailable")
                    exitProcess(1)
                }

                if (!adapter.isEnabled) {
                    try {
                        @Suppress("DEPRECATION")
                        adapter.enable()
                    } catch (_: Throwable) {
                    }
                    var waited = 0
                    while (waited < 2500 && !adapter.isEnabled) {
                        Thread.sleep(200L)
                        waited += 200
                    }
                }

                val device: BluetoothDevice = adapter.getRemoteDevice(mac)
                val bondLabel = when (device.bondState) {
                    BluetoothDevice.BOND_BONDED -> "BONDED"
                    BluetoothDevice.BOND_BONDING -> "BONDING"
                    else -> "UNBONDED"
                }
                val deviceName = try {
                    device.name ?: "unknown"
                } catch (_: Throwable) {
                    "unknown"
                }
                println("${RootBtForceConnector.LOG_TAG_PREFIX}Target $mac ($deviceName, $bondLabel)")

                // Attempt 1: Hidden BluetoothDevice.connect() strictly on target MAC
                try {
                    val connectMethod = device.javaClass.getMethod("connect")
                    val result = connectMethod.invoke(device)
                    println("${RootBtForceConnector.LOG_TAG_PREFIX}OK: BluetoothDevice.connect($mac) -> $result")
                    anyInvoked = true
                } catch (_: NoSuchMethodException) {
                    println("${RootBtForceConnector.LOG_TAG_PREFIX}INFO: BluetoothDevice.connect() not exposed on this OS")
                } catch (t: Throwable) {
                    println("${RootBtForceConnector.LOG_TAG_PREFIX}WARN: BluetoothDevice.connect() failed: ${t.cause?.message ?: t.message}")
                }

                // Attempt 2: Hidden BluetoothA2dp.connect(device) strictly on target MAC
                if (systemContext != null) {
                    val latch = CountDownLatch(1)
                    val a2dpProxyRef = AtomicReference<BluetoothProfile?>(null)
                    val listener = object : BluetoothProfile.ServiceListener {
                        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                            if (profile == BluetoothProfile.A2DP) {
                                a2dpProxyRef.set(proxy)
                                latch.countDown()
                            }
                        }

                        override fun onServiceDisconnected(profile: Int) {}
                    }

                    val bound = try {
                        adapter.getProfileProxy(systemContext, listener, BluetoothProfile.A2DP)
                    } catch (_: Throwable) {
                        false
                    }

                    if (bound) {
                        latch.await(2500L, TimeUnit.MILLISECONDS)
                        val proxy = a2dpProxyRef.get()
                        if (proxy != null) {
                            try {
                                val method = proxy.javaClass.getMethod("connect", BluetoothDevice::class.java)
                                val ok = method.invoke(proxy, device)
                                println("${RootBtForceConnector.LOG_TAG_PREFIX}OK: A2DP.connect($mac) -> $ok")
                                anyInvoked = true
                            } catch (t: Throwable) {
                                println("${RootBtForceConnector.LOG_TAG_PREFIX}WARN: A2DP.connect() failed: ${t.cause?.message ?: t.message}")
                            } finally {
                                try {
                                    adapter.closeProfileProxy(BluetoothProfile.A2DP, proxy)
                                } catch (_: Throwable) {
                                }
                            }
                        } else {
                            println("${RootBtForceConnector.LOG_TAG_PREFIX}INFO: A2DP proxy unavailable")
                        }
                    }
                }
            } catch (t: Throwable) {
                println("${RootBtForceConnector.LOG_TAG_PREFIX}ERR: ${t.cause?.message ?: t.message}")
                exitProcess(1)
            }

            exitProcess(if (anyInvoked) 0 else 1)
        }
        worker.isDaemon = true
        worker.start()

        try {
            Looper.loop()
        } catch (_: Throwable) {
            worker.join(6000L)
        }
    }

    private fun resolveSystemContext(): Context? = try {
        val activityThreadClass = Class.forName("android.app.ActivityThread")
        val systemMain = activityThreadClass.getMethod("systemMain")
        val thread = systemMain.invoke(null)
        val getSystemContext = activityThreadClass.getMethod("getSystemContext")
        getSystemContext.invoke(thread) as? Context
    } catch (_: Throwable) {
        null
    }

    @Suppress("DEPRECATION")
    private fun resolveBluetoothAdapter(context: Context?): BluetoothAdapter? {
        if (context != null) {
            val mgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            if (mgr?.adapter != null) return mgr.adapter
        }
        return BluetoothAdapter.getDefaultAdapter()
    }
}
