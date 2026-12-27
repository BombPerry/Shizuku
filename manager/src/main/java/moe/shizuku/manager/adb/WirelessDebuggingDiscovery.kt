package moe.shizuku.manager.adb

import android.content.Context
import android.database.ContentObserver
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.provider.Settings
import androidx.annotation.RequiresApi
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Switching wireless debugging on and finding its port, shared by the boot start
 * (DirectBootStartService) and the main screen's Start button (AdbDialogFragment).
 *
 * Android 17: newer builds (seen on the QPR3 betas) return 0 to apps for `adb_wifi_enabled`
 * whatever its real value ("redacted" reads), while writes with WRITE_SECURE_SETTINGS still
 * work (stable Android 17 on a Pixel 10 Pro still returns the real value). See Nightzuku's
 * audit, docs/android17/README.md and discussion #19 (kerneldroid/Nightzuku). Nightzuku stops
 * reading the setting on every Android 17 device; here it is detected instead: if a write of 1
 * reads back as 0 right away, reads are hidden, and the callers stop relying on them (no
 * "refused" detection, no "already on" check; the port scan and the dialog watcher decide).
 * Once a read returned 1 on this build (fingerprint), reads count as real for good.
 */
@RequiresApi(Build.VERSION_CODES.R)
object WirelessDebuggingDiscovery {

    const val ADB_WIFI_ENABLED = "adb_wifi_enabled"

    private const val API_ANDROID_17 = 37
    private const val PREFS = "adb_settings"
    private const val KEY_READABLE_FINGERPRINT = "adb_wifi_readable_fingerprint"

    /** null = not known yet in this process. */
    @Volatile
    private var redacted: Boolean? = null

    sealed class Attempt {
        data class Found(val port: Int, val source: String) : Attempt()

        /** Android wrote the setting back to 0 (no Wi-Fi, or the network isn't allowed). */
        object Refused : Attempt() { override fun toString() = "Refused" }

        /** No port turned up in time (with hidden reads this also covers a refusal). */
        object NoPort : Attempt() { override fun toString() = "NoPort" }
    }

    /** True if Android hides the setting's value from this app (detected, Android 17+). */
    fun readsHidden(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < API_ANDROID_17) return false
        if (redacted == null && knownReadable(context)) redacted = false
        return redacted == true
    }

    /** The setting's value, or null if it can't be known (hidden reads, or an error). */
    fun read(context: Context): Int? {
        val hidden = readsHidden(context)
        val value = runCatching { Settings.Global.getInt(context.contentResolver, ADB_WIFI_ENABLED, 0) }.getOrNull()
            ?: return null
        // A 1 can only be the real value: this also corrects a wrong "hidden" guess.
        if (value == 1) {
            rememberReadable(context)
            return 1
        }
        return if (hidden) null else value
    }

    /** True / false if known; null with hidden reads. */
    fun isEnabled(context: Context): Boolean? = read(context)?.let { it == 1 }

    /**
     * Writes the setting (needs WRITE_SECURE_SETTINGS). Never throws; returns false if the write
     * failed. On Android 17+, the first write of 1 also checks whether reads are hidden.
     */
    fun write(context: Context, value: Int, log: (String) -> Unit = {}): Boolean {
        val cr = context.contentResolver
        val ok = runCatching { Settings.Global.putInt(cr, ADB_WIFI_ENABLED, value) }
            .onFailure { log("writing $ADB_WIFI_ENABLED=$value failed: $it") }
            .isSuccess
        if (ok && value == 1 && Build.VERSION.SDK_INT >= API_ANDROID_17 && redacted == null && !knownReadable(context)) {
            // Android reacts to the change asynchronously (several steps in system_server), so
            // an immediate read returns what was just written - unless reads are hidden.
            val t0 = android.os.SystemClock.elapsedRealtimeNanos()
            val readBack = runCatching { Settings.Global.getInt(cr, ADB_WIFI_ENABLED, 0) }.getOrNull()
            val us = (android.os.SystemClock.elapsedRealtimeNanos() - t0) / 1000
            when (readBack) {
                1 -> {
                    rememberReadable(context)
                    log("$ADB_WIFI_ENABLED reads back 1 (${us}us) - reads are real")
                }
                0 -> {
                    redacted = true
                    log("$ADB_WIFI_ENABLED reads 0 right after writing 1 (${us}us) - Android 17 hides it, not relying on its value")
                }
            }
        }
        return ok
    }

    /** Scan order: measured range (Settings), ports of earlier starts, then the rest. */
    fun scanOrder(context: Context): IntArray = AdbPortScanner.buildOrder(
        AdbPortHistory.load(context),
        AdbPortRange.load(context),
        AdbPortRange.isOddOnlyScan(context),
    )

    /**
     * Looks for the port by loopback scan and mDNS, whichever is first.
     * With [switchOn], writes adb_wifi_enabled = 1 first (a no-op if it's on already);
     * without, it only looks (wireless debugging is already on or was just allowed).
     * A refusal (setting back to 0) is reported only while reads are real.
     */
    suspend fun attempt(
        context: Context,
        timeoutMs: Long,
        order: IntArray,
        switchOn: Boolean,
        log: (String) -> Unit,
    ): Attempt {
        val cr = context.contentResolver
        return withTimeoutOrNull(timeoutMs) {
            callbackFlow<Attempt> {
                val adbMdns = AdbMdns(context, AdbMdns.TLS_CONNECT) { p ->
                    if (p.second > 0) trySend(Attempt.Found(p.second, "mDNS"))
                }
                adbMdns.start()

                val scanner = AdbPortScanner(log, order) { p -> trySend(Attempt.Found(p, "scan")) }

                // Write first (this also detects hidden reads), then watch, then check the
                // current value once, so a very fast refusal isn't missed either.
                if (switchOn) write(context, 1, log)
                scanner.start()

                val observer = object : ContentObserver(null) {
                    override fun onChange(selfChange: Boolean) {
                        if (read(context) == 0) trySend(Attempt.Refused)
                    }
                }
                val observing = runCatching {
                    cr.registerContentObserver(Settings.Global.getUriFor(ADB_WIFI_ENABLED), false, observer)
                }.onFailure { log("can't watch $ADB_WIFI_ENABLED: $it") }.isSuccess
                if (switchOn && read(context) == 0) trySend(Attempt.Refused)

                awaitClose {
                    scanner.stop()
                    adbMdns.stop()
                    if (observing) runCatching { cr.unregisterContentObserver(observer) }
                }
            }.first()
        } ?: Attempt.NoPort
    }

    fun isOnWifi(context: Context): Boolean = try {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
            ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    } catch (e: Exception) {
        false
    }

    /** Suspends until a Wi-Fi network is available (no timeout; cancel the coroutine to stop). */
    suspend fun awaitWifi(context: Context) {
        if (isOnWifi(context)) return
        val cm = context.getSystemService(ConnectivityManager::class.java)
        callbackFlow {
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    trySend(Unit)
                }
            }
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            cm.registerNetworkCallback(request, callback)
            awaitClose { cm.unregisterNetworkCallback(callback) }
        }.first()
    }

    private fun prefs(context: Context) = context.createDeviceProtectedStorageContext()
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun knownReadable(context: Context): Boolean =
        runCatching { prefs(context).getString(KEY_READABLE_FINGERPRINT, null) == Build.FINGERPRINT }.getOrDefault(false)

    private fun rememberReadable(context: Context) {
        if (Build.VERSION.SDK_INT < API_ANDROID_17) return
        redacted = false
        if (!knownReadable(context)) {
            runCatching { prefs(context).edit().putString(KEY_READABLE_FINGERPRINT, Build.FINGERPRINT).apply() }
        }
    }
}
