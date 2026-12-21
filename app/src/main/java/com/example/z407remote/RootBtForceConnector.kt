package com.example.z407remote

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import android.os.Looper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedReader
import java.io.InputStreamReader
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

    private const val SU_CHECK_TIMEOUT_MS = 5000L
    private const val SU_CMD_TIMEOUT_MS = 8500L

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
            val msg = "Root: Invalid MAC format ($normalizedMac). Expected XX:XX:XX:XX:XX:XX."
            onLog("Error: $msg")
            return@withContext RootForceResult(
                success = false,
                rootAvailable = false,
                summary = msg,
            )
        }

        // 1. Verify root access safely with timeout
        onLog("Root: Checking su access for $normalizedMac...")
        val idCheck = runSuCommand("id", SU_CHECK_TIMEOUT_MS)
        if (!idCheck.completed || idCheck.exitCode != 0 || !idCheck.output.contains("uid=0")) {
            val reason = when {
                !idCheck.completed -> "Root prompt timed out."
                idCheck.output.isNotBlank() -> idCheck.output.lines().first().take(120)
                else -> "Root (su) not available or denied."
            }
            onLog("Error: Root unavailable — $reason")
            return@withContext RootForceResult(
                success = false,
                rootAvailable = false,
                summary = reason,
            )
        }

        // 2. Grant missing Bluetooth permissions if requested (Android 12+)
        val pkgName = context.packageName
        if (grantPermissions && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && PACKAGE_REGEX.matches(pkgName)) {
            onLog("Root: Ensuring BLUETOOTH_CONNECT & BLUETOOTH_SCAN permissions...")
            runSuCommand(
                "pm grant $pkgName android.permission.BLUETOOTH_CONNECT 2>/dev/null; pm grant $pkgName android.permission.BLUETOOTH_SCAN 2>/dev/null",
                SU_CMD_TIMEOUT_MS,
            )
        }

        // 3. Ensure Bluetooth is turned on via root (no global resets)
        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = btManager?.adapter
        if (adapter == null || !adapter.isEnabled) {
            onLog("Root: Enabling Bluetooth adapter...")
            runSuCommand("cmd bluetooth_manager enable || svc bluetooth enable", SU_CMD_TIMEOUT_MS)
            var waited = 0L
            while (waited < 3000L && btManager?.adapter?.isEnabled != true) {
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

        val helperResult = runSuCommand(appProcessCmd, SU_CMD_TIMEOUT_MS)
        var helperReportedSuccess = false
        if (helperResult.output.isNotBlank()) {
            helperResult.output.lines()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .take(12)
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
                summary = "Root force-connect triggered for $normalizedMac.",
            )
        }

        // 5. Fallback for ROMs supporting `cmd bluetooth_manager connect <MAC>`
        onLog("Root: Trying bluetooth_manager fallback for $normalizedMac...")
        val fallbackCmd = "cmd bluetooth_manager connect $normalizedMac"
        val fallbackResult = runSuCommand(fallbackCmd, SU_CMD_TIMEOUT_MS)
        if (fallbackResult.output.isNotBlank()) {
            fallbackResult.output.lines()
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
                "Root connect command executed for $normalizedMac."
            } else {
                "Root connect did not confirm success (exit=${helperResult.exitCode})."
            },
        )
    }

    private data class ShellResult(
        val completed: Boolean,
        val exitCode: Int,
        val output: String,
    )

    private suspend fun runSuCommand(command: String, timeoutMs: Long): ShellResult =
        withContext(Dispatchers.IO) {
            var process: Process? = null
            try {
                process = ProcessBuilder("su", "-c", command)
                    .redirectErrorStream(true)
                    .start()

                val outputDeferred = async(Dispatchers.IO) {
                    val sb = StringBuilder()
                    BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                        var line: String?
                        while (reader.readLine().also { line = it } != null) {
                            if (sb.length < 4096) {
                                sb.appendLine(line)
                            }
                        }
                    }
                    sb.toString().trim()
                }

                val exitDeferred = async(Dispatchers.IO) {
                    process.waitFor()
                }

                val exitCode = withTimeoutOrNull(timeoutMs) {
                    exitDeferred.await()
                }

                if (exitCode == null) {
                    process.destroy()
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        process.destroyForcibly()
                    }
                    outputDeferred.cancel()
                    exitDeferred.cancel()
                    ShellResult(completed = false, exitCode = -1, output = "timeout")
                } else {
                    val out = withTimeoutOrNull(500L) { outputDeferred.await() } ?: ""
                    ShellResult(completed = true, exitCode = exitCode, output = out)
                }
            } catch (e: Exception) {
                process?.destroy()
                ShellResult(completed = false, exitCode = -1, output = e.message ?: "su error")
            }
        }
}

/**
 * Executed via `su -c "CLASSPATH=<apk> app_process /system/bin ... <MAC>"` under UID 0 (root).
 * Only touches the single target Bluetooth MAC passed in args[0].
 */
object RootBtForceEntry {

    private val MAC_REGEX = Regex("^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$")

    @Suppress("MissingPermission")
    @JvmStatic
    fun main(args: Array<String>) {
        if (args.isEmpty()) {
            println("ERR: missing MAC argument")
            exitProcess(2)
        }
        val mac = args[0].trim().uppercase()
        if (!MAC_REGEX.matches(mac)) {
            println("ERR: invalid MAC argument")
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
                    println("ERR: BluetoothAdapter unavailable")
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
                println("Target $mac ($deviceName, $bondLabel)")

                // Attempt 1: Hidden BluetoothDevice.connect() strictly on target MAC
                try {
                    val connectMethod = device.javaClass.getMethod("connect")
                    val result = connectMethod.invoke(device)
                    println("OK: BluetoothDevice.connect($mac) -> $result")
                    anyInvoked = true
                } catch (_: NoSuchMethodException) {
                    println("INFO: BluetoothDevice.connect() not exposed on this OS")
                } catch (t: Throwable) {
                    println("WARN: BluetoothDevice.connect() failed: ${t.cause?.message ?: t.message}")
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
                                println("OK: A2DP.connect($mac) -> $ok")
                                anyInvoked = true
                            } catch (t: Throwable) {
                                println("WARN: A2DP.connect() failed: ${t.cause?.message ?: t.message}")
                            } finally {
                                try {
                                    adapter.closeProfileProxy(BluetoothProfile.A2DP, proxy)
                                } catch (_: Throwable) {
                                }
                            }
                        } else {
                            println("INFO: A2DP proxy unavailable")
                        }
                    }
                }
            } catch (t: Throwable) {
                println("ERR: ${t.cause?.message ?: t.message}")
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
