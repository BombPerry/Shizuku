package moe.shizuku.manager.adb

import android.Manifest.permission.WRITE_SECURE_SETTINGS
import android.content.pm.PackageManager
import android.content.Context
import android.provider.Settings
import android.widget.Toast
import java.io.EOFException
import java.net.SocketException
import java.net.SocketTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.adb.AdbClient
import moe.shizuku.manager.adb.AdbKey
import moe.shizuku.manager.adb.PreferenceAdbKeyStore
import moe.shizuku.manager.starter.Starter
import moe.shizuku.manager.utils.EnvironmentUtils
import moe.shizuku.manager.utils.ShizukuStateMachine

object AdbStarter {

    /**
     * Loads the adb key. The boot start calls this while it waits for Wi-Fi and passes the
     * result to [startAdb], so the key isn't loaded only once the port is known.
     */
    fun loadKey(): AdbKey = runCatching { AdbKey(PreferenceAdbKeyStore(ShizukuSettings.getPreferences()), "shizuku") }
        .getOrElse {
            if (it is CancellationException) throw it
            else throw AdbKeyException(it)
        }

    /**
     * Runs [block] with [client] and closes the client as soon as the coroutine is cancelled.
     * Socket calls don't react to cancellation on their own, so a cancelled start (Start
     * button, stopped boot start) would otherwise stay blocked in connect/read.
     * (Close-on-cancel idea from Nightzuku, kerneldroid/Nightzuku 8186499.)
     */
    private suspend fun <T> closingOnCancel(client: AdbClient, block: suspend () -> T): T = coroutineScope {
        val watcher = launch {
            try {
                awaitCancellation()
            } finally {
                client.close()
            }
        }
        try {
            block()
        } finally {
            watcher.cancel()
        }
    }

    /**
     * @param key the adb key if already loaded ([loadKey]); loaded here otherwise.
     */
    suspend fun startAdb(context: Context, port: Int, key: AdbKey? = null, log: ((String) -> Unit)? = null) {
        suspend fun AdbClient.runCommand(cmd: String) {
            command(cmd) { log?.invoke(String(it)) }
        }

        try {
            ShizukuStateMachine.set(ShizukuStateMachine.State.STARTING)
            log?.invoke("Starting with wireless adb...\n")
        
            withContext(Dispatchers.IO) {
                val key = key ?: loadKey()

                var activePort = port
                val tcpMode = ShizukuSettings.getTcpMode()
                val tcpPort = ShizukuSettings.getTcpPort()
                if (tcpMode && activePort != tcpPort) {
                    log?.invoke("Connecting on port $activePort...")

                    AdbClient("127.0.0.1", activePort, key).use { client ->
                        closingOnCancel(client) {
                            client.connect()

                            log?.invoke("Successfully connected on port $activePort...")
                            log?.invoke("\nRestarting in TCP mode port: $tcpPort")

                            activePort = tcpPort
                            runCatching {
                                client.command("tcpip:$activePort")
                            }.onFailure { if (it !is EOFException && it !is SocketException) throw it } // Expected when ADB restarts in TCP mode
                        }
                    }
                }
        
                log?.invoke("Connecting on port $activePort...")

                AdbClient("127.0.0.1", activePort, key).use { client -> closingOnCancel(client) {
                    connectWithRetry(client)
                    log?.invoke("Successfully connected on port $activePort...\n")
                    // Enable USB debugging in the same shell that starts the server. This runs
                    // as the shell UID, which holds WRITE_SECURE_SETTINGS, so it works on a fresh
                    // install where the app itself can't write adb_enabled. Chained with ';' so a
                    // restrictive OEM refusing the write still lets the starter run.
                    client.runCommand("shell:settings put global adb_enabled 1 ; ${Starter.internalCommand}")
                } }
            }
        } finally {
            // Guarded: an exception here would replace the start's own result or error.
            if (context.checkSelfPermission(WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED)
                runCatching { Settings.Global.putInt(context.contentResolver, "adb_wifi_enabled", 0) }
        }
    }

    suspend fun stopTcp(context: Context, port: Int) {
        runCatching {
            val cr = context.contentResolver
            if (context.checkSelfPermission(WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED) {
                runCatching { Settings.Global.putInt(cr, Settings.Global.ADB_ENABLED, 1) }
                runCatching { Settings.Global.putLong(cr, "adb_allowed_connection_time", 0L) }
            }

            // Android 17 can return 0 for adb_enabled to apps although it's on (hidden reads,
            // see Nightzuku's Android 17 audit), so only trust a 0 before Android 17.
            val adbEnabled = Settings.Global.getInt(cr, Settings.Global.ADB_ENABLED, 0)
            if (adbEnabled == 0 && android.os.Build.VERSION.SDK_INT < 37) throw IllegalStateException("ADB is not enabled")

            ShizukuStateMachine.set(ShizukuStateMachine.State.STOPPING)
            val key = AdbKey(PreferenceAdbKeyStore(ShizukuSettings.getPreferences()), "shizuku")
            withContext(Dispatchers.IO) {
                AdbClient("127.0.0.1", port, key).use { client ->
                    connectWithRetry(client)
                    client.command("usb:")
                }
            }
        }.onFailure {
            if (EnvironmentUtils.getAdbTcpPort() > 0) {
                ShizukuStateMachine.update()
                withContext(Dispatchers.Main) {
                    val errorMsg = when (it) {
                        is AdbKeyException -> context.getString(R.string.adb_error_key_store)
                        else -> it.message
                    }
                    Toast.makeText(context, context.getString(R.string.adb_error_stop_tcp) + ". ${errorMsg}", Toast.LENGTH_LONG)
                        .show()
                }
            }
        }
    }

    // Retry every 250 ms for up to 10 s. After "tcpip:<port>" adbd restarts and is usually
    // reachable well under a second later; the old 1 s first pause made every TCP-mode start
    // take at least 1 s longer than needed. The total patience (10 s) is the same as before.
    private const val CONNECT_RETRY_INTERVAL_MS = 250L
    private const val CONNECT_RETRY_BUDGET_MS = 10_000L

    private suspend fun connectWithRetry(client: AdbClient) {
        val deadline = android.os.SystemClock.elapsedRealtime() + CONNECT_RETRY_BUDGET_MS
        while (true) {
            try {
                client.connect()
                return
            } catch (e: Exception) {
                if (
                    e is CancellationException ||
                    e is SocketTimeoutException ||
                    android.os.SystemClock.elapsedRealtime() >= deadline
                ) throw e
                delay(CONNECT_RETRY_INTERVAL_MS)
            }
        }
    }
}